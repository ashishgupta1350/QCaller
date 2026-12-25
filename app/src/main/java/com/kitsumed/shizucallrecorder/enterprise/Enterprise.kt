package com.kitsumed.shizucallrecorder.enterprise

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.telecom.Call
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.kitsumed.shizucallrecorder.MainActivity
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.phone.displayPhoneNumber
import com.kitsumed.shizucallrecorder.phone.phoneRegion
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.utils.AppLogger
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How a CRM lead is shown on QCaller's screens: its name. [masked] is always null now: everyone sees the full number. */
internal data class LeadIdentity(val name: String?, val masked: String?)

/** Choices from the after-call sheet. [sendToCrm] is null when the policy already decided. */
internal data class AfterCallAnswer(
    val sendToCrm: Boolean?,
    val answered: Boolean,
    val stage: String?,
    val lostReason: String?,
    val budget: String?,
    val configuration: String?,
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
    private const val NEW_LEAD_CHANNEL = "crm_new_leads"
    private const val AFTER_CALL_CHANNEL = "crm_after_call"
    private const val FOLLOW_UP_CHANNEL = "crm_follow_up"
    private const val AFTER_CALL_NOTIFICATION = 5120
    private const val UNPAIRED_NOTIFICATION = 5121
    private const val NOTIFICATION_TAG = "crm"
    private const val TAG = "Enterprise"
    /** Gives the rep time to answer the after-call sheet before an automatic upload. */
    val SHEET_GRACE_MILLIS = TimeUnit.MINUTES.toMillis(2)

    private const val CALL_STARTED = "started"
    private const val CALL_HANDLED = "handled"
    private val callEndLock = Mutex()
    /** Counts taps on the after-call notification, which bring back the review list the rep had closed. */
    val sheetRequests = MutableStateFlow(0)
    /** Counts taps on "Review calls", which opens the list of recent lead calls. */
    val reviewRequests = MutableStateFlow(0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun isPaired(context: Context): Boolean = EnterpriseSession.get(context).isPaired

    // ---- Pairing ----

    /** Runs to the end even if the screen closes: the code works once, so a half-finished pairing couldn't be repeated. */
    suspend fun pair(context: Context, link: PairLink) {
        val app = context.applicationContext
        scope.async { claimPairing(app, link) }.await()
    }

    private suspend fun claimPairing(app: Context, link: PairLink) {
        check(EnterpriseSession.get(app).enabled.value)
        val claim = EnterpriseApi.forPairing(app, link.server).claim(link.code)
        val token = claim.optString("token").takeIf(String::isNotBlank) ?: throw EnterpriseApi.Failure(null)
        withContext(Dispatchers.IO) {
            EnterpriseStore.get(app).clear()
            FollowUpReminders.reset(app)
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
        FollowUpReminders.reset(app)
        runCatching { EnterpriseStore.get(app).clear() }
        cancelBackgroundWork(app)
    }

    fun cancelBackgroundWork(app: Context) {
        FollowUpReminders.pause(app)
        val manager = WorkManager.getInstance(app)
        listOf(UPLOAD_WORK, UPLOAD_LATER_WORK, POLL_WORK, POLL_NOW_WORK).forEach { manager.cancelUniqueWork(it) }
        app.getSystemService(NotificationManager::class.java)?.cancel(AFTER_CALL_NOTIFICATION)
    }

    /** On every app open: refresh settings, poll notifications and resume queued uploads. */
    fun appOpened(context: Context) {
        val app = context.applicationContext
        if (!isPaired(app)) return
        schedulePolling(app)
        FollowUpReminders.restore(app)
        pollNow(app)
        scope.launch {
            runCatching {
                val store = EnterpriseStore.get(app)
                catchUpDialedCalls(app)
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

    internal fun pollNow(app: Context, replace: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<EnterprisePollWorker>().setConstraints(online).build()
        WorkManager.getInstance(app).enqueueUniqueWork(POLL_NOW_WORK, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
    }

    fun followUpChanged(context: Context, leadId: String) {
        FollowUpReminders.dropLead(context, leadId)
        if (FollowUpReminders.enabled(context)) pollNow(context.applicationContext, replace = true)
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
            // Appending behind a run that waits to retry would wait with it (up to hours), so only a live run is appended to.
            scope.launch {
                val manager = WorkManager.getInstance(app)
                val running = runCatching { manager.getWorkInfosForUniqueWork(UPLOAD_WORK).get().any { it.state == WorkInfo.State.RUNNING } }
                    .getOrDefault(true)
                manager.enqueueUniqueWork(UPLOAD_WORK,
                    if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, builder.build())
            }
        }
    }

    // ---- Lead names on QCaller's screens ----

    /** Lead name for a number that belongs to a cached CRM lead. Numbers are no longer masked, for reps either. */
    fun identity(context: Context, number: String?): LeadIdentity? {
        EnterpriseSession.get(context).account.value ?: return null
        val e164 = EnterpriseRules.normalizePhone(number) ?: return null
        val lead = runCatching { EnterpriseStore.get(context).lead(EnterpriseRules.numberKey(e164)) }.getOrNull() ?: return null
        if (lead.name == null) return null
        return LeadIdentity(lead.name, null)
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
        AppLogger.i(TAG, "Call ended (state ${if (Build.VERSION.SDK_INT >= 31) details.state else "unknown"}); paired=${isPaired(context)}")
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
                .onFailure { AppLogger.w(TAG, "Could not queue the call for the CRM", it) }
        }
    }

    /** Remembers on disk that a call is going on: Android may close QCaller before the call ends. */
    fun callStartedFromPhoneState(context: Context) {
        val now = System.currentTimeMillis()
        val session = phoneSession(context)
        if (now - session.getLong(CALL_STARTED, 0) > TimeUnit.HOURS.toMillis(6)) session.edit(commit = true) { putLong(CALL_STARTED, now) }
    }

    private fun phoneSession(context: Context) = context.getSharedPreferences("phone_call_session", Context.MODE_PRIVATE)

    /**
     * Call end seen through the phone-state broadcast, used when another app (e.g. the OnePlus dialer) is the phone app
     * and QCaller's call screen never sees the call. The details come from the system call log.
     */
    fun callEndedFromPhoneState(context: Context) {
        val app = context.applicationContext
        val started = phoneSession(app).getLong(CALL_STARTED, 0)
        if (started == 0L) return // The end was already handled: Android repeats this broadcast.
        phoneSession(app).edit(commit = true) { remove(CALL_STARTED) }
        if (!isPaired(app)) return
        // When QCaller is the phone app, QCallerInCallService reports the call with exact times.
        if (isDefaultDialer(app)) return
        val ended = System.currentTimeMillis()
        AppLogger.i(TAG, "Call ended (phone state)")
        val manager = WorkManager.getInstance(app)
        val backup = "qcaller-crm-call-end-$ended"
        manager.enqueueUniqueWork(backup, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<CallEndWorker>()
            .setInitialDelay(30, TimeUnit.SECONDS)
            .setInputData(workDataOf(CallEndWorker.STARTED to started, CallEndWorker.ENDED to ended)).build())
        scope.launch { if (queueLoggedCalls(app, started, ended)) manager.cancelUniqueWork(backup) }
    }

    /**
     * Queues every call of one busy period of the phone ([started] to [ended]) from the system call log, so a second
     * caller ringing in doesn't hide the first call. Returns false when the log had nothing to queue.
     */
    suspend fun queueLoggedCalls(app: Context, started: Long, ended: Long): Boolean = callEndLock.withLock {
        try {
            // Calls handled earlier stay out: the rep may have chosen to keep them private.
            val from = maxOf(started - TimeUnit.SECONDS.toMillis(30), phoneSession(app).getLong(CALL_HANDLED, 0) + 1)
            fun logged() = loggedCalls(app, from, ended + TimeUnit.MINUTES.toMillis(1))
            // The phone app writes the call log a moment after the call ends, one call at a time.
            var calls = emptyList<LoggedCall>()
            for (attempt in 1..10) {
                delay(1_000)
                if (logged().isEmpty()) continue
                delay(1_500)
                calls = logged().sortedBy { it.date }
                break
            }
            if (calls.isEmpty()) {
                AppLogger.w(TAG, "Call ended but it isn't in the call log; not queued")
                return@withLock false
            }
            val ends = EnterpriseRules.endTimes(calls.map { it.date to it.durationSec }, ended)
            calls.zip(ends).forEach { (call, end) ->
                val connected = if (call.durationSec > 0) end - call.durationSec * 1000 else 0L
                recordCall(app, call.number, call.incoming, call.date, connected, end, call.name)
            }
            phoneSession(app).edit(commit = true) { putLong(CALL_HANDLED, calls.last().date) }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.w(TAG, "Could not queue the call for the CRM", error)
            false
        }
    }

    /**
     * Queues calls to dialled leads that the call detectors missed (for example made before this version), so every
     * call started from Today reaches the CRM. Runs on app open; dials are kept for a day.
     */
    private fun catchUpDialedCalls(app: Context) {
        val store = EnterpriseStore.get(app)
        val now = System.currentTimeMillis()
        for ((key, at) in store.recentDials(now - TimeUnit.DAYS.toMillis(1))) {
            val call = loggedCalls(app, at - TimeUnit.MINUTES.toMillis(1), at + TimeUnit.MINUTES.toMillis(10))
                .firstOrNull { !it.incoming && EnterpriseRules.normalizePhone(it.number)?.let(EnterpriseRules::numberKey) == key }
                ?: continue
            // A call that may still be going on is left to the live call-end path.
            if (now - (call.date + call.durationSec * 1000) < TimeUnit.MINUTES.toMillis(5)) continue
            if (store.hasCallNear(key, call.date)) continue
            AppLogger.i(TAG, "Catching up a call to a dialled lead that wasn't queued")
            val ended = call.date + call.durationSec * 1000
            recordCall(app, call.number, false, call.date, if (call.durationSec > 0) call.date else 0L, ended, call.name, askRep = false)
        }
    }

    private class LoggedCall(val number: String, val incoming: Boolean, val date: Long, val durationSec: Long, val name: String?)

    /** Calls in the system call log that started between [from] and [to], newest first. */
    private fun loggedCalls(app: Context, from: Long, to: Long): List<LoggedCall> {
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return emptyList()
        return app.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.CACHED_NAME),
            "${CallLog.Calls.DATE} BETWEEN ? AND ?",
            arrayOf(from.toString(), to.toString()),
            "${CallLog.Calls.DATE} DESC"
        )?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val number = cursor.getString(0)?.takeIf(String::isNotBlank) ?: continue
                    val incoming = when (cursor.getInt(1)) {
                        CallLog.Calls.OUTGOING_TYPE -> false
                        CallLog.Calls.INCOMING_TYPE, CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> true
                        else -> continue
                    }
                    add(LoggedCall(number, incoming, cursor.getLong(2), cursor.getLong(3), cursor.getString(4)?.takeIf(String::isNotBlank)))
                }
            }
        }.orEmpty()
    }

    private fun isDefaultDialer(app: Context): Boolean =
        app.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true

    /** [askRep] false (catch-up of old calls): no after-call sheet, and calls that would need the rep's consent are skipped. */
    private fun recordCall(app: Context, number: String?, incoming: Boolean, created: Long, connected: Long, ended: Long, contactName: String?,
                           askRep: Boolean = true) {
        val session = EnterpriseSession.get(app)
        if (!session.acceptsCall(created)) return
        val account = session.account.value
            ?: return AppLogger.w(TAG, "Call ended but there is no paired account yet; not queued")
        val e164 = EnterpriseRules.normalizePhone(number)
            ?: return AppLogger.i(TAG, "Call ended with a number that is not a phone number; not queued")
        val key = EnterpriseRules.numberKey(e164)
        val store = EnterpriseStore.get(app)
        val answered = connected > 0
        val duration = if (answered) ((ended - connected) / 1000).coerceAtLeast(0) else 0
        val started = created.takeIf { it > 0 } ?: (ended - duration * 1000)
        val dialedLead = store.dialedLead(key, started)
        val cached = store.lead(key)
        val isLead = dialedLead != null || cached?.known == true
        val policy = account.settings?.policy ?: UploadPolicy.Choose
        val upload = EnterpriseRules.uploadDecision(policy, isLead)
        val decision = when (upload) {
            UploadDecision.Upload -> EnterpriseStore.UPLOAD
            UploadDecision.Ask -> EnterpriseStore.ASK
            // "leads" policy and the number isn't known locally: the worker asks POST /lookup.
            UploadDecision.Skip -> EnterpriseStore.LOOKUP
        }
        // Calls with people who aren't CRM leads stay on the phone: no card, nothing sent.
        if (decision == EnterpriseStore.ASK) return
        // Details are asked only for answered lead calls. An unanswered one is logged by itself and the CRM books the next try.
        val sheet = askRep && EnterpriseRules.needsReview(answered, isLead, upload)
        val label = cached?.name ?: contactName ?: displayPhoneNumber(e164.removePrefix("+91"), phoneRegion(app))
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
        // The reminders for a follow-up that this call was about are no longer needed.
        (dialedLead ?: cached?.leadId)?.let { FollowUpReminders.dropLead(app, it, dueBefore = ended + TimeUnit.HOURS.toMillis(1)) }
        AppLogger.i(TAG, "Call queued for the CRM: decision=$decision, lead=${isLead}, answered=$answered, ${duration}s")
        when (decision) {
            EnterpriseStore.UPLOAD -> requestUpload(app, if (sheet) SHEET_GRACE_MILLIS + 5_000 else 0)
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
            store.forgetDial(current.key) // So the catch-up on app open doesn't queue it again.
        } else {
            store.update(current.rowId, ContentValues().apply {
                put("sheet", 0)
                if (current.crmCallId == null) put("answered", if (answer.answered) 1 else 0)
                put("note", answer.note?.trim()?.takeIf(String::isNotEmpty)?.take(2000))
                put("note_sent", 0)
                put("stage", answer.stage)
                put("lost_reason", answer.lostReason)
                put("stage_sent", 0)
                put("budget", answer.budget)
                put("configuration", answer.configuration)
                put("requirements_sent", 0)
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
        notify(context, item.id.hashCode() and Int.MAX_VALUE, if (item.kind == "lead_assigned") NEW_LEAD_CHANNEL else UPDATES_CHANNEL, item.title.ifBlank {
            context.getString(R.string.enterprise_title)
        }, item.body, open, tag = NOTIFICATION_TAG)
    }

    internal fun postFollowUpReminder(context: Context, reminder: FollowUpReminder) {
        val followUp = reminder.followUp
        val text = context.getString(R.string.enterprise_follow_up_reminder_body,
            followUp.leadName.ifBlank { context.getString(R.string.enterprise_lead_details) },
            followUpDateTime(context, followUp.at))
        notify(context, 0, FOLLOW_UP_CHANNEL, context.getString(R.string.enterprise_follow_up_reminder_title), text,
            openApp(context, ACTION_OPEN_LEAD, followUp.leadId),
            tag = "crm-follow-up-${followUp.leadId}-${followUp.at}-${reminder.minutesBefore}")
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
        val channelName = when (channel) {
            AFTER_CALL_CHANNEL -> R.string.enterprise_after_call_channel
            FOLLOW_UP_CHANNEL -> R.string.enterprise_follow_up_reminders
            NEW_LEAD_CHANNEL -> R.string.enterprise_new_leads_channel
            else -> R.string.enterprise_updates_channel
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(channel, context.getString(channelName),
                if (channel == NEW_LEAD_CHANNEL) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT)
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
