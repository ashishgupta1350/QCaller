package com.kitsumed.shizucallrecorder.phone

import android.content.Context
import android.content.ContentProviderOperation
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.AggregationExceptions
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.RawContacts
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import androidx.core.net.toUri
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

internal data class ContactNumber(
    val id: Long,
    val name: String,
    val number: String,
    val contactId: Long,
    val lookupKey: String,
    val favorite: Boolean,
    val normalizedNumber: String?
)
internal data class PhoneContactGroup(val id: Long, val title: String)
internal data class SmsMessage(val id: Long, val address: String, val body: String, val date: Long, val sent: Boolean, val threadId: Long)

internal fun List<SmsMessage>.conversationPreviews() = distinctBy { it.threadId }
internal data class RecentCall(val id: Long, val name: String?, val number: String, val date: Long, val type: Int, val duration: Long)
internal data class FrequentContact(val contact: ContactNumber, val count: Int)

internal const val FREQUENT_CONTACT_DAYS = 90

private val displayableNumber = Regex("[+0-9() .\\-]+")
private val indianMobile = Regex("(\\+91|0)?([6-9][0-9]{4})([0-9]{5})")

internal fun displayPhoneNumber(number: String, region: String): String {
    if (!displayableNumber.matches(number)) return number
    val digits = PhoneNumberUtils.normalizeNumber(number)
    if (region != "IN" && !digits.startsWith("+91")) return number
    val match = indianMobile.matchEntire(digits) ?: return PhoneNumberUtils.formatNumber(digits, "IN") ?: number
    val (prefix, first, second) = match.destructured
    val leading = if (prefix == "+91") "$prefix " else prefix
    return "$leading$first $second"
}

internal fun loadRecentCalls(context: Context, limit: Int = 100): List<RecentCall> {
    val calls = CallLog.Calls.CONTENT_URI.buildUpon()
        .appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, limit.toString()).build()
    return context.contentResolver.query(
        calls, arrayOf(CallLog.Calls._ID, CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER,
            CallLog.Calls.DATE, CallLog.Calls.TYPE, CallLog.Calls.DURATION), null, null, CallLog.Calls.DEFAULT_SORT_ORDER
    )?.use { cursor ->
        buildList {
            while (size < limit && cursor.moveToNext()) {
                add(RecentCall(cursor.getLong(0), cursor.getString(1), cursor.getString(2).orEmpty(),
                    cursor.getLong(3), cursor.getInt(4), cursor.getLong(5)))
            }
        }
    }.orEmpty()
}

internal fun deleteRecentCalls(context: Context, ids: List<Long>): Int {
    if (ids.isEmpty()) return 0
    return ids.chunked(500).sumOf { batch ->
        val arguments = batch.map(Long::toString).toTypedArray()
        context.contentResolver.delete(
            CallLog.Calls.CONTENT_URI, "${CallLog.Calls._ID} IN (${arguments.joinToString(",") { "?" }})", arguments
        )
    }
}

internal fun loadContacts(context: Context, search: String): List<ContactNumber> {
    val uri = if (search.isBlank()) Phone.CONTENT_URI else
        Phone.CONTENT_FILTER_URI.buildUpon().appendPath(search.trim()).build()
    return context.contentResolver.query(
        uri, arrayOf(Phone._ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER,
            Phone.CONTACT_ID, Phone.LOOKUP_KEY, Phone.STARRED, Phone.NORMALIZED_NUMBER),
        null, null, "${Phone.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED ASC"
    )?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val number = cursor.getString(2)?.takeIf(String::isNotBlank) ?: continue
                add(ContactNumber(cursor.getLong(0), cursor.getString(1).orEmpty().ifBlank { number }, number,
                    cursor.getLong(3), cursor.getString(4).orEmpty(), cursor.getInt(5) != 0, cursor.getString(6)))
            }
        }.distinctBy { it.contactId to it.numberIdentity() } // The same number synced from several accounts.
    }.orEmpty()
}

private fun ContactNumber.numberIdentity(): String = normalizedNumber ?: number.filter(Char::isDigit).ifEmpty { number }

