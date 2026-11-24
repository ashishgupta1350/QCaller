package com.kitsumed.shizucallrecorder.drive

import android.accounts.Account
import android.net.Uri
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.common.Scopes
import com.google.android.gms.common.api.Scope
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject

internal data class DriveDestination(val account: String, val id: String, val name: String, val connectedAt: Long = 0)

internal fun driveAuthorization(
    account: String? = null,
    pickFolder: Boolean = false
): AuthorizationRequest =
    AuthorizationRequest.builder().apply {
        setRequestedScopes(listOf(Scope(Scopes.DRIVE_FILE)))
        setOptOutIncludingGrantedScopes(true)
        if (account != null) setAccount(Account(account, "com.google"))
        if (pickFolder) {
            setPrompt(AuthorizationRequest.Prompt.CONSENT or AuthorizationRequest.Prompt.SELECT_ACCOUNT)
            addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_OAUTH_TRIGGER, "true")
            addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_ALLOW_FOLDER_SELECTION, "true")
            addResourceParameter(AuthorizationRequest.ResourceParameter.PICKER_MIMETYPES, DriveApi.FOLDER_TYPE)
        }
    }.build()

internal class DriveApi(private val token: String) {
    companion object {
        const val FOLDER_TYPE = "application/vnd.google-apps.folder"
        private const val API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
        private const val CHECKSUM_FIELD = "qcallerSha256"
    }

    class HttpError(val status: Int, val reason: String?) : IOException("Drive returned HTTP $status")

    suspend fun destination(id: String): DriveDestination {
        val folder = get("$API/files/${Uri.encode(id)}?supportsAllDrives=true&fields=id,name,mimeType,trashed,capabilities(canAddChildren)")
        require(folder.getString("mimeType") == FOLDER_TYPE && !folder.optBoolean("trashed") &&
            folder.getJSONObject("capabilities").optBoolean("canAddChildren")) { "Folder is read-only" }
        val user = get("$API/about?fields=user(emailAddress)").getJSONObject("user")
        return DriveDestination(user.getString("emailAddress"), folder.getString("id"), folder.getString("name"))
    }

    suspend fun generateFileId(): String =
        get("$API/files/generateIds?count=1&space=drive").getJSONArray("ids").getString(0)

    suspend fun containsRecording(folder: String, name: String, sha256: String, length: Long): Boolean {
        val escapedName = name.replace("\\", "\\\\").replace("'", "\\'")
        val query = "'$folder' in parents and trashed = false and " +
            "(appProperties has { key='$CHECKSUM_FIELD' and value='$sha256' } or name = '$escapedName')"
        var pageToken: String? = null
        do {
            val nextPage = pageToken?.let { "&pageToken=${Uri.encode(it)}" }.orEmpty()
            val page = get("$API/files?includeItemsFromAllDrives=true&supportsAllDrives=true&spaces=drive" +
                "&q=${Uri.encode(query)}&fields=incompleteSearch,nextPageToken,files(size,sha256Checksum)$nextPage")
            val candidates = page.getJSONArray("files")
            for (index in 0 until candidates.length()) {
                if (candidates.getJSONObject(index).matchesRecording(sha256, length)) return true
            }
            if (page.optBoolean("incompleteSearch")) throw IOException("Drive returned an incomplete search")
            pageToken = page.optString("nextPageToken").takeIf(String::isNotEmpty)
        } while (pageToken != null)
        return false
    }

    suspend fun upload(
        id: String,
        folder: String,
        name: String,
        mimeType: String,
        length: Long,
        sha256: String,
        source: InputStream
    ) {
        val metadata = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("mimeType", mimeType)
            .put("parents", JSONArray().put(folder))
            .put("appProperties", JSONObject().put(CHECKSUM_FIELD, sha256))
            .toString().toByteArray(Charsets.UTF_8)
        try {
            val location = request("$UPLOAD?uploadType=resumable&supportsAllDrives=true&fields=id", "POST") { http ->
                http.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                http.setRequestProperty("X-Upload-Content-Type", mimeType)
                http.setRequestProperty("X-Upload-Content-Length", length.toString())
                http.doOutput = true
                http.setFixedLengthStreamingMode(metadata.size)
                http.outputStream.use { it.write(metadata) }
                http.checkStatus()
                http.getHeaderField("Location") ?: throw IOException("Missing Drive upload location")
            }
            request(location, "PUT") { http ->
                http.setRequestProperty("Content-Type", mimeType)
                http.doOutput = true
                http.setFixedLengthStreamingMode(length)
                http.outputStream.use { source.copyTo(it) }
                http.checkStatus()
            }
        } catch (error: HttpError) {
            if (error.status != 409) throw error
            // A retry can get a conflict after the first upload completed without returning a response.
            val existing = get("$API/files/${Uri.encode(id)}?supportsAllDrives=true&fields=size,parents,trashed,sha256Checksum")
            if (!existing.matchesRecording(sha256, length) || existing.optBoolean("trashed") ||
                existing.optJSONArray("parents")?.optString(0) != folder) {
                throw error
            }
        }
    }

    private fun JSONObject.matchesRecording(sha256: String, length: Long): Boolean =
        optLong("size", -1) == length && optString("sha256Checksum").equals(sha256, ignoreCase = true)

    private suspend fun get(url: String): JSONObject = request(url, "GET") { http ->
        http.checkStatus()
        JSONObject(http.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    private suspend fun <T> request(url: String, method: String, block: (HttpURLConnection) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val uri = URI(url)
            if (uri.scheme != "https" || uri.host != "www.googleapis.com" ||
                uri.userInfo != null || uri.port !in listOf(-1, 443)) {
                continuation.resumeWithException(IOException("Unexpected Drive API location"))
                return@suspendCancellableCoroutine
            }
            val connection = try {
                uri.toURL().openConnection() as HttpURLConnection
            } catch (error: IOException) {
                continuation.resumeWithException(error)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { connection.disconnect() }
            try {
                connection.requestMethod = method
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("Authorization", "Bearer $token")
                continuation.resume(block(connection))
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            } finally {
                connection.disconnect()
            }
        }

    private fun HttpURLConnection.checkStatus() {
        val status = responseCode
        if (status in 200..299) return
        val reason = runCatching {
            errorStream?.bufferedReader(Charsets.UTF_8)?.use {
                JSONObject(it.readText()).getJSONObject("error").optJSONArray("errors")
                    ?.optJSONObject(0)?.optString("reason")
            }
        }.getOrNull()
        throw HttpError(status, reason)
    }
}
