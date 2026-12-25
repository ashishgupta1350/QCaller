package com.kitsumed.shizucallrecorder.enterprise

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import com.kitsumed.shizucallrecorder.BuildConfig
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal const val ENTERPRISE_LOG = "QCallerEnterprise"

internal data class CrmLead(
    val id: String,
    val name: String,
    val projectName: String?,
    val phoneMasked: String?,
    val stage: String,
    val lostReason: String?,
    val nextCallAt: Long?,
    val nextCallReason: String?,
    val attempts: Int,
    val lastCallAt: Long?,
    val reason: String?,
    val budget: String?,
    val configuration: String?,
    val purpose: String?,
    val notes: String?,
    val source: String?,
    val createdAt: Long? = null,
    /** When the lead's WhatsApp chat was last opened from QCaller. */
    val lastWhatsAppAt: Long? = null,
    /** The full number, sent to everyone who can see the lead. Shown, never stored on the phone. */
    val phone: String? = null,
    /** Hidden from the lists since then. */
    val archivedAt: Long? = null,
    /** The Meta lead form it came from, e.g. "Invert | App Development". */
    val formName: String? = null
) {
    companion object {
        fun parse(json: JSONObject) = CrmLead(
            id = json.getString("id"),
            name = json.optString("name").ifBlank { "?" },
            projectName = json.text("project_name"),
            phoneMasked = json.text("phone_masked"),
            stage = json.optString("stage", "new"),
            lostReason = json.text("lost_reason"),
            nextCallAt = json.time("next_call_at"),
            nextCallReason = json.text("next_call_reason"),
            attempts = json.optInt("attempts"),
            lastCallAt = json.time("last_call_at"),
            reason = json.text("reason"),
            budget = json.text("budget"),
            configuration = json.text("configuration"),
            purpose = json.text("purpose"),
            notes = json.text("notes"),
            source = json.text("source"),
            createdAt = json.time("created_at"),
            lastWhatsAppAt = json.time("last_whatsapp_at"),
            phone = json.text("phone"),
            archivedAt = json.time("archived_at"),
            formName = json.text("form_name")
        )
    }
}

internal data class CrmEvent(val id: String, val kind: String, val data: JSONObject?, val createdAt: Long, val userName: String?)

internal data class CrmCall(
    val id: String,
    val direction: String,
    val startedAt: Long,
    val durationSec: Long,
    val answered: Boolean,
    val status: String,
    val summary: String?,
    val score: Int?,
    val tips: List<String>,
    val nextStep: String?
)

/** A lead's pasted WhatsApp chat: how much of it the CRM has, and what the AI read in it. */
internal data class CrmChat(
    val status: String,
    val messageCount: Int,
    val lastMessageAt: Long,
    val summary: String?,
    val budget: String?,
    val configuration: String?,
    val purpose: String?,
    val nextStep: String?
) {
    companion object {
        fun parse(json: JSONObject): CrmChat {
            val analysis = json.optJSONObject("analysis")
            val needs = analysis?.optJSONObject("needs")
            return CrmChat(json.optString("status"), json.optInt("message_count"), json.optLong("last_message_at"), json.text("summary"),
                needs?.text("budget"), needs?.text("configuration"), needs?.text("purpose"), analysis?.text("next_step"))
        }
    }
}

internal data class LeadDetail(val lead: CrmLead, val chat: CrmChat?, val events: List<CrmEvent>, val calls: List<CrmCall>)

internal data class LookupResult(val known: Boolean, val leadId: String?, val name: String?, val masked: String?)

internal data class CallReceipt(val callId: String, val leadId: String?, val upload: Boolean)

internal data class CrmNotification(
    val id: String,
    val kind: String,
    val title: String,
    val body: String?,
    val leadId: String?,
    val createdAt: Long
)

internal data class Recording(val name: String, val type: String, val length: Long, val open: () -> InputStream?)

