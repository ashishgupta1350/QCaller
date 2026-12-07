package com.kitsumed.shizucallrecorder.enterprise

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telecom.Call
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.kitsumed.shizucallrecorder.MainActivity
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How a CRM lead's number is shown to the rep: the lead name and, for reps, only the masked number. */
internal data class LeadIdentity(val name: String?, val masked: String?)

/** Choices from the after-call sheet. [sendToCrm] is null when the policy already decided. */
internal data class AfterCallAnswer(
    val sendToCrm: Boolean?,
    val answered: Boolean,
    val stage: String?,
    val lostReason: String?,
    val followUpSet: Boolean,
    val followUpAt: Long?,
    val note: String?
)

/**
 * QCaller Enterprise glue: pairing, the after-call queue, masking and background work.
 * Every entry point returns early when the phone isn't paired, so QCaller behaves exactly as before.
 */
internal object Enterprise {
    const val ACTION_OPEN_LEAD = "com.callarchive.phone.OPEN_CRM_LEAD"
    const val ACTION_AFTER_CALL = "com.callarchive.phone.CRM_AFTER_CALL"
    const val EXTRA_LEAD_ID = "lead_id"
    const val PAIR_SCHEME = "qcaller-enterprise"

    private const val UPLOAD_WORK = "qcaller-crm-upload"
    private const val UPLOAD_LATER_WORK = "qcaller-crm-upload-later"
    private const val POLL_WORK = "qcaller-crm-poll"
    private const val POLL_NOW_WORK = "qcaller-crm-poll-now"
    private const val UPDATES_CHANNEL = "crm_updates"
    private const val AFTER_CALL_CHANNEL = "crm_after_call"
    private const val AFTER_CALL_NOTIFICATION = 5120
    private const val UNPAIRED_NOTIFICATION = 5121
    private const val NOTIFICATION_TAG = "crm"
    /** Gives the rep time to answer the after-call sheet before an automatic upload. */
    val SHEET_GRACE_MILLIS = TimeUnit.MINUTES.toMillis(2)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun isPaired(context: Context): Boolean = EnterpriseSession.get(context).isPaired

    // ---- Pairing ----

    suspend fun pair(context: Context, link: PairLink) {
        val app = context.applicationContext
        val claim = EnterpriseApi.forPairing(app, link.server).claim(link.code)
        val token = claim.optString("token").takeIf(String::isNotBlank) ?: throw EnterpriseApi.Failure(null)
        withContext(Dispatchers.IO) {
            EnterpriseStore.get(app).clear()
            EnterpriseSession.get(app).paired(link.server, token, claim.optJSONObject("user") ?: org.json.JSONObject())
        }
        runCatching { refreshMe(app) }
        schedulePolling(app)
        pollNow(app)
    }

    suspend fun unpair(context: Context) {
        val app = context.applicationContext
        runCatching { withTimeoutOrNull(10_000) { EnterpriseApi.paired(app)?.unpair() } }
        forget(app, byServer = false)
    }

    suspend fun refreshMe(context: Context) {
        val api = EnterpriseApi.paired(context) ?: return
        val me = api.me()
        withContext(Dispatchers.IO) { EnterpriseSession.get(context).saveMe(me) }
    }

    /** The server rejected the token (401): EnterpriseApi already cleared it. */
    fun unpairedByServer(context: Context) {
        forget(context.applicationContext, byServer = true)
        notify(context, UNPAIRED_NOTIFICATION, UPDATES_CHANNEL, context.getString(R.string.enterprise_unpaired),
            context.getString(R.string.enterprise_unpaired_detail), openApp(context, ACTION_AFTER_CALL, null))
    }

    private fun forget(app: Context, byServer: Boolean) {
        EnterpriseSession.get(app).forget(byServer)
        runCatching { EnterpriseStore.get(app).clear() }
        val manager = WorkManager.getInstance(app)
        listOf(UPLOAD_WORK, UPLOAD_LATER_WORK, POLL_WORK, POLL_NOW_WORK).forEach { manager.cancelUniqueWork(it) }
        app.getSystemService(NotificationManager::class.java)?.cancel(AFTER_CALL_NOTIFICATION)
    }

    /** On every app open: refresh settings, poll notifications and resume queued uploads. */
    fun appOpened(context: Context) {
        val app = context.applicationContext
        if (!isPaired(app)) return
        schedulePolling(app)
        pollNow(app)
        scope.launch {
            runCatching {
                val store = EnterpriseStore.get(app)
                store.prune()
                store.lead("") // Loads the lead cache off the main thread.
                if (store.hasUploads()) requestUpload(app)
                if (store.pendingSheet() == null) app.getSystemService(NotificationManager::class.java)?.cancel(AFTER_CALL_NOTIFICATION)
            }
        }
    }

