package com.kitsumed.shizucallrecorder.transcription

import java.util.UUID

internal class GroqTranscriber {
    suspend fun transcribePart(part: TranscriptionAudioPart, key: String): String {
        val extension = uploadExtension(part.mimeType) ?: throw TranscriptionException(TranscriptionError.Audio)
        if (part.file.length() > MAX_UPLOAD_BYTES) throw TranscriptionException(TranscriptionError.AudioTooLarge)
        val boundary = UUID.randomUUID().toString()
        val mime = when (part.mimeType) {
            "audio/m4a" -> "audio/mp4"
            "audio/opus" -> "audio/ogg"
            else -> part.mimeType
        }
        val preamble = (
            "--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n$MODEL\r\n" +
                "--$boundary\r\nContent-Disposition: form-data; name=\"response_format\"\r\n\r\njson\r\n" +
                "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording.$extension\"\r\n" +
                "Content-Type: $mime\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        val ending = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val reply = transcriptionRequest(
            "https://$HOST/openai/v1/audio/transcriptions", HOST, "POST",
            authorize = { it.setRequestProperty("Authorization", "Bearer $key") },
            send = { connection ->
                connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(preamble.size + part.file.length() + ending.size)
                connection.outputStream.use { output ->
                    output.write(preamble)
                    part.file.inputStream().use { it.copyTo(output) }
                    output.write(ending)
                }
            },
            receive = ::readTranscriptionJson
        )
        return (reply.opt("text") as? String)?.trim() ?: throw TranscriptionException(TranscriptionError.Provider)
    }

    companion object {
        const val MAX_UPLOAD_BYTES = 25_000_000L
        private const val HOST = "api.groq.com"
        private const val MODEL = "whisper-large-v3-turbo"

        fun uploadExtension(mimeType: String): String? = when (mimeType) {
            "audio/mp3", "audio/mpeg" -> "mp3"
            "audio/m4a" -> "m4a"
            "audio/ogg", "audio/opus" -> "ogg"
            "audio/wav" -> "wav"
            "audio/webm" -> "webm"
            "audio/flac" -> "flac"
            else -> null
        }
    }
}
