package com.kitsumed.shizucallrecorder.transcription

import android.content.Context
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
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
            val maxSeconds = if (groqOnly) FALLBACK_SECONDS else FLASH_SECONDS
            val parts = TranscriptionAudio.prepare(context, recording, directory, duration, maxSeconds, groqOnly)
            val routes = GeminiAudioModel.entries.associateWith { GeminiKeyRotation(keys.gemini) }
            val store = TranscriptStore(context)
            val output = parts.flatMapIndexed { index, part ->
                ensureActive()
                val partId = "$maxSeconds.${parts.size}.$index"
                val saved = store.readPart(recording, partId)
                if (saved != null) return@flatMapIndexed listOf(saved)

                suspend fun report(stage: TranscriptionStage) = onPart(index + 1, parts.size, stage)
                val result = if (groqOnly) {
                    report(TranscriptionStage.Groq)
                    listOf(groq.transcribePart(part, keys.groq ?: throw TranscriptionException(TranscriptionError.Key)))
                } else {
                    report(TranscriptionStage.Gemini)
                    val model = if (duration in 1..TRANSCRIBE_SECONDS * 1000L)
                        GeminiAudioModel.Transcribe else GeminiAudioModel.Flash
                    val primary = if (store.readPart(recording, "$partId.lite.0") == null) {
                        attempt {
                            routes.getValue(model).useKey { gemini.transcribePart(part, it, model) }
                        } ?: if (model == GeminiAudioModel.Transcribe) attempt {
                            routes.getValue(GeminiAudioModel.Flash).useKey {
                                gemini.transcribePart(part, it, GeminiAudioModel.Flash)
                            }
                        } else null
                    } else null
                    if (primary != null) listOf(primary) else {
                        splitIfNeeded(part, directory, FALLBACK_SECONDS).mapIndexed { subIndex, chunk ->
                            val subId = "$partId.lite.$subIndex"
                            store.readPart(recording, subId) ?: transcribeFallback(
                                chunk, directory, routes.getValue(GeminiAudioModel.FlashLite), keys.groq, ::report
                            ).joinToString("\n\n").also { store.savePart(recording, subId, it) }
                        }
                    }
                }
                store.savePart(recording, partId, result.joinToString("\n\n"))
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
            if (error.error == TranscriptionError.Incomplete && part.durationMillis > TRANSCRIBE_SECONDS * 1000L) {
                return splitIfNeeded(part, directory, TRANSCRIBE_SECONDS).flatMap {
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

    private suspend fun attempt(call: suspend () -> String): String? =
        try {
            call()
        } catch (error: TranscriptionException) {
            if (error.error !in FALLBACK_ERRORS) throw error
            null
        }

    suspend fun summarize(text: String, language: SummaryLanguage, keys: List<String>): String {
        if (keys.isEmpty()) throw TranscriptionException(TranscriptionError.SummaryKey)
        return GeminiKeyRotation(keys).useKey { gemini.summarize(text, language, it) }
    }

    private companion object {
        const val TRANSCRIBE_SECONDS = 6 * 60
        const val FLASH_SECONDS = 40 * 60
        const val FALLBACK_SECONDS = 12 * 60
        val FALLBACK_ERRORS = setOf(
            TranscriptionError.Key, TranscriptionError.Quota, TranscriptionError.Network,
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
                        failure = error
                    }
                    else -> throw error
                }
            }
        }
        throw failure
    }
}
