package com.kitsumed.shizucallrecorder.enterprise

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.services.recording.RecordingForegroundService
import com.kitsumed.shizucallrecorder.services.recording.RecordingServiceState
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Sends finished call metadata, rep-entered lead details, and then the recording when requested. Each successful
 * step is saved so a retry resumes where it stopped. WorkManager keeps the queue across reboots.
 */
class EnterpriseUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private class CallLogEntry(val id: Long, val number: String, val date: Long)
    private class Missing(message: String) : IOException(message)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        lock.withLock {
            val app = applicationContext
            val store = EnterpriseStore.get(app)
            val api = EnterpriseApi.paired(app) ?: return@withLock Result.success()
            if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
                // The call log gives the call id and number; QCaller doesn't keep numbers itself. Resumes on app open.
                store.nextUpload(0)?.let { store.update(it.rowId, errorValues(app.getString(R.string.enterprise_error_call_log))) }
                return@withLock Result.success()
            }
            var after = 0L
            var retry = false
            var waiting: Long? = null
            while (true) {
                ensureActive()
                val call = store.nextUpload(after) ?: break
                after = call.rowId
                if (call.sheet && call.decision == EnterpriseStore.UPLOAD) {
                    val left = call.endedAt + Enterprise.SHEET_GRACE_MILLIS - System.currentTimeMillis()
                    if (left > 0) {
                        waiting = minOf(left, waiting ?: left)
                        continue
                    }
                }
                try {
                    send(app, store, api, call)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: EnterpriseApi.Unpaired) {
                    return@withLock Result.success()
                } catch (failure: Exception) {
                    if (EnterpriseApi.isRetryable(failure)) {
                        retry = true
                        store.update(call.rowId, errorValues(app.getString(R.string.enterprise_error_waiting)))
                    } else {
                        Log.w(ENTERPRISE_LOG, "A call could not be sent to the CRM (${failure.javaClass.simpleName})")
                        store.update(call.rowId, errorValues(failure.message ?: app.getString(R.string.enterprise_error_generic)).apply {
                            put("decision", EnterpriseStore.FAILED)
                        })
                    }
                }
            }
            // This run may have replaced the one planned for a call whose sheet is still open.
            if (!retry) waiting?.let { Enterprise.requestUpload(app, it + 2_000) }
            if (retry) Result.retry() else Result.success()
        }
    }

    private suspend fun send(app: Context, store: EnterpriseStore, api: EnterpriseApi, queued: QueuedCall) {
        val age = System.currentTimeMillis() - queued.endedAt
        val entry = callLogEntry(app, queued)
            ?: if (age < TimeUnit.MINUTES.toMillis(15)) throw Missing("The call log entry isn't written yet")
            else throw EnterpriseApi.Failure(app.getString(R.string.enterprise_error_not_in_call_log))
        val phone = EnterpriseRules.normalizePhone(entry.number)
            ?: throw EnterpriseApi.Failure(app.getString(R.string.enterprise_error_not_in_call_log))
        var call = queued
        if (call.decision == EnterpriseStore.LOOKUP) {
            val result = api.lookup(phone)
            if (!result.known) {
                store.delete(call.rowId) // Policy "leads": not a CRM lead, so it stays on the phone only.
                return
            }
            store.cacheLead(CachedLead(call.key, true, result.leadId, result.name, result.masked))
            store.update(call.rowId, ContentValues().apply {
                put("decision", EnterpriseStore.UPLOAD)
                if (call.leadId == null) put("lead_id", result.leadId)
            })
            call = store.call(call.rowId) ?: return
        }
        if (call.crmCallId == null) {
            val recording = if (call.answered) {
                (call.recordingId?.let { id -> call.recordingUri?.let { id to it } } ?: store.findRecording(call)
                    ?: LinkedRecordings.find(app, call, store.usedRecordings(call.rowId)))
            } else null
            // The phone's recorder can finish its file a while after the call.
            if (call.answered && recording == null && age < TimeUnit.MINUTES.toMillis(4) && LinkedRecordings.isLinked(app)) {
                throw Missing("The phone's recording isn't there yet")
            }
            if (call.answered && recording == null && recorderBusy() && age < TimeUnit.MINUTES.toMillis(10)) {
                throw Missing("The recording is still being saved")
            }
            val audio = recording?.let { describe(app, Uri.parse(it.second)) }
            val body = JSONObject()
                .put("id", EnterpriseRules.callId(entry.id, entry.date))
                .put("phone", phone)
                .put("direction", call.direction)
                .put("started_at", entry.date)
                .put("duration_sec", call.durationSec)
                .put("answered", call.answered)
                .put("has_recording", audio != null)
                .putOpt("lead_id", call.leadId)
                .putOpt("contact_name", call.contactName)
                .putOpt("note", call.note)
            val receipt = api.postCall(body)
            store.update(call.rowId, ContentValues().apply {
                put("crm_call_id", receipt.callId)
                put("crm_lead_id", receipt.leadId ?: call.leadId)
                put("upload", if (receipt.upload) 1 else 0)
                if (audio != null) {
                    put("recording_id", recording.first)
                    put("recording_uri", recording.second)
                }
                put("recording_done", if (receipt.upload && audio != null) 0 else 1)
                put("note_sent", if (call.note != null) 1 else 0)
            })
            // The CRM clears a follow-up this call fulfilled; drop its reminders here too.
            (receipt.leadId ?: call.leadId)?.takeIf(EnterpriseRules::isServerId)?.let { Enterprise.followUpChanged(app, it) }
            call = store.call(call.rowId) ?: return
        }
        val callId = call.crmCallId
        val canSendCallDetails = callId != null && EnterpriseRules.isCrmCallId(callId) && call.targetLead?.let(EnterpriseRules::isServerId) == true
        if (canSendCallDetails && callId != null && call.hasPendingDetails) {
            val details = JSONObject()
            if (!call.stageSent) {
                details.putOpt("stage", call.stage)
                details.putOpt("lost_reason", call.lostReason)
            }
            if (call.followUpSet && !call.followUpSent) {
                details.put("next_call_at", call.followUpAt ?: JSONObject.NULL)
            }
            if (!call.requirementsSent) {
                details.putOpt("budget", call.budget)
                details.putOpt("configuration", call.configuration)
            }
            val lead = api.saveCallDetails(callId, details)
            if (details.has("next_call_at") || lead.stage == "booked" || lead.stage == "lost") {
                Enterprise.followUpChanged(app, lead.id)
            }
            store.update(call.rowId, ContentValues().apply {
                if (call.stage != null) put("stage_sent", 1)
                if (call.followUpSet) put("followup_sent", 1)
                if (call.budget != null || call.configuration != null) put("requirements_sent", 1)
            })
        }
        if (call.upload && !call.recordingDone && callId != null && EnterpriseRules.isCrmCallId(callId)) {
            val audio = call.recordingUri?.let { describe(app, Uri.parse(it)) }
            if (audio != null) {
                try {
                    api.putRecording(callId, audio)
                } catch (_: FileNotFoundException) {
                    // The recording was deleted meanwhile; the CRM keeps the call details.
                }
            }
            store.update(call.rowId, ContentValues().apply { put("recording_done", 1) })
        }
        val done = store.call(call.rowId) ?: return
        val lead = done.targetLead?.takeIf(EnterpriseRules::isServerId)
        if (lead != null) {
            val note = done.note
            if (note != null && !done.noteSent) {
                api.note(lead, note, callId)
                store.update(done.rowId, ContentValues().apply { put("note_sent", 1) })
            }
        }
        // The rep may have saved the sheet while the recording was uploading.
        if (canSendCallDetails && done.hasPendingDetails) return
        store.update(done.rowId, errorValues(null).apply { put("decision", EnterpriseStore.DONE) })
    }

    /** Finds the call in Android's call log by time and number hash: the CRM call id uses its row id and start time. */
    private fun callLogEntry(app: Context, call: QueuedCall): CallLogEntry? {
        val window = TimeUnit.MINUTES.toMillis(2)
        val incoming = call.direction == "in"
        return app.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
            "${CallLog.Calls.DATE} BETWEEN ? AND ?",
            arrayOf((call.startedAt - window).toString(), (call.endedAt + window).toString()),
            null
        )?.use { cursor ->
            val matches = mutableListOf<Pair<CallLogEntry, Boolean>>()
            while (cursor.moveToNext()) {
                val number = cursor.getString(1) ?: continue
                val e164 = EnterpriseRules.normalizePhone(number) ?: continue
                if (EnterpriseRules.numberKey(e164) != call.key) continue
                val type = cursor.getInt(3)
                val sameDirection = (type == CallLog.Calls.OUTGOING_TYPE) != incoming
                matches += CallLogEntry(cursor.getLong(0), number, cursor.getLong(2)) to sameDirection
            }
            matches.sortedWith(compareBy({ !it.second }, { abs(it.first.date - call.startedAt) })).firstOrNull()?.first
        }
    }

    private fun recorderBusy(): Boolean = RecordingForegroundService.serviceState.value !is RecordingServiceState.Standby

    /** Name, CRM content type and exact byte length, counted by streaming the file once. */
    private fun describe(app: Context, uri: Uri): Recording? = try {
        val resolver = app.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        val type = name?.let { EnterpriseRules.audioType(it, resolver.getType(uri)) }
        if (name == null || type == null) null else {
            val length = resolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                }
                total
            } ?: 0L
            if (length in 1..EnterpriseRules.MAX_RECORDING_BYTES) Recording(name, type, length) { resolver.openInputStream(uri) } else null
        }
    } catch (_: FileNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun errorValues(message: String?) = ContentValues().apply { if (message == null) putNull("error") else put("error", message) }

    private companion object {
        val lock = Mutex()
    }
}

