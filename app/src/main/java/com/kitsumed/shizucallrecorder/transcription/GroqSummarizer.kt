package com.kitsumed.shizucallrecorder.transcription

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal class GroqSummarizer {
    suspend fun summarize(text: String, instructions: String, key: String, final: Boolean): String {
        val payload = JSONObject().put("model", MODEL)
            .put("reasoning_effort", "low")
            .put("include_reasoning", false)
            .put("max_completion_tokens", if (final) 2_400 else 850)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", instructions))
                .put(JSONObject().put("role", "user").put("content", text)))
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val response = try {
            request(bytes, key)
        } catch (error: TranscriptionException) {
            val wait = error.retryAfterSeconds
            if (error.error != TranscriptionError.Quota || wait == null || wait !in 0..65) throw error
            delay((wait + 1) * 1_000)
            request(bytes, key)
        }
        val choice = response.optJSONArray("choices")?.optJSONObject(0)
        when (choice?.optString("finish_reason")) {
            "stop" -> Unit
            "length" -> throw TranscriptionException(TranscriptionError.Incomplete)
            "content_filter" -> throw TranscriptionException(TranscriptionError.SummaryBlocked)
            else -> throw TranscriptionException(TranscriptionError.Provider)
        }
        return (choice.optJSONObject("message")?.opt("content") as? String)?.trim()
            ?.takeIf(String::isNotBlank) ?: throw TranscriptionException(TranscriptionError.Provider)
    }

    private suspend fun request(bytes: ByteArray, key: String): JSONObject = transcriptionRequest(
        "https://$HOST/openai/v1/chat/completions", HOST, "POST",
        timeout = 60_000, operation = "$MODEL summary",
        authorize = { it.setRequestProperty("Authorization", "Bearer $key") },
        send = { connection ->
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
        },
        receive = ::readTranscriptionJson
    )

    private companion object {
        const val HOST = "api.groq.com"
        const val MODEL = "openai/gpt-oss-120b"
    }
}