internal fun matchDialedContacts(contacts: List<ContactNumber>, input: String): List<ContactNumber> {
    val digits = input.removePrefix("+")
    if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return emptyList()
    val isInternational = input.startsWith('+')

    return contacts.asSequence().filter { contact ->
        val local = contact.number.filter { it.isDigit() || it == '+' }
        val international = contact.normalizedNumber.orEmpty()
        val candidates = if (isInternational) listOf(international, local)
        else listOf(local.removePrefix("+"), international.removePrefix("+"))
        if (isInternational) candidates.any { it.startsWith(input) }
        else candidates.any { digits in it } || (digits.length >= 2 && matchesT9(contact.name, digits))
    }.distinctBy { it.contactId to it.numberIdentity() }
        .take(20)
        .toList()
}

internal data class CallRanking(val frequent: List<FrequentContact>, val latest: Map<Long, Long>)

internal class FrequentContactIndex(context: Context, contacts: List<ContactNumber>) {
    private val region = phoneRegion(context)
    private val byNumber = buildMap {
        for (contact in contacts) {
            val number = numberKey(contact.normalizedNumber ?: contact.number)
            if (number.isNotEmpty() && number !in this) put(number, contact)
        }
    }

    /** The saved contact's name, which the call log doesn't have for contacts added after the call. */
    fun nameOf(number: String): String? = numberKey(number).takeIf(String::isNotEmpty)?.let(byNumber::get)?.name

    private fun numberKey(number: String): String {
        val network = PhoneNumberUtils.extractNetworkPortion(number).orEmpty()
        return PhoneNumberUtils.formatNumberToE164(network, region) ?: PhoneNumberUtils.normalizeNumber(network)
    }

    fun ranking(context: Context): CallRanking {
        if (byNumber.isEmpty()) return CallRanking(emptyList(), emptyMap())
        val latest = mutableMapOf<Long, Long>()
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(FREQUENT_CONTACT_DAYS.toLong())
        val numberKeys = mutableMapOf<String, String>()
        // Insertion order breaks count ties in favor of the most recently dialed number or contact.
        val callsByContact = linkedMapOf<Long, MutableMap<ContactNumber, Int>>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
            "${CallLog.Calls.TYPE} IN (?, ?, ?)",
            arrayOf(CallLog.Calls.OUTGOING_TYPE, CallLog.Calls.INCOMING_TYPE, CallLog.Calls.MISSED_TYPE)
                .map(Int::toString).toTypedArray(), CallLog.Calls.DEFAULT_SORT_ORDER
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val number = cursor.getString(0).orEmpty()
                val contact = byNumber[numberKeys.getOrPut(number) { numberKey(number) }] ?: continue
                val date = cursor.getLong(1)
                latest.putIfAbsent(contact.contactId, date)
                if (date < cutoff || cursor.getInt(2) != CallLog.Calls.OUTGOING_TYPE) continue
                val counts = callsByContact.getOrPut(contact.contactId) { linkedMapOf() }
                counts[contact] = counts.getOrDefault(contact, 0) + 1
            }
        }
        val frequent = callsByContact.values.map { numbers ->
            FrequentContact(numbers.maxBy { it.value }.key, numbers.values.sum())
        }.sortedByDescending(FrequentContact::count).take(10)
        return CallRanking(frequent, latest)
    }
}

internal fun loadContactGroups(context: Context): List<PhoneContactGroup> {
    val groups = ContactsContract.Groups.CONTENT_URI
    return context.contentResolver.query(
        groups, arrayOf(ContactsContract.Groups._ID, ContactsContract.Groups.TITLE),
        "${ContactsContract.Groups.DELETED} = 0 AND ${ContactsContract.Groups.AUTO_ADD} = 0",
        null, ContactsContract.Groups.TITLE
    )?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val title = cursor.getString(1)?.takeIf(String::isNotBlank) ?: continue
                add(PhoneContactGroup(cursor.getLong(0), title))
            }
        }
    }.orEmpty()
}

internal fun loadGroupContactIds(context: Context, groupId: Long): Set<Long> =
    context.contentResolver.query(
        ContactsContract.Data.CONTENT_URI, arrayOf(ContactsContract.Data.CONTACT_ID),
        "${ContactsContract.Data.MIMETYPE} = ? AND ${GroupMembership.GROUP_ROW_ID} = ?",
        arrayOf(GroupMembership.CONTENT_ITEM_TYPE, groupId.toString()), null
    )?.use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
    }.orEmpty()

