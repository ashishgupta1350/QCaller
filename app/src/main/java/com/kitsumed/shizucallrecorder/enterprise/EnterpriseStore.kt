package com.kitsumed.shizucallrecorder.enterprise

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** A CRM lead as cached on the phone: name and masked number only, keyed by a hash of the number. */
internal data class CachedLead(val key: String, val known: Boolean, val leadId: String?, val name: String?, val masked: String?)

/** A finished call waiting for the rep's after-call answer or for upload. Holds no phone number. */
internal data class QueuedCall(
    val rowId: Long,
    val key: String,
    val direction: String,
    val startedAt: Long,
    val endedAt: Long,
    val durationSec: Long,
    val answered: Boolean,
    val leadId: String?,
    val label: String,
    val contactName: String?,
    val decision: Int,
    val sheet: Boolean,
    val note: String?,
    val stage: String?,
    val lostReason: String?,
    val budget: String?,
    val configuration: String?,
    val followUpAt: Long?,
    val followUpSet: Boolean,
    val crmCallId: String?,
    val crmLeadId: String?,
    val upload: Boolean,
    val recordingId: String?,
    val recordingUri: String?,
    val recordingDone: Boolean,
    val noteSent: Boolean,
    val stageSent: Boolean,
    val followUpSent: Boolean,
    val requirementsSent: Boolean
) {
    val targetLead: String? get() = crmLeadId ?: leadId
    val hasPendingDetails: Boolean
        get() = (stage != null && !stageSent) || (followUpSet && !followUpSent) ||
            ((budget != null || configuration != null) && !requirementsSent)
}

