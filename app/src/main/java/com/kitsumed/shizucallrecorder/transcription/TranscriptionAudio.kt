package com.kitsumed.shizucallrecorder.transcription

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class TranscriptionAudioPart(val file: File, val mimeType: String, val durationMillis: Long)

internal object TranscriptionAudio {
    private const val MAX_FILE_BYTES = 2_000_000_000L

    fun durationMillis(context: Context, recording: SavedRecording): Long =
        runCatching {
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, recording.uri)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            }
        }.getOrNull() ?: 0L

    suspend fun prepare(
        context: Context,
        recording: SavedRecording,
        directory: File,
        duration: Long,
        maxSeconds: Int,
        groqCompatible: Boolean = false
    ): List<TranscriptionAudioPart> {
        val mime = geminiMime(recording)
        if (mime == null || duration !in 1..(maxSeconds * 1000L) ||
            (groqCompatible && (GroqTranscriber.uploadExtension(mime) == null ||
                RecordingStorage.length(context, recording.uri) !in 1..GroqTranscriber.MAX_UPLOAD_BYTES))
        ) {
            return decodeToWaveParts(context, recording.uri, directory, maxSeconds)
        }

        val original = File(directory, "audio")
        val coroutine = currentCoroutineContext()
        val input = context.contentResolver.openInputStream(recording.uri) ?: throw IOException()
        val bytes = input.use { audio ->
            original.outputStream().buffered().use { output ->
                var total = 0L
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutine.ensureActive()
                    val count = audio.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_FILE_BYTES) throw TranscriptionException(TranscriptionError.AudioTooLarge)
                    output.write(buffer, 0, count)
                }
                total
            }
        }
        if (bytes == 0L) throw TranscriptionException(TranscriptionError.NoSpeech)
        return listOf(TranscriptionAudioPart(original, mime, duration))
    }

    suspend fun split(
        context: Context,
        part: TranscriptionAudioPart,
        parentDirectory: File,
        maxSeconds: Int
    ): List<TranscriptionAudioPart> {
        val directory = java.nio.file.Files.createTempDirectory(parentDirectory.toPath(), "split-").toFile()
        return decodeToWaveParts(context, android.net.Uri.fromFile(part.file), directory, maxSeconds)
    }

    private fun geminiMime(recording: SavedRecording): String? =
        when (recording.name.substringAfterLast('.').lowercase()) {
            "mp3" -> "audio/mp3"
            "m4a", "mp4" -> "audio/m4a"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "webm" -> "audio/webm"
            "aif", "aiff" -> "audio/aiff"
            else -> when (val mime = recording.mimeType.lowercase()) {
                "audio/mpeg", "audio/mp3" -> "audio/mp3"
                "audio/mp4", "audio/x-m4a", "audio/m4a" -> "audio/m4a"
                "audio/x-wav" -> "audio/wav"
                "audio/aac", "audio/ogg", "audio/opus", "audio/wav", "audio/flac", "audio/webm", "audio/aiff" -> mime
                else -> null
            }
        }

    private suspend fun decodeToWaveParts(
        context: Context,
        uri: android.net.Uri,
        directory: File,
        maxSeconds: Int
    ): List<TranscriptionAudioPart> {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        val wave = WaveParts(directory, maxSeconds)
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException()
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            decoder = codec
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false
            while (!outputEnded) {
                currentCoroutineContext().ensureActive()
                if (!inputEnded) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val input = checkNotNull(codec.getInputBuffer(index))
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        inputEnded = size < 0
                        codec.queueInputBuffer(
                            index, 0, size.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                            if (inputEnded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        )
                        if (!inputEnded) extractor.advance()
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val output = checkNotNull(codec.getOutputBuffer(index))
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            wave.write(output.order(ByteOrder.LITTLE_ENDIAN), codec.getOutputFormat(index))
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
            return wave.finish().ifEmpty { throw TranscriptionException(TranscriptionError.NoSpeech) }
        } finally {
            runCatching { wave.close() }
            runCatching { decoder?.release() }
            extractor.release()
        }
    }
}

private class WaveParts(private val directory: File, private val maxSeconds: Int) {
    private val parts = mutableListOf<TranscriptionAudioPart>()
    private var output: DataOutputStream? = null
    private var file: File? = null
    private var inputRate = 0
    private var outputRate = 0
    private var count = 0
    private var phase = 0
    private var windowSum = 0
    private var windowCount = 0

    fun write(buffer: ByteBuffer, format: MediaFormat) {
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val encoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        require(channels > 0 && rate > 0 && encoding == AudioFormat.ENCODING_PCM_16BIT)
        if (rate != inputRate) {
            close()
            inputRate = rate
            outputRate = rate.coerceAtMost(16_000)
            phase = 0
            windowSum = 0
            windowCount = 0
        }

        while (buffer.remaining() >= channels * 2) {
            var sum = 0
            repeat(channels) { sum += buffer.short.toInt() }
            windowSum += sum / channels
            windowCount++
            phase += outputRate
            if (phase >= inputRate) {
                phase -= inputRate
                val sample = windowSum / windowCount
                windowSum = 0
                windowCount = 0
                if (output == null) open()
                checkNotNull(output).writeShort(java.lang.Short.reverseBytes(sample.toShort()).toInt())
                count++
                if (count >= outputRate * maxSeconds) close()
            }
        }
    }

    fun finish(): List<TranscriptionAudioPart> {
        close()
        return parts
    }

    private fun open() {
        val chunk = File(directory, "part-${parts.size}.wav")
        val stream = DataOutputStream(chunk.outputStream().buffered())
        output = stream
        file = chunk
        count = 0
        stream.write(ByteArray(44))
    }

    fun close() {
        val stream = output ?: return
        output = null
        stream.close()
        val chunk = checkNotNull(file)
        val audioBytes = count * 2
        RandomAccessFile(chunk, "rw").use { header ->
            header.writeBytes("RIFF")
            header.writeInt(Integer.reverseBytes(36 + audioBytes))
            header.writeBytes("WAVEfmt ")
            header.writeInt(Integer.reverseBytes(16))
            header.writeShort(0x0100) // PCM
            header.writeShort(0x0100) // mono
            header.writeInt(Integer.reverseBytes(outputRate))
            header.writeInt(Integer.reverseBytes(outputRate * 2))
            header.writeShort(0x0200) // two bytes per sample
            header.writeShort(0x1000) // 16 bits per sample
            header.writeBytes("data")
            header.writeInt(Integer.reverseBytes(audioBytes))
        }
        parts.add(TranscriptionAudioPart(chunk, "audio/wav", count * 1000L / outputRate))
        file = null
    }
}
