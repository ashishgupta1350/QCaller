package com.kitsumed.shizucallrecorder.transcription

import android.util.Log
import androidx.annotation.StringRes
import com.kitsumed.shizucallrecorder.R
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

internal enum class TranscriptionError(@param:StringRes val message: Int) {
    Key(R.string.transcription_error_key),
    SummaryKey(R.string.transcription_error_summary_key),
    Quota(R.string.transcription_error_quota),
    Network(R.string.transcription_error_network),
    Timeout(R.string.transcription_error_timeout),
    Audio(R.string.transcription_error_audio),
    AudioTooLarge(R.string.transcription_error_size),
    Incomplete(R.string.transcription_error_provider),
    SummaryBlocked(R.string.transcription_error_summary_blocked),
    NoSpeech(R.string.transcription_error_no_speech),
    Provider(R.string.transcription_error_provider),
    Storage(R.string.transcription_error_storage)
}

internal class TranscriptionException(
    val error: TranscriptionError,
    val retryAfterSeconds: Long? = null
) : IOException()

internal const val TRANSCRIPTION_LOG = "QCallerTranscription"

internal suspend fun <T> transcriptionRequest(
    address: String,
    host: String,
    method: String,
    timeout: Int = 180_000,
    operation: String? = null,
    authorize: (HttpURLConnection) -> Unit,
    send: (HttpURLConnection) -> Unit,
    httpError: (HttpURLConnection, Int) -> TranscriptionError = { _, status -> providerHttpError(status) },
    receive: (HttpURLConnection) -> T
): T = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        val uri = runCatching { URI(address) }.getOrNull()
        if (uri == null || uri.scheme != "https" || uri.host != host || uri.port !in listOf(-1, 443) || uri.userInfo != null) {
            continuation.resumeWithException(TranscriptionException(TranscriptionError.Provider))
            return@suspendCancellableCoroutine
        }
        val connection = uri.toURL().openConnection() as HttpURLConnection
        val started = System.nanoTime()
        continuation.invokeOnCancellation { connection.disconnect() }
        try {
            connection.requestMethod = method
            connection.connectTimeout = minOf(15_000, timeout)
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = false
            authorize(connection)
            send(connection)
            val status = connection.responseCode
            if (status !in 200..299) {
                Log.w(TRANSCRIPTION_LOG, "$host ${operation ?: "request"} HTTP $status")
                throw TranscriptionException(
                    httpError(connection, status),
                    connection.getHeaderField("Retry-After")?.toLongOrNull()
                )
            }
            val result = receive(connection)
            if (operation != null) {
                Log.i(TRANSCRIPTION_LOG, "$host $operation completed in ${(System.nanoTime() - started) / 1_000_000} ms")
            }
            continuation.resume(result)
        } catch (error: TranscriptionException) {
            continuation.resumeWithException(error)
        } catch (_: SocketTimeoutException) {
            Log.w(TRANSCRIPTION_LOG, "$host ${operation ?: "request"} timed out")
            continuation.resumeWithException(TranscriptionException(TranscriptionError.Timeout))
        } catch (_: IOException) {
            continuation.resumeWithException(TranscriptionException(TranscriptionError.Network))
        } catch (_: JSONException) {
            continuation.resumeWithException(TranscriptionException(TranscriptionError.Provider))
        } finally {
            connection.disconnect()
        }
    }
}

internal fun providerHttpError(status: Int): TranscriptionError = when (status) {
    401, 403 -> TranscriptionError.Key
    429 -> TranscriptionError.Quota
    413 -> TranscriptionError.AudioTooLarge
    else -> TranscriptionError.Provider
}

internal fun readTranscriptionJson(connection: HttpURLConnection): JSONObject =
    connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