    private fun schedulePolling(app: Context) {
        val periodic = PeriodicWorkRequestBuilder<EnterprisePollWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(POLL_WORK, ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    private fun pollNow(app: Context) {
        val request = OneTimeWorkRequestBuilder<EnterprisePollWorker>().setConstraints(online).build()
        WorkManager.getInstance(app).enqueueUniqueWork(POLL_NOW_WORK, ExistingWorkPolicy.KEEP, request)
    }

    fun requestUpload(context: Context, delayMillis: Long = 0) {
        val app = context.applicationContext
        val builder = OneTimeWorkRequestBuilder<EnterpriseUploadWorker>()
            .setConstraints(online)
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        if (delayMillis > 0) {
            builder.setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            WorkManager.getInstance(app).enqueueUniqueWork(UPLOAD_LATER_WORK, ExistingWorkPolicy.REPLACE, builder.build())
        } else {
            WorkManager.getInstance(app).enqueueUniqueWork(UPLOAD_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, builder.build())
        }
    }

    // ---- Masking ----

    /**
     * Lead name and masked number for a number that belongs to a cached CRM lead. Masking applies to reps only.
     * Limitation: Android's own call log (and the system dialer, if QCaller isn't the default phone app) still
     * stores and can show the real number; QCaller only controls its own screens and notifications.
     */
    fun identity(context: Context, number: String?): LeadIdentity? {
        val account = EnterpriseSession.get(context).account.value ?: return null
        val e164 = EnterpriseRules.normalizePhone(number) ?: return null
        val lead = runCatching { EnterpriseStore.get(context).lead(EnterpriseRules.numberKey(e164)) }.getOrNull() ?: return null
        if (lead.name == null) return null
        return LeadIdentity(lead.name, if (account.isRep) lead.masked ?: EnterpriseRules.maskPhone(e164) else null)
    }

    /** Looks up an incoming caller once. Returns true when a lead name became available. */
    suspend fun lookupCaller(context: Context, number: String?): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!isPaired(app)) return@withContext false
        val e164 = EnterpriseRules.normalizePhone(number) ?: return@withContext false
        val key = EnterpriseRules.numberKey(e164)
        val store = EnterpriseStore.get(app)
        if (store.lead(key) != null) return@withContext false
        val api = EnterpriseApi.paired(app) ?: return@withContext false
        val result = runCatching { withTimeoutOrNull(8_000) { api.lookup(e164) } }.getOrNull() ?: return@withContext false
        if (!result.known) return@withContext false
        store.cacheLead(CachedLead(key, true, result.leadId, result.name, result.masked))
        result.name != null
    }

    /** Remembers which lead a Today/lead-screen call belongs to, so the call is matched to it for certain. */
    fun rememberDial(context: Context, leadId: String, name: String, masked: String?, e164: String) {
        val store = EnterpriseStore.get(context)
        val key = EnterpriseRules.numberKey(e164)
        store.rememberDial(key, leadId)
        store.cacheLead(CachedLead(key, true, leadId, name, masked ?: EnterpriseRules.maskPhone(e164)))
    }

    // ---- After a call ----