/** Second chance for a call that ended while Android was closing QCaller: reads it from the call log. */
class CallEndWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        Enterprise.queueLoggedCalls(applicationContext, inputData.getLong(STARTED, 0), inputData.getLong(ENDED, 0))
        return Result.success()
    }

    companion object {
        const val STARTED = "started"
        const val ENDED = "ended"
    }
}

/** Polls CRM notifications and refreshes settings (upload policy, stage names) about every 15 minutes and on app open. */
class EnterprisePollWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            check(applicationContext)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure !is EnterpriseApi.Unpaired && EnterpriseApi.isRetryable(failure) && runAttemptCount < 3) Result.retry()
            else Result.success()
        }
    }

    companion object {
        private val lock = Mutex()

        /** One check at a time, so a push during the periodic check doesn't show the same notification twice. */
        suspend fun check(app: Context): Unit = withContext(Dispatchers.IO) {
            lock.withLock {
                val session = EnterpriseSession.get(app)
                val token = session.token() ?: return@withLock
                val api = EnterpriseApi.paired(app) ?: return@withLock
                val (items, serverTime) = api.notifications(session.notificationsSince)
                items.forEach { Enterprise.postCrmNotification(app, it) }
                if (session.isPaired) {
                    session.notificationsSince = EnterpriseRules.nextNotificationsSince(serverTime, items.map(CrmNotification::createdAt))
                }
                session.saveMe(api.me())
                // Older CRMs don't have this endpoint; calls then fall back to the lookup and the after-call sheet.
                runCatching { api.leadKeys() }.onSuccess { EnterpriseStore.get(app).syncLeads(it) }
                if (FollowUpReminders.enabled(app)) {
                    val revision = FollowUpReminders.revision()
                    try {
                        val (followUps, snapshotTime) = api.upcomingFollowUps()
                        if (session.token() == token) FollowUpReminders.replace(app, followUps, revision, snapshotTime)
                    } catch (error: EnterpriseApi.HttpError) {
                        if (error.status != 404) throw error
                    }
                }
                try {
                    EnterprisePush.register(app, api)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(ENTERPRISE_LOG, "Instant alerts are not available (${failure.javaClass.simpleName})")
                }
            }
        }
    }
}
