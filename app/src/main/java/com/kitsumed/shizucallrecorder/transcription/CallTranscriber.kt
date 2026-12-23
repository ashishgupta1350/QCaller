package com.kitsumed.shizucallrecorder.transcription

import android.content.Context
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class TranscriptionStage { Gemini, Groq }

internal class CallTranscriber(private val context: Context) {
    private val gemini = GeminiTranscriber()
    private val groq = GroqTranscriber()

    suspend fun transcribe(
        recording: SavedRecording,
        keys: TranscriptionKeys,
        onPart: suspend (number: Int, count: Int, stage: TranscriptionStage) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val directory = try {
            Files.createTempDirectory(context.cacheDir.toPath(), "call-transcription-").toFile()
        } catch (_: IOException) {
            throw TranscriptionException(TranscriptionError.Storage)
        }
        try {
            val duration = TranscriptionAudio.durationMillis(context, recording)
            val groqOnly = keys.gemini.isEmpty()
            // Gemini Transcribe's free tier allows 10,000 audio tokens (about 6.6 minutes) per minute,
            // so longer calls are sent as five-minute pieces.
            val maxSeconds = if (groqOnly) FALLBACK_SECONDS else CHUNK_SECONDS
            val parts = TranscriptionAudio.prepare(context, recording, directory, duration, maxSeconds, groqOnly)
            val store = TranscriptStore(context)
            val output = parts.flatMapIndexed { index, part ->
                ensureActive()
                val partId = "$maxSeconds.${parts.size}.$index"
                val saved = store.readPart(recording, partId)
                if (!saved.isNullOrBlank()) return@flatMapIndexed listOf(saved)

                suspend fun report(stage: TranscriptionStage) = onPart(index + 1, parts.size, stage)
                val result = if (groqOnly) {
                    report(TranscriptionStage.Groq)
                    listOf(groq.transcribePart(part, keys.groq ?: throw TranscriptionException(TranscriptionError.Key)))
                } else {
                    report(TranscriptionStage.Gemini)
                    // Start each piece on a different key so two accounts share the per-minute limit.
                    val pieceKeys = keys.gemini.indices.map { keys.gemini[(it + index) % keys.gemini.size] }
                    val liteId = "$partId.lite"
                    val savedLite = store.readPart(recording, liteId)?.takeIf(String::isNotBlank)
                    // An empty reply isn't proof of silence, so the fallback listens too.
                    val primary = if (savedLite == null) {
                        attempt { transcribeWaitingForQuota(part, pieceKeys) }?.takeIf(String::isNotBlank)
                    } else null
                    listOf(primary ?: savedLite ?: transcribeFallback(
                        part, directory, GeminiKeyRotation(pieceKeys), keys.groq, ::report
                    ).joinToString("\n\n").also { if (it.isNotBlank()) store.savePart(recording, liteId, it) })
                }
                // Saving an empty part would make "Try again" repeat the empty result.
                result.joinToString("\n\n").let { if (it.isNotBlank()) store.savePart(recording, partId, it) }
                result
            }
            output.filter(String::isNotBlank).joinToString("\n\n")
                .ifBlank { throw TranscriptionException(TranscriptionError.NoSpeech) }
        } catch (expected: TranscriptionException) {
            throw expected
        } catch (_: IOException) {
            throw TranscriptionException(TranscriptionError.Audio)
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun transcribeFallback(
        part: TranscriptionAudioPart,
        directory: File,
        rotation: GeminiKeyRotation,
        groqKey: String?,
        report: suspend (TranscriptionStage) -> Unit
    ): List<String> {
        report(TranscriptionStage.Gemini)
        try {
            return listOf(rotation.useKey { gemini.transcribePart(part, it, GeminiAudioModel.FlashLite) })
        } catch (error: TranscriptionException) {
            if (error.error == TranscriptionError.Incomplete && part.durationMillis > HALF_CHUNK_SECONDS * 1000L) {
                return splitIfNeeded(part, directory, HALF_CHUNK_SECONDS).flatMap {
                    transcribeFallback(it, directory, rotation, groqKey, report)
                }
            }
            if (groqKey == null || error.error !in FALLBACK_ERRORS) throw error
            report(TranscriptionStage.Groq)
            val compatible = GroqTranscriber.uploadExtension(part.mimeType) != null &&
                part.file.length() in 1..GroqTranscriber.MAX_UPLOAD_BYTES
            val chunks = if (compatible) listOf(part)
                else TranscriptionAudio.split(context, part, directory, FALLBACK_SECONDS)
            return chunks.map { groq.transcribePart(it, groqKey) }
        }
    }

    private suspend fun splitIfNeeded(part: TranscriptionAudioPart, directory: File, maxSeconds: Int) =
        if (part.durationMillis <= maxSeconds * 1000L) listOf(part)
        else TranscriptionAudio.split(context, part, directory, maxSeconds)

    /**
     * Gemini Transcribe on every key. When all keys are over their per-minute limit, wait for the
     * window to reset (at most twice) before giving up and letting the caller fall back.
     */
    private suspend fun transcribeWaitingForQuota(part: TranscriptionAudioPart, keys: List<String>): String {
        var waits = 0
        while (true) {
            try {
                return GeminiKeyRotation(keys).useKey { gemini.transcribePart(part, it, GeminiAudioModel.Transcribe) }
            } catch (error: TranscriptionException) {
                if (error.error != TranscriptionError.Quota || waits >= MAX_QUOTA_WAITS) throw error
                waits++
                delay((error.retryAfterSeconds ?: QUOTA_WAIT_SECONDS).coerceIn(5, 60) * 1000)
            }
        }
    }

    private suspend fun attempt(call: suspend () -> String): String? =
        try {
            call()
        } catch (error: TranscriptionException) {
            if (error.error !in FALLBACK_ERRORS) throw error
            null
        }

    private companion object {
        const val CHUNK_SECONDS = 5 * 60
        const val HALF_CHUNK_SECONDS = CHUNK_SECONDS / 2
        const val FALLBACK_SECONDS = 12 * 60
        const val MAX_QUOTA_WAITS = 2
        const val QUOTA_WAIT_SECONDS = 30L
        val FALLBACK_ERRORS = setOf(
            TranscriptionError.Key, TranscriptionError.Quota, TranscriptionError.Network, TranscriptionError.Timeout,
            TranscriptionError.Provider, TranscriptionError.AudioTooLarge, TranscriptionError.Incomplete
        )
    }
}

internal class GeminiKeyRotation(keys: List<String>) {
    private val available = keys.distinct().toMutableList()
    private var failure = TranscriptionException(TranscriptionError.Key)

    suspend fun <T> useKey(call: suspend (String) -> T): T {
        while (available.isNotEmpty()) {
            try {
                return call(available.first())
            } catch (error: TranscriptionException) {
                when (error.error) {
                    TranscriptionError.Key, TranscriptionError.Quota, TranscriptionError.Provider -> {
                        available.removeAt(0)
                        if (error.error != TranscriptionError.Key || failure.error == TranscriptionError.Key) {
                            failure = error
                        }
                    }
                    else -> throw error
                }
            }
        }
        throw failure
    }
}
