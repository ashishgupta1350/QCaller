package com.kitsumed.shizucallrecorder.phone

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal enum class SpamSignal { Marked, ListMatch }
internal data class SpamMatch(val signal: SpamSignal, val description: String? = null)
internal data class SpamListInfo(val count: Int, val updated: Long)
private val internationalNumber = Regex("\\+[1-9][0-9]{6,14}")

internal fun phoneRegion(context: Context): String =
    runCatching { context.getSystemService(TelephonyManager::class.java)?.simCountryIso }.getOrNull()
        .orEmpty().split(',').firstOrNull { it.length == 2 && it.all(Char::isLetter) }
        .orEmpty().ifBlank { Locale.getDefault().country.ifBlank { "IN" } }.uppercase(Locale.ROOT)

internal fun reputationNumber(input: String, region: String): String? {
    val digits = input.trim()
    if (digits.any { !it.isDigit() && it !in "+-(). " }) return null
    val normalized = PhoneNumberUtils.normalizeNumber(digits)
    if (normalized.startsWith("+")) {
        return normalized.takeIf(internationalNumber::matches)
    }
    val indianLocal = if (normalized.length == 11 && normalized.startsWith("0")) normalized.drop(1) else normalized
    if (region == "IN" && indianLocal.length == 10 && indianLocal.first() in '1'..'9') return "+91$indianLocal"
    if (region == "IN" && normalized.length == 12 && normalized.startsWith("91")) return "+$normalized"
    return PhoneNumberUtils.formatNumberToE164(normalized, region)
}

internal class SpamReputation private constructor(context: Context) :
    SQLiteOpenHelper(context, "spam_reputation.db", null, 1) {
    val revisions = MutableStateFlow(0)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE listed (number TEXT PRIMARY KEY, label TEXT)")
        db.execSQL("CREATE TABLE marked (number TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE list_info (id INTEGER PRIMARY KEY, count INTEGER NOT NULL, updated INTEGER NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun lookup(number: String): SpamMatch? {
        val db = readableDatabase
        if (db.rawQuery("SELECT 1 FROM marked WHERE number = ?", arrayOf(number)).use { it.moveToFirst() }) {
            return SpamMatch(SpamSignal.Marked)
        }
        return db.rawQuery("SELECT label FROM listed WHERE number = ?", arrayOf(number)).use {
            if (it.moveToFirst()) SpamMatch(SpamSignal.ListMatch, it.getString(0)) else null
        }
    }

    fun info(): SpamListInfo? = readableDatabase.rawQuery("SELECT count, updated FROM list_info WHERE id = 1", null)
        .use { if (it.moveToFirst()) SpamListInfo(it.getInt(0), it.getLong(1)) else null }

    fun setMarked(number: String, marked: Boolean) {
        if (marked) {
            writableDatabase.insertWithOnConflict("marked", null, ContentValues().apply { put("number", number) },
                SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            writableDatabase.delete("marked", "number = ?", arrayOf(number))
        }
        revisions.update { it + 1 }
    }

    fun replaceList(entries: Map<String, String?>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("listed", null, null)
            db.compileStatement("INSERT INTO listed (number, label) VALUES (?, ?)").use { insert ->
                for ((number, label) in entries) {
                    insert.bindString(1, number)
                    if (label == null) insert.bindNull(2) else insert.bindString(2, label)
                    insert.executeInsert()
                }
            }
            db.replaceOrThrow("list_info", null, ContentValues().apply {
                put("id", 1)
                put("count", entries.size)
                put("updated", System.currentTimeMillis())
            })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        revisions.update { it + 1 }
    }

    companion object {
        private var instance: SpamReputation? = null

        @Synchronized
        fun get(context: Context): SpamReputation =
            instance ?: SpamReputation(context.applicationContext).also { instance = it }
    }
}

internal fun readSpamList(input: InputStream): Map<String, String?> {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= 8 * 1024 * 1024)
        output.write(buffer, 0, count)
    }
    val rows = linkedMapOf<String, String?>()
    output.toString(Charsets.UTF_8.name()).trimStart('\uFEFF').lineSequence().forEach { line ->
        val number = reputationNumber(line.substringBefore(',').trim().removeSurrounding("\""), "IN")
            ?: return@forEach
        val label = line.substringAfter(',', "").trim().removeSurrounding("\"").replace("\"\"", "\"")
            .filterNot(Char::isISOControl).take(80).takeIf(String::isNotBlank)
        rows[number] = label
        require(rows.size <= 100_000)
    }
    require(rows.isNotEmpty())
    return rows
}