internal fun duplicateContacts(contacts: List<ContactNumber>): List<List<ContactNumber>> =
    contacts.groupBy { PhoneNumberUtils.normalizeNumber(it.normalizedNumber ?: it.number) }
        .filterKeys { number -> number.count(Char::isDigit) >= 5 }
        .values.map { it.distinctBy(ContactNumber::contactId) }
        .filter { it.size > 1 }
        .distinctBy { group -> group.map(ContactNumber::contactId).sorted() }

internal fun linkDuplicateContacts(context: Context, contactIds: List<Long>): Boolean {
    val selected = contactIds.distinct()
    if (selected.size < 2) return false
    val rawContacts = context.contentResolver.query(
        RawContacts.CONTENT_URI,
        arrayOf(RawContacts._ID, RawContacts.CONTACT_ID),
        "${RawContacts.DELETED} = 0 AND ${RawContacts.CONTACT_ID} IN (${selected.joinToString(",") { "?" }})",
        selected.map(Long::toString).toTypedArray(),
        null
    )?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getLong(1))
        }
    }.orEmpty()
    if (rawContacts.map { it.second }.toSet() != selected.toSet()) return false
    val firstId = rawContacts.first().first
    val operations = rawContacts.drop(1).mapTo(arrayListOf()) { (rawId, _) ->
        ContentProviderOperation.newUpdate(AggregationExceptions.CONTENT_URI)
            .withValue(AggregationExceptions.TYPE, AggregationExceptions.TYPE_KEEP_TOGETHER)
            .withValue(AggregationExceptions.RAW_CONTACT_ID1, firstId)
            .withValue(AggregationExceptions.RAW_CONTACT_ID2, rawId)
            .build()
    }
    context.contentResolver.applyBatch(ContactsContract.AUTHORITY, operations)
    return true
}

internal fun loadSms(context: Context, limit: Int, before: SmsMessage? = null,
                     thread: Long? = null, search: String = ""): List<SmsMessage> {
    var selection = "${Telephony.Sms.TYPE} IN (?, ?)"
    var args = arrayOf(Telephony.Sms.MESSAGE_TYPE_INBOX.toString(), Telephony.Sms.MESSAGE_TYPE_SENT.toString())
    if (thread != null) {
        selection += " AND ${Telephony.Sms.THREAD_ID} = ?"
        args += thread.toString()
    }
    if (search.isNotBlank()) {
        val pattern = "%" + search.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"
        selection += " AND (${Telephony.Sms.ADDRESS} LIKE ? ESCAPE '!' OR ${Telephony.Sms.BODY} LIKE ? ESCAPE '!')"
        args += arrayOf(pattern, pattern)
    }
    val older = " AND (${Telephony.Sms.DATE} < ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?))"
    return context.contentResolver.query(
        Telephony.Sms.CONTENT_URI,
        arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.THREAD_ID),
        if (before == null) selection else selection + older,
        if (before == null) args else args + arrayOf(before.date.toString(), before.date.toString(), before.id.toString()),
        "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC"
    )?.use { cursor ->
        buildList {
            while (size < limit && cursor.moveToNext()) {
                add(SmsMessage(cursor.getLong(0), cursor.getString(1).orEmpty(),
                    cursor.getString(2).orEmpty(), cursor.getLong(3), cursor.getInt(4) == Telephony.Sms.MESSAGE_TYPE_SENT, cursor.getLong(5)))
            }
        }
    }.orEmpty()
}

internal fun smsChanges(context: Context) = providerChanges(context, "content://sms".toUri())

internal fun callLogChanges(context: Context) = providerChanges(context, CallLog.Calls.CONTENT_URI)

internal fun contactChanges(context: Context) = providerChanges(context, ContactsContract.AUTHORITY_URI)

private fun providerChanges(context: Context, uri: Uri) = callbackFlow {
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { trySend(Unit) }
    }
    val resolver = context.contentResolver
    try {
        resolver.registerContentObserver(uri, true, observer)
    } catch (_: SecurityException) {
        trySend(Unit)
        close()
        return@callbackFlow
    }
    trySend(Unit)
    awaitClose { resolver.unregisterContentObserver(observer) }
}.conflate()
