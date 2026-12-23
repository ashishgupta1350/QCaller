package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract.PhoneLookup
import android.provider.Telephony.Sms
import android.telephony.PhoneNumberUtils
import android.util.AtomicFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class StatisticsPeriod(val date: LocalDate, val monthly: Boolean = false) {
    val start get() = if (monthly) YearMonth.from(date).atDay(1) else date
    val end get() = if (monthly) start.plusMonths(1) else start.plusDays(1)
}

internal data class StatisticsAccess(val messages: Boolean, val calls: Boolean) {
    companion object {
        fun read(context: Context, monthly: Boolean = false) = StatisticsAccess(
            context.hasPermission(Manifest.permission.READ_SMS), !monthly && context.hasPermission(Manifest.permission.READ_CALL_LOG)
        )
    }
}

internal data class AnalyzedSms(val id: Long, val date: Long, val bucket: MessageBucket, val paise: Long)
internal data class MoneyTotals(val spent: Long, val received: Long) {
    val netDebit get() = spent - received
    companion object {
        fun from(rows: List<AnalyzedSms>) = MoneyTotals(
            rows.sumOf { if (it.bucket == MessageBucket.Spend) it.paise else 0L },
            rows.sumOf { if (it.bucket == MessageBucket.Received) it.paise else 0L }
        )
    }
}

internal data class FrequentCaller(val identity: String, val count: Int, val seconds: Long)
internal data class DailyCalls(val incoming: Int, val outgoing: Int, val missed: Int, val seconds: Long, val callers: List<FrequentCaller>)
internal data class StatisticsReport(val updatedAt: Long, val messages: List<AnalyzedSms>?, val calls: DailyCalls?)

internal const val LARGE_PAYMENT_PAISE = 5_000_000L

internal class StatisticsRepository(private val context: Context) {
    suspend fun report(period: StatisticsPeriod, access: StatisticsAccess, refresh: Boolean): StatisticsReport = withContext(Dispatchers.IO) {
        lock.withLock {
            val zone = ZoneId.systemDefault()
            val directory = File(context.noBackupFilesDir, "statistics-v1")
            val file = AtomicFile(File(directory, "${period.start}-${period.monthly}-${zone.id.replace('/', '_')}-${access.messages}-${access.calls}.json"))
            val start = period.start.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = period.end.atStartOfDay(zone).toInstant().toEpochMilli()
            // A report made before its period ended is incomplete, so it is only reused for a moment.
            if (!refresh) read(file)?.let {
                if (it.updatedAt >= end || System.currentTimeMillis() - it.updatedAt < TimeUnit.MINUTES.toMillis(2)) return@withLock it
            }
            val messages = if (access.messages) readProvider { messages(start, end, period.monthly) } else null
            val calls = if (access.calls) readProvider { calls(start, end) } else null
            currentCoroutineContext().ensureActive()
            StatisticsReport(System.currentTimeMillis(), messages, calls).also {
                if ((!access.messages || messages != null) && (!access.calls || calls != null)) write(file, it)
            }
        }
    }