internal class EnterpriseStore private constructor(context: Context) :
    SQLiteOpenHelper(context, "enterprise.db", null, 2) {

    val revisions = MutableStateFlow(0)
    private val leads = ConcurrentHashMap<String, CachedLead>()
    @Volatile private var leadsLoaded = false

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE leads (key TEXT PRIMARY KEY, known INTEGER NOT NULL, lead_id TEXT, name TEXT, masked TEXT, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE dials (key TEXT PRIMARY KEY, lead_id TEXT NOT NULL, at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE recordings (identity TEXT PRIMARY KEY, uri TEXT NOT NULL, key TEXT NOT NULL, direction TEXT NOT NULL, finished_at INTEGER NOT NULL)")
        db.execSQL("""
            CREATE TABLE calls (
                id INTEGER PRIMARY KEY, key TEXT NOT NULL, direction TEXT NOT NULL, started_at INTEGER NOT NULL,
                ended_at INTEGER NOT NULL, duration_sec INTEGER NOT NULL, answered INTEGER NOT NULL, lead_id TEXT,
                label TEXT NOT NULL, contact_name TEXT, decision INTEGER NOT NULL, sheet INTEGER NOT NULL,
                note TEXT, stage TEXT, lost_reason TEXT, followup_at INTEGER, followup_set INTEGER NOT NULL DEFAULT 0,
                budget TEXT, configuration TEXT, requirements_sent INTEGER NOT NULL DEFAULT 0,
                crm_call_id TEXT, crm_lead_id TEXT, upload INTEGER NOT NULL DEFAULT 0, recording_id TEXT, recording_uri TEXT,
                recording_done INTEGER NOT NULL DEFAULT 0, note_sent INTEGER NOT NULL DEFAULT 0,
                stage_sent INTEGER NOT NULL DEFAULT 0, followup_sent INTEGER NOT NULL DEFAULT 0, error TEXT,
                UNIQUE (key, started_at)
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        if (from < 2) {
            db.execSQL("ALTER TABLE calls ADD COLUMN budget TEXT")
            db.execSQL("ALTER TABLE calls ADD COLUMN configuration TEXT")
            db.execSQL("ALTER TABLE calls ADD COLUMN requirements_sent INTEGER NOT NULL DEFAULT 0")
        }
    }

    // ---- Lead cache (masking and upload policy) ----

    fun lead(key: String): CachedLead? {
        if (!leadsLoaded) loadLeads()
        return leads[key]
    }

    fun cacheLead(lead: CachedLead) {
        writableDatabase.replaceOrThrow("leads", null, ContentValues().apply {
            put("key", lead.key)
            put("known", if (lead.known) 1 else 0)
            put("lead_id", lead.leadId)
            put("name", lead.name)
            put("masked", lead.masked)
            put("updated_at", System.currentTimeMillis())
        })
        leads[lead.key] = lead
        changed()
    }

    /**
     * Replaces the known leads with the CRM's current list (new and reassigned leads in, removed ones out).
     * Remembered "not a lead" answers stay unless the number is now a lead.
     */
    @Synchronized
    fun syncLeads(current: List<CachedLead>) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            db.delete("leads", "known = 1", null)
            current.forEach { lead ->
                db.replaceOrThrow("leads", null, ContentValues().apply {
                    put("key", lead.key)
                    put("known", 1)
                    put("lead_id", lead.leadId)
                    put("name", lead.name)
                    put("masked", lead.masked)
                    put("updated_at", now)
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        // Update the in-memory cache in place, so lookups during the sync never see an empty list.
        if (leadsLoaded) {
            val keep = current.associateBy(CachedLead::key)
            leads.entries.removeIf { it.value.known && it.key !in keep }
            leads.putAll(keep)
        }
        changed()
    }

    @Synchronized
    private fun loadLeads() {
        if (leadsLoaded) return
        readableDatabase.rawQuery("SELECT key, known, lead_id, name, masked FROM leads", null).use {
            while (it.moveToNext()) {
                val key = it.getString(0)
                leads[key] = CachedLead(key, it.getInt(1) != 0, it.getString(2), it.getString(3), it.getString(4))
            }
        }
        leadsLoaded = true
    }

    // ---- Calls started from Today / a lead ----

    fun rememberDial(key: String, leadId: String) {
        writableDatabase.replaceOrThrow("dials", null, ContentValues().apply {
            put("key", key)
            put("lead_id", leadId)
            put("at", System.currentTimeMillis())
        })
    }

    fun dialedLead(key: String, startedAt: Long): String? = readableDatabase.rawQuery(
        "SELECT lead_id FROM dials WHERE key = ? AND at BETWEEN ? AND ?",
        arrayOf(key, (startedAt - TimeUnit.MINUTES.toMillis(10)).toString(), (startedAt + TimeUnit.MINUTES.toMillis(1)).toString())
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    /** Number key and time of each lead dialled since [since] (one per number: the latest). */
    fun recentDials(since: Long): List<Pair<String, Long>> = readableDatabase.rawQuery(
        "SELECT key, at FROM dials WHERE at >= ?", arrayOf(since.toString())
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getLong(1)) } }

    fun forgetDial(key: String) {
        writableDatabase.delete("dials", "key = ?", arrayOf(key))
    }

    /** True when a call with this number that started within 2 minutes of [startedAt] is already queued or sent. */
    fun hasCallNear(key: String, startedAt: Long): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM calls WHERE key = ? AND started_at BETWEEN ? AND ? LIMIT 1",
        arrayOf(key, (startedAt - TimeUnit.MINUTES.toMillis(2)).toString(), (startedAt + TimeUnit.MINUTES.toMillis(2)).toString())
    ).use { it.moveToFirst() }

    // ---- QCaller recordings, matched to calls by number hash, direction and time ----

    fun recordingFinished(identity: String, uri: String, key: String, direction: String, finishedAt: Long) {
        writableDatabase.replaceOrThrow("recordings", null, ContentValues().apply {
            put("identity", identity)
            put("uri", uri)
            put("key", key)
            put("direction", direction)
            put("finished_at", finishedAt)
        })
    }

    fun findRecording(call: QueuedCall): Pair<String, String>? = readableDatabase.rawQuery(
        "SELECT identity, uri FROM recordings WHERE key = ? AND direction = ? AND finished_at BETWEEN ? AND ? ORDER BY finished_at DESC LIMIT 1",
        arrayOf(call.key, call.direction, call.startedAt.toString(), (call.endedAt + TimeUnit.MINUTES.toMillis(5)).toString())
    ).use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null }

    /** Recordings already attached to a call other than [rowId]. */
    fun usedRecordings(rowId: Long): Set<String> = readableDatabase.rawQuery(
        "SELECT recording_id FROM calls WHERE recording_id IS NOT NULL AND id != ?", arrayOf(rowId.toString())
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    /** True when this recording went (or is going) to the CRM, so QCaller must not transcribe it on the phone. */
    fun isSentToCrm(identity: String): Boolean {
        val decisions = "($UPLOAD, $DONE)"
        val direct = readableDatabase.rawQuery(
            "SELECT 1 FROM calls WHERE recording_id = ? AND decision IN $decisions LIMIT 1", arrayOf(identity)
        ).use { it.moveToFirst() }
        if (direct) return true
        return readableDatabase.rawQuery("""
            SELECT 1 FROM recordings r JOIN calls c ON c.key = r.key AND c.direction = r.direction
            WHERE r.identity = ? AND c.decision IN $decisions AND c.recording_id IS NULL
              AND r.finished_at BETWEEN c.started_at AND c.ended_at + ${TimeUnit.MINUTES.toMillis(5)} LIMIT 1
        """.trimIndent(), arrayOf(identity)).use { it.moveToFirst() }
    }

    // ---- After-call queue ----

    fun insertCall(values: ContentValues): Long {
        val id = writableDatabase.insertWithOnConflict("calls", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (id > 0) changed()
        return id
    }

    fun call(rowId: Long): QueuedCall? = query("id = ?", arrayOf(rowId.toString()))

    /** The oldest call whose after-call sheet the rep hasn't answered yet, leaving out the [hidden] ones. */
    fun pendingSheet(hidden: Set<Long> = emptySet()): QueuedCall? =
        query("sheet = 1 AND decision IN ($ASK, $UPLOAD, $DONE) AND id NOT IN (${hidden.joinToString(",")})", null)

    /** Answered lead calls still waiting for their details, newest first: the top of the review list. */
    fun pendingSheets(): List<QueuedCall> = queryAll("sheet = 1 AND decision IN ($UPLOAD, $DONE)", null)

    /** Lead calls that ended since [since], newest first, for the review list. */
    fun recentLeadCalls(since: Long): List<QueuedCall> = queryAll(
        "(lead_id IS NOT NULL OR crm_lead_id IS NOT NULL) AND decision IN ($UPLOAD, $DONE) AND ended_at >= ?", arrayOf(since.toString())
    )

    fun nextUpload(after: Long): QueuedCall? = query("decision IN ($UPLOAD, $LOOKUP) AND id > ?", arrayOf(after.toString()))

    fun hasUploads(): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM calls WHERE decision IN ($UPLOAD, $LOOKUP) LIMIT 1", null
    ).use { it.moveToFirst() }

    fun update(rowId: Long, values: ContentValues) {
        writableDatabase.update("calls", values, "id = ?", arrayOf(rowId.toString()))
        changed()
    }

    fun delete(rowId: Long) {
        writableDatabase.delete("calls", "id = ?", arrayOf(rowId.toString()))
        changed()
    }

    fun lastError(): String? = readableDatabase.rawQuery(
        "SELECT error FROM calls WHERE error IS NOT NULL AND decision IN ($UPLOAD, $LOOKUP, $FAILED) ORDER BY id DESC LIMIT 1", null
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    fun pendingUploads(): Int = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM calls WHERE decision IN ($UPLOAD, $LOOKUP)", null
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** Drops unanswered "choose" calls after a week (nothing was sent) and old bookkeeping. */
    fun prune(now: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        val day = TimeUnit.DAYS.toMillis(1)
        // Calls with people who aren't leads are no longer asked about; ones waiting from older versions stay private.
        db.delete("calls", "decision = $ASK", null)
        db.execSQL("UPDATE calls SET sheet = 0 WHERE sheet = 1 AND decision IN ($UPLOAD, $DONE) AND ended_at < ?", arrayOf<Any>(now - day))
        db.delete("calls", "decision IN ($DONE, $FAILED) AND ended_at < ?", arrayOf((now - 30 * day).toString()))
        db.delete("recordings", "finished_at < ?", arrayOf((now - 30 * day).toString()))
        db.delete("dials", "at < ?", arrayOf((now - day).toString()))
        changed()
    }

    /** Called when the phone is unpaired: queued calls can no longer be sent and lead data belongs to the company. */
    fun clear() {
        val db = writableDatabase
        listOf("leads", "dials", "recordings", "calls").forEach { db.delete(it, null, null) }
        leads.clear()
        leadsLoaded = true
        changed()
    }

    private fun queryAll(selection: String, args: Array<String>?): List<QueuedCall> =
        readableDatabase.query("calls", null, selection, args, null, null, "ended_at DESC", "200").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toCall()) }
        }

    private fun query(selection: String, args: Array<String>?): QueuedCall? =
        readableDatabase.query("calls", null, selection, args, null, null, "id", "1").use { if (it.moveToFirst()) it.toCall() else null }

    private fun Cursor.toCall(): QueuedCall {
        fun text(name: String) = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getString(it) }
        fun long(name: String) = getLong(getColumnIndexOrThrow(name))
        fun flag(name: String) = long(name) != 0L
        return QueuedCall(
            rowId = long("id"), key = text("key").orEmpty(), direction = text("direction").orEmpty(),
            startedAt = long("started_at"), endedAt = long("ended_at"), durationSec = long("duration_sec"),
            answered = flag("answered"), leadId = text("lead_id"), label = text("label").orEmpty(),
            contactName = text("contact_name"), decision = long("decision").toInt(), sheet = flag("sheet"),
            note = text("note"), stage = text("stage"), lostReason = text("lost_reason"),
            budget = text("budget"), configuration = text("configuration"),
            followUpAt = getColumnIndexOrThrow("followup_at").let { if (isNull(it)) null else getLong(it) },
            followUpSet = flag("followup_set"), crmCallId = text("crm_call_id"), crmLeadId = text("crm_lead_id"),
            upload = flag("upload"), recordingId = text("recording_id"), recordingUri = text("recording_uri"),
            recordingDone = flag("recording_done"), noteSent = flag("note_sent"), stageSent = flag("stage_sent"),
            followUpSent = flag("followup_sent"), requirementsSent = flag("requirements_sent")
        )
    }

    private fun changed() = revisions.update { it + 1 }

    companion object {
        const val ASK = 0
        const val UPLOAD = 1
        const val LOOKUP = 2
        const val DONE = 3
        const val FAILED = 4

        @Volatile
        private var instance: EnterpriseStore? = null

        fun get(context: Context): EnterpriseStore = instance ?: synchronized(this) {
            instance ?: EnterpriseStore(context.applicationContext).also { instance = it }
        }
    }
}