    fun callEnded(context: Context, details: Call.Details) {
        if (details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)) return
        val app = context.applicationContext
        if (!isPaired(app)) return
        val number = details.handle?.schemeSpecificPart
        val incoming = details.callDirection == Call.Details.DIRECTION_INCOMING
        val created = details.creationTimeMillis
        val connected = details.connectTimeMillis
        val contactName = details.contactDisplayName?.takeIf(String::isNotBlank)
        val ended = System.currentTimeMillis()
        scope.launch {
            runCatching { recordCall(app, number, incoming, created, connected, ended, contactName) }
        }
    }

    private fun recordCall(app: Context, number: String?, incoming: Boolean, created: Long, connected: Long, ended: Long, contactName: String?) {
        val account = EnterpriseSession.get(app).account.value ?: return
        val e164 = EnterpriseRules.normalizePhone(number) ?: return
        val key = EnterpriseRules.numberKey(e164)
        val store = EnterpriseStore.get(app)
        val answered = connected > 0
        val duration = if (answered) ((ended - connected) / 1000).coerceAtLeast(0) else 0
        val started = created.takeIf { it > 0 } ?: (ended - duration * 1000)
        val dialedLead = store.dialedLead(key, started)
        val cached = store.lead(key)
        val isLead = dialedLead != null || cached?.known == true
        val policy = account.settings?.policy ?: UploadPolicy.Choose
        val decision = when (EnterpriseRules.uploadDecision(policy, isLead)) {
            UploadDecision.Upload -> EnterpriseStore.UPLOAD
            UploadDecision.Ask -> EnterpriseStore.ASK
            // "leads" policy and the number isn't known locally: the worker asks POST /lookup.
            UploadDecision.Skip -> EnterpriseStore.LOOKUP
        }
        val sheet = decision != EnterpriseStore.LOOKUP
        val label = cached?.name ?: contactName ?: EnterpriseRules.maskPhone(e164)
        val rowId = store.insertCall(ContentValues().apply {
            put("key", key)
            put("direction", if (incoming) "in" else "out")
            put("started_at", started)
            put("ended_at", ended)
            put("duration_sec", duration)
            put("answered", if (answered) 1 else 0)
            put("lead_id", dialedLead ?: cached?.leadId)
            put("label", label)
            put("contact_name", contactName)
            put("decision", decision)
            put("sheet", if (sheet) 1 else 0)
        })
        if (rowId <= 0) return // Already queued by the other call detector.
        when (decision) {
            EnterpriseStore.UPLOAD -> requestUpload(app, SHEET_GRACE_MILLIS + 5_000)
            EnterpriseStore.LOOKUP -> requestUpload(app, 30_000)
        }
        if (sheet) notify(app, AFTER_CALL_NOTIFICATION, AFTER_CALL_CHANNEL, app.getString(R.string.enterprise_after_call_title),
            label, openApp(app, ACTION_AFTER_CALL, null))
    }

    fun recordingFinished(context: Context, uri: Uri, number: String, direction: CallDirection) {
        val app = context.applicationContext
        if (!isPaired(app)) return
        val e164 = EnterpriseRules.normalizePhone(number) ?: return
        val finished = System.currentTimeMillis()
        scope.launch {
            runCatching {
                EnterpriseStore.get(app).recordingFinished(RecordingStorage.identity(uri), uri.toString(),
                    EnterpriseRules.numberKey(e164), if (direction == CallDirection.INCOMING) "in" else "out", finished)
            }
        }
    }

    /** True when the recording goes to the CRM, which transcribes it, so QCaller skips on-phone transcription. */
    fun isSentToCrm(context: Context, uri: Uri): Boolean =
        isPaired(context) && runCatching { EnterpriseStore.get(context).isSentToCrm(RecordingStorage.identity(uri)) }.getOrDefault(false)

    suspend fun answerSheet(context: Context, call: QueuedCall, answer: AfterCallAnswer) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val store = EnterpriseStore.get(app)
        val current = store.call(call.rowId) ?: return@withContext
        if (current.decision == EnterpriseStore.ASK && answer.sendToCrm == false) {
            // Keep private: nothing at all is sent, not even the call details.
            store.delete(current.rowId)
        } else {
            store.update(current.rowId, ContentValues().apply {
                put("sheet", 0)
                if (current.crmCallId == null) put("answered", if (answer.answered) 1 else 0)
                put("note", answer.note?.trim()?.takeIf(String::isNotEmpty)?.take(2000))
                put("note_sent", 0)
                put("stage", answer.stage)
                put("lost_reason", answer.lostReason)
                put("stage_sent", 0)
                put("followup_set", if (answer.followUpSet) 1 else 0)
                if (answer.followUpAt == null) putNull("followup_at") else put("followup_at", answer.followUpAt)
                put("followup_sent", 0)
                put("decision", EnterpriseStore.UPLOAD)
            })
            requestUpload(app)
        }
        if (store.pendingSheet() == null) app.getSystemService(NotificationManager::class.java)?.cancel(AFTER_CALL_NOTIFICATION)
    }

    /** Closes the sheet of a call that uploads anyway (policy "all" or "leads"). */
    suspend fun skipSheet(context: Context, call: QueuedCall) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val store = EnterpriseStore.get(app)
        if (call.decision == EnterpriseStore.ASK) return@withContext
        store.update(call.rowId, ContentValues().apply { put("sheet", 0) })
        if (call.decision == EnterpriseStore.UPLOAD) requestUpload(app)
        if (store.pendingSheet() == null) app.getSystemService(NotificationManager::class.java)?.cancel(AFTER_CALL_NOTIFICATION)
    }

    // ---- Notifications ----

    fun postCrmNotification(context: Context, item: CrmNotification) {
        val open = openApp(context, ACTION_OPEN_LEAD, item.leadId)
        notify(context, item.id.hashCode() and Int.MAX_VALUE, UPDATES_CHANNEL, item.title.ifBlank {
            context.getString(R.string.enterprise_title)
        }, item.body, open, tag = NOTIFICATION_TAG)
    }

    private fun openApp(context: Context, action: String, leadId: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (leadId != null) {
            intent.setData(Uri.Builder().scheme("qcaller").authority("crm-lead").appendPath(leadId).build())
                .putExtra(EXTRA_LEAD_ID, leadId)
        }
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    @SuppressLint("MissingPermission")
    private fun notify(context: Context, id: Int, channel: String, title: String, text: String?, open: PendingIntent, tag: String? = null) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        val channelName = if (channel == AFTER_CALL_CHANNEL) R.string.enterprise_after_call_channel else R.string.enterprise_updates_channel
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(channel, context.getString(channelName), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val public = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_qcaller_call)
            .setContentTitle(context.getString(R.string.enterprise_title))
            .setContentIntent(open)
            .build()
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_qcaller_call)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(text?.let { NotificationCompat.BigTextStyle().bigText(it) })
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .build()
        try {
            manager.notify(tag, id, notification)
        } catch (_: SecurityException) {
            // Notification access changed meanwhile.
        }
    }
}