    private suspend fun <T> readProvider(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun messages(start: Long, end: Long, monthly: Boolean): List<AnalyzedSms> {
        val coroutine = currentCoroutineContext()
        val refs = mutableMapOf<Triple<MessageBucket, String, Long>, Long>()
        val recent = mutableMapOf<Pair<String, String>, Long>()
        return context.contentResolver.query(Sms.CONTENT_URI, arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE),
            "${Sms.TYPE} = ? AND ${Sms.DATE} >= ? AND ${Sms.DATE} < ?",
            arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), (start - REFERENCE_WINDOW).toString(), end.toString()),
            "${Sms.DATE} ASC, ${Sms._ID} ASC")?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    coroutine.ensureActive()
                    val id = cursor.getLong(0)
                    val sender = cursor.getString(1).orEmpty()
                    val body = cursor.getString(2).orEmpty()
                    val date = cursor.getLong(3)
                    val row = MessageClassifier.classify(sender, body, sent = false)
                    if (row.paise > 0) {
                        val ref = row.reference?.let { Triple(row.bucket, it, row.paise) }
                        val key = MessageClassifier.senderKey(sender) to body.trim().replace(whitespace, " ")
                        val duplicate = ref?.let { refs[it]?.let { last -> date - last <= REFERENCE_WINDOW } } == true ||
                            recent[key]?.let { date - it <= DUPLICATE_WINDOW } == true
                        if (duplicate) continue
                        if (ref != null) refs[ref] = date
                        recent[key] = date
                    }
                    if (date >= start && (!monthly || row.paise > 0 || row.bucket == MessageBucket.Review)) {
                        add(AnalyzedSms(id, date, row.bucket, row.paise))
                    }
                }
            }.asReversed()
        } ?: error("SMS provider unavailable")
    }

    private suspend fun calls(start: Long, end: Long): DailyCalls {
        val coroutine = currentCoroutineContext()
        val calls = CallLog.Calls.CONTENT_URI
        val columns = arrayOf(CallLog.Calls.TYPE, CallLog.Calls.DURATION, CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER)
        var incoming = 0
        var outgoing = 0
        var missed = 0
        var seconds = 0L
        val people = mutableMapOf<String, FrequentCaller>()
        val region = phoneRegion(context)
        context.contentResolver.query(calls, columns, "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} < ?",
            arrayOf(start.toString(), end.toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                coroutine.ensureActive()
                val duration = cursor.getLong(1).coerceAtLeast(0)
                when (cursor.getInt(0)) {
                    CallLog.Calls.INCOMING_TYPE -> incoming++
                    CallLog.Calls.OUTGOING_TYPE -> outgoing++
                    CallLog.Calls.MISSED_TYPE -> { missed++; continue }
                    else -> continue
                }
                seconds += duration
                if (duration == 0L) continue
                val number = cursor.getString(3)?.takeIf { it.count(Char::isDigit) >= 3 } ?: continue
                val key = PhoneNumberUtils.formatNumberToE164(number, region) ?: PhoneNumberUtils.normalizeNumber(number)
                val name = cursor.getString(2)?.takeIf(String::isNotBlank)
                val old = people[key]
                people[key] = FrequentCaller(name ?: old?.identity ?: number, (old?.count ?: 0) + 1,
                    (old?.seconds ?: 0) + duration)
            }
        } ?: error("Call log unavailable")
        val top = people.values.sortedWith(compareByDescending<FrequentCaller> { it.seconds }.thenByDescending { it.count }).take(3)
        val names = if (context.hasPermission(Manifest.permission.READ_CONTACTS)) top.map { person ->
            val number = person.identity
            if (number.any(Char::isLetter)) person else person.copy(identity = contactName(number) ?: number)
        } else top
        return DailyCalls(incoming, outgoing, missed, seconds, names)
    }

    private fun contactName(number: String): String? = runCatching {
        context.contentResolver.query(Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
            arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf(String::isNotBlank) else null
        }
    }.getOrNull()

    private fun read(file: AtomicFile): StatisticsReport? = runCatching {
        val root = JSONArray(file.readFully().toString(Charsets.UTF_8))
        val rows = root.getJSONArray(1)
        val messages = List(rows.length()) { i ->
            val row = rows.getJSONArray(i)
            AnalyzedSms(row.getLong(0), row.getLong(1), MessageBucket.valueOf(row.getString(2)), row.getLong(3))
        }
        val calls = root.optJSONArray(2)?.let { call ->
            val callers = call.getJSONArray(4)
            DailyCalls(call.getInt(0), call.getInt(1), call.getInt(2), call.getLong(3), List(callers.length()) { i ->
                val person = callers.getJSONArray(i)
                FrequentCaller(person.getString(0), person.getInt(1), person.getLong(2))
            })
        }
        StatisticsReport(root.getLong(0), messages, calls)
    }.getOrNull()

    private fun write(file: AtomicFile, report: StatisticsReport) {
        val messages = JSONArray()
        report.messages.orEmpty().forEach { messages.put(JSONArray().put(it.id).put(it.date).put(it.bucket.name).put(it.paise)) }
        val calls = report.calls?.let { call ->
            val callers = JSONArray()
            call.callers.forEach { callers.put(JSONArray().put(it.identity).put(it.count).put(it.seconds)) }
            JSONArray().put(call.incoming).put(call.outgoing).put(call.missed).put(call.seconds).put(callers)
        }
        val output = file.startWrite()
        try {
            output.write(JSONArray().put(report.updatedAt).put(messages).put(calls ?: JSONObject.NULL).toString().toByteArray())
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private companion object {
        val lock = Mutex()
        val whitespace = Regex("\\s+")
        val REFERENCE_WINDOW = TimeUnit.DAYS.toMillis(1)
        val DUPLICATE_WINDOW = TimeUnit.MINUTES.toMillis(10)
    }
}

internal suspend fun loadStatisticsMessages(context: Context, ids: List<Long>): Map<Long, SmsMessage> = withContext(Dispatchers.IO) {
    buildMap {
        ids.chunked(100).forEach { batch ->
            currentCoroutineContext().ensureActive()
            context.contentResolver.query(Sms.CONTENT_URI, arrayOf(Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.THREAD_ID),
                "${Sms._ID} IN (${batch.joinToString(",") { "?" }})", batch.map(Long::toString).toTypedArray(), null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    put(id, SmsMessage(id, cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(), cursor.getLong(3), false, cursor.getLong(4)))
                }
            }
        }
    }
}

class DailyStatisticsWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val access = StatisticsAccess.read(applicationContext)
        if (!access.messages && !access.calls) return Result.success()
        return try {
            val report = StatisticsRepository(applicationContext).report(StatisticsPeriod(LocalDate.now()), access, refresh = false)
            if ((!access.messages || report.messages != null) && (!access.calls || report.calls != null)) Result.success()
            else if (runAttemptCount < 2) Result.retry() else Result.failure()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    companion object {
        internal fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("daily-statistics", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<DailyStatisticsWorker>(1, TimeUnit.DAYS).build())
        }
    }
}