/**
 * Client for the QCaller phone API (QCaller-Enterprise/docs/device-api.md), built on HttpURLConnection like the Drive
 * and transcription code. Every request after pairing sends the bearer token and X-App-Version. A 401 forgets the
 * token. Nothing here logs the token, phone numbers or request bodies.
 */
internal class EnterpriseApi private constructor(
    private val context: Context,
    private val server: String,
    private val token: String?
) {
    open class Failure(message: String?) : IOException(message)
    class HttpError(val status: Int, message: String?) : Failure(message)
    class Unpaired : Failure("This phone was unpaired")

    suspend fun claim(code: String): JSONObject = json("POST", "/api/device/claim", JSONObject()
        .put("code", code)
        .put("label", listOf(Build.MANUFACTURER, Build.MODEL).filter(String::isNotBlank).distinct().joinToString(" ").take(80))
        .put("app_version", BuildConfig.VERSION_NAME))

    suspend fun me(): JSONObject = json("GET", "/api/device/me")

    suspend fun unpair() { json("POST", "/api/device/unpair", JSONObject()) }

    suspend fun today(): List<CrmLead> = json("GET", "/api/device/today").items().map(CrmLead::parse)

    suspend fun dailyActivity(day: String): DailyActivity = DailyActivity.parse(
        json("GET", "/api/device/activity?day=${Uri.encode(day)}")
    )

    suspend fun upcomingFollowUps(): Pair<List<ScheduledFollowUp>, Long> {
        val response = json("GET", "/api/device/followups")
        val followUps = response.items().mapNotNull { item ->
            val id = item.text("id")?.takeIf(EnterpriseRules::isServerId) ?: return@mapNotNull null
            val at = item.time("next_call_at") ?: return@mapNotNull null
            ScheduledFollowUp(id, item.text("name").orEmpty(), at)
        }
        return followUps to response.optLong("server_time")
    }

    suspend fun leads(archived: Boolean = false): List<CrmLead> {
        val leads = mutableListOf<CrmLead>()
        var cursor = ""
        while (true) {
            val page = json("GET", "/api/device/leads?page=1&after=${Uri.encode(cursor)}" + if (archived) "&archived=1" else "")
            leads += page.items().map(CrmLead::parse)
            val next = page.text("next_cursor") ?: break
            if (next <= cursor) throw Failure("The CRM returned an invalid lead page.")
            cursor = next
        }
        return leads.sortedWith(compareBy<CrmLead> { it.name.lowercase() }.thenBy(CrmLead::id))
    }

    suspend fun lead(id: String): LeadDetail = leadDetail(json("GET", "/api/device/leads/${path(id)}"))

    suspend fun addLead(name: String, phone: String, source: String): LeadDetail = leadDetail(
        json("POST", "/api/device/leads", JSONObject().put("name", name).put("phone", phone).put("source", source))
    )

    /** Adds pasted WhatsApp text to the lead's chat and returns how many messages were new. */
    suspend fun saveChat(id: String, text: String): Int =
        json("PUT", "/api/device/leads/${path(id)}/chat", JSONObject().put("text", text)).optInt("added")

    private fun leadDetail(detail: JSONObject): LeadDetail {
        val events = detail.optJSONArray("events").objects().map {
            CrmEvent(it.optString("id"), it.optString("kind"), it.optJSONObject("data"), it.optLong("created_at"), it.text("user_name"))
        }
        val calls = detail.optJSONArray("calls").objects().map { call ->
            val analysis = call.optJSONObject("analysis")
            CrmCall(
                id = call.optString("id"),
                direction = call.optString("direction", "out"),
                startedAt = call.optLong("started_at"),
                durationSec = call.optLong("duration_sec"),
                answered = call.optInt("answered", if (call.optBoolean("answered")) 1 else 0) != 0,
                status = call.optString("status"),
                summary = call.text("summary") ?: analysis?.text("summary"),
                score = if (call.isNull("score")) null else call.optInt("score"),
                tips = analysis?.optJSONArray("tips")?.let { tips -> List(tips.length()) { tips.optString(it) } }
                    ?.filter(String::isNotBlank).orEmpty(),
                nextStep = analysis?.text("next_step")
            )
        }
        return LeadDetail(CrmLead.parse(detail.getJSONObject("lead")), detail.optJSONObject("chat")?.let(CrmChat::parse), events, calls)
    }

    suspend fun archive(id: String, archived: Boolean): CrmLead =
        CrmLead.parse(json("POST", "/api/device/leads/${path(id)}/archive", JSONObject().put("archived", archived)))

    suspend fun leadStats(): LeadStats = LeadStats.parse(json("GET", "/api/device/dashboard"))

    /** The full number, only to start the call or open its WhatsApp chat. Callers must not store it. */
    suspend fun dial(id: String, whatsApp: Boolean = false): String =
        json("GET", "/api/device/leads/${path(id)}/dial" + if (whatsApp) "?for=whatsapp" else "").text("phone")
        ?: throw Failure("No number for this lead")

    suspend fun stage(id: String, stage: String, lostReason: String?): CrmLead = CrmLead.parse(
        json("POST", "/api/device/leads/${path(id)}/stage", JSONObject().put("stage", stage).putOpt("lost_reason", lostReason))
    )

    /** With [callId] the CRM adds the note once, even when the reply is lost and it is sent again. */
    suspend fun note(id: String, text: String, callId: String? = null) {
        json("POST", "/api/device/leads/${path(id)}/note", JSONObject().put("text", text).putOpt("call_id", callId))
    }

    suspend fun updateNeeds(id: String, budget: String?, configuration: String?, purpose: String?): CrmLead = CrmLead.parse(
        json("PUT", "/api/device/leads/${path(id)}",
            JSONObject().putOpt("budget", budget).putOpt("configuration", configuration).putOpt("purpose", purpose))
    )

    suspend fun followUp(id: String, at: Long?, reason: String?): CrmLead = CrmLead.parse(
        json("POST", "/api/device/leads/${path(id)}/followup",
            JSONObject().put("at", at ?: JSONObject.NULL).putOpt("reason", reason))
    )

    /** The rep's leads as number keys, so calls with them are known however they were dialled, with the number for display. */
    suspend fun leadKeys(): List<CachedLead> = json("GET", "/api/device/lead-keys").items().mapNotNull { item ->
        val key = item.text("key")?.takeIf { it.length == 64 } ?: return@mapNotNull null
        CachedLead(key, true, item.text("lead_id")?.takeIf(EnterpriseRules::isServerId), item.text("name"), item.text("phone") ?: item.text("phone_masked"))
    }

    suspend fun lookup(phone: String): LookupResult {
        val result = json("POST", "/api/device/lookup", JSONObject().put("phone", phone))
        val lead = result.optJSONObject("lead")
        return LookupResult(result.optBoolean("known"), lead?.text("id")?.takeIf(EnterpriseRules::isServerId),
            lead?.text("name"), lead?.text("phone") ?: lead?.text("phone_masked"))
    }

    suspend fun postCall(body: JSONObject): CallReceipt {
        val receipt = json("POST", "/api/device/calls", body)
        return CallReceipt(receipt.getString("call_id"), receipt.text("lead_id")?.takeIf(EnterpriseRules::isServerId),
            receipt.optBoolean("upload"))
    }

    suspend fun saveCallDetails(callId: String, details: JSONObject): CrmLead = CrmLead.parse(
        json("PUT", "/api/device/calls/${path(callId)}/details", details)
    )

    /** Streams the recording with an exact Content-Length; the file is never loaded into memory. */
    suspend fun putRecording(callId: String, recording: Recording) {
        request("PUT", "/api/device/calls/${path(callId)}/recording", timeout = 300_000, send = { http ->
            http.setRequestProperty("Content-Type", recording.type)
            http.doOutput = true
            http.setFixedLengthStreamingMode(recording.length)
            val source = recording.open() ?: throw Failure("Recording is no longer available")
            source.use { input ->
                http.outputStream.use { output ->
                    val copied = input.copyTo(output, 64 * 1024)
                    if (copied != recording.length) throw IOException("Recording changed while uploading")
                }
            }
        }) { readJson(it) }
    }

    suspend fun registerPush(address: String) {
        json("PUT", "/api/device/push", JSONObject().put("token", address))
    }

    suspend fun notifications(since: Long): Pair<List<CrmNotification>, Long> {
        val query = if (since > 0) "?since=$since" else ""
        val result = json("GET", "/api/device/notifications$query")
        val items = result.items().mapNotNull {
            CrmNotification(
                id = it.text("id") ?: return@mapNotNull null,
                kind = it.optString("kind"),
                title = it.optString("title"),
                body = it.text("body"),
                leadId = it.text("lead_id")?.takeIf(EnterpriseRules::isServerId),
                createdAt = it.optLong("created_at")
            )
        }
        return items to result.optLong("server_time", System.currentTimeMillis())
    }

    private suspend fun json(method: String, path: String, body: JSONObject? = null): JSONObject =
        request(method, path, send = body?.let { payload ->
            { http ->
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                http.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                http.doOutput = true
                http.setFixedLengthStreamingMode(bytes.size)
                http.outputStream.use { it.write(bytes) }
            }
        }) { readJson(it) }

    private suspend fun <T> request(
        method: String,
        path: String,
        timeout: Int = 30_000,
        send: ((HttpURLConnection) -> Unit)? = null,
        receive: (HttpURLConnection) -> T
    ): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val connection = try {
                URI(server + path).toURL().openConnection() as HttpURLConnection
            } catch (error: Exception) {
                continuation.resumeWithException(Failure("Bad CRM address"))
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { connection.disconnect() }
            try {
                connection.requestMethod = method
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = timeout
                connection.useCaches = false
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("X-App-Version", BuildConfig.VERSION_NAME)
                token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                send?.invoke(connection)
                val status = connection.responseCode
                if (status !in 200..299) {
                    val message = runCatching {
                        connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { JSONObject(it.readText()).optString("error") }
                    }.getOrNull()?.takeIf(String::isNotBlank)
                    Log.w(ENTERPRISE_LOG, "$method ${logPath(path)} HTTP $status")
                    if (status == 401 && token != null) {
                        Enterprise.unpairedByServer(context)
                        throw Unpaired()
                    }
                    throw HttpError(status, message)
                }
                continuation.resume(receive(connection))
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun readJson(connection: HttpURLConnection): JSONObject =
        connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText().ifBlank { "{}" }) }

    companion object {
        /** API for the paired CRM, or null when this phone isn't paired. */
        fun paired(context: Context): EnterpriseApi? {
            val session = EnterpriseSession.get(context)
            val server = session.account.value?.server ?: return null
            val token = session.token() ?: return null
            return EnterpriseApi(context.applicationContext, server, token)
        }

        fun forPairing(context: Context, server: String) = EnterpriseApi(context.applicationContext, server, null)

        /** Network trouble and server-side errors are retried with back-off; other 4xx answers are final. */
        fun isRetryable(error: Throwable): Boolean =
            (error is HttpError && (error.status >= 500 || error.status == 408 || error.status == 429)) ||
                (error is IOException && error !is Failure)

        private fun path(id: String): String {
            require(EnterpriseRules.isServerId(id) || EnterpriseRules.isCrmCallId(id))
            return Uri.encode(id)
        }

        /** Logs the endpoint shape only, never ids or query values. */
        private fun logPath(path: String): String = path.substringBefore('?')
            .replace(Regex("/(ld|c|n|u)[-_][A-Za-z0-9_-]+"), "/{id}")
    }
}

internal fun JSONObject.text(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf(String::isNotBlank)

internal fun JSONObject.time(name: String): Long? = if (isNull(name)) null else optLong(name).takeIf { it > 0 }

private fun JSONObject.items(): List<JSONObject> = optJSONArray("items").objects()

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else List(length()) { optJSONObject(it) }.filterNotNull()
