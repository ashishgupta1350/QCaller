package com.kitsumed.shizucallrecorder.enterprise

import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/*
 * Pure rules for QCaller Enterprise (no Android classes, so they run in local unit tests).
 * Contract: QCaller-Enterprise/docs/device-api.md.
 */

internal data class PairLink(val server: String, val code: String)

internal enum class UploadPolicy(val key: String) {
    All("all"), Leads("leads"), Choose("choose");

    companion object {
        /** The server's default is "choose", which is also the safest when the value is missing. */
        fun parse(value: String?): UploadPolicy = entries.firstOrNull { it.key == value } ?: Choose
    }
}

internal enum class UploadDecision { Upload, Ask, Skip }

internal object EnterpriseRules {
    /** The server's limit; a larger file would be refused, so the call is sent without its audio. */
    const val MAX_RECORDING_BYTES = 25L * 1024 * 1024
    private const val PAIR_PREFIX = "qcaller-enterprise://pair"
    private val pairCode = Regex("[0-9]{8}")
    private val serverId = Regex("[A-Za-z0-9_-]{1,80}")
    private val crmCallId = Regex("c-[A-Za-z0-9_-]{3,80}")
    /** Matches res/xml/network_security_config.xml, the only hosts allowed over plain HTTP. */
    private val loopbackHosts = setOf("localhost", "127.0.0.1")

    fun isPairCode(code: String): Boolean = pairCode.matches(code)

    /** Lead, call and notification ids from the server are only used in URL paths after this check. */
    fun isServerId(id: String?): Boolean = id != null && serverId.matches(id)

    fun isCrmCallId(id: String?): Boolean = id != null && crmCallId.matches(id)

    /**
     * Returns the CRM base URL as `scheme://host[:port][/path]` without a trailing slash.
     * HTTPS is required, except plain HTTP to this phone's loopback address for local testing (adb reverse).
     */
    fun normalizeServer(input: String): String? {
        var text = input.trim()
        if (text.isEmpty() || text.any(Char::isWhitespace)) return null
        if (!text.contains("://")) text = "https://$text"
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        if (scheme != "https" && !(scheme == "http" && host in loopbackHosts)) return null
        val port = if (uri.port == -1) "" else ":${uri.port}"
        val path = uri.rawPath.orEmpty().trimEnd('/')
        return "$scheme://$host$port$path"
    }

    /** Reads `qcaller-enterprise://pair?server=<base url>&code=<code>` from a scanned or pasted link. */
    fun parsePairLink(input: String): PairLink? {
        val text = input.trim()
        if (!text.startsWith(PAIR_PREFIX, ignoreCase = true)) return null
        val rest = text.substring(PAIR_PREFIX.length).removePrefix("/")
        if (!rest.startsWith("?")) return null
        val params = rest.substring(1).split('&').mapNotNull { part ->
            val split = part.indexOf('=')
            if (split <= 0) return@mapNotNull null
            val value = runCatching { URLDecoder.decode(part.substring(split + 1), "UTF-8") }.getOrNull()
                ?: return@mapNotNull null
            part.substring(0, split) to value
        }.toMap()
        val server = params["server"]?.let(::normalizeServer) ?: return null
        val code = params["code"]?.trim()?.takeIf(::isPairCode) ?: return null
        return PairLink(server, code)
    }

    /** Same rules as the server's normalizePhone (shared/domain.ts), so the phone and CRM agree on E.164. */
    fun normalizePhone(input: String?): String? {
        if (input.isNullOrBlank()) return null
        var digits = input.trim().filter { it in '0'..'9' || it == '+' }
        if (digits.startsWith("00")) digits = "+" + digits.drop(2)
        if (digits.startsWith("+")) {
            val rest = digits.drop(1).filter { it in '0'..'9' }
            if (rest.startsWith("91")) return if (rest.length == 12 && rest[2] in '6'..'9') "+$rest" else null
            return if (rest.length in 8..15) "+$rest" else null
        }
        digits = digits.filter { it in '0'..'9' }
        if (digits.length == 11 && digits.startsWith("0")) digits = digits.drop(1)
        if (digits.length == 12 && digits.startsWith("91")) digits = digits.drop(2)
        return if (digits.length == 10 && digits[0] in '6'..'9') "+91$digits" else null
    }

    /** Short tag for a Meta lead form, the CRM's formTag: "Invert | App Development" becomes "App Development". */
    fun formTag(formName: String?): String? =
        formName?.split('|')?.map(String::trim)?.lastOrNull(String::isNotEmpty)?.take(40)

    /** First 2 digits, X for the middle, last 3 digits (the server's maskPhone). Indian numbers drop +91. */
    fun maskPhone(e164: String): String {
        val national = if (e164.startsWith("+91")) e164.drop(3) else e164.removePrefix("+")
        if (national.length <= 5) return "X".repeat(national.length)
        return national.take(2) + "X".repeat(national.length - 5) + national.takeLast(3)
    }

    fun initials(name: String): String = name.split(' ').mapNotNull { word -> word.firstOrNull(Char::isLetterOrDigit) }
        .let { if (it.size > 1) "${it.first()}${it.last()}" else it.joinToString("") }.uppercase().ifEmpty { "?" }

    /** Senders of a copied WhatsApp message ("[22/12, 10:05 am] +91 98123 45210: Hi") or an exported chat ("… - +91 98123 45210: Hi"). */
    private val chatSender = Regex("(?m)^.{6,40}?(?:\\]|\\s-)\\s*(\\+[\\d\\s()\u00a0-]{8,24}):")

    /** The one number that wrote in a pasted chat, or null when none or several did. */
    fun phoneInChat(text: String): String? =
        chatSender.findAll(text.take(50_000)).mapNotNull { normalizePhone(it.groupValues[1]) }.distinct().take(2).toList().singleOrNull()

    private val chatLine = Regex("(?m)^\\[?\\d{1,4}[/.-]\\d{1,2}.{0,25}?(?:]|\\s-)\\s*[^:\\n]{1,80}:")

    /** Whether copied text is WhatsApp messages, so nothing else on the clipboard is put into the chat box. */
    fun looksLikeChat(text: String): Boolean = chatLine.containsMatchIn(text.take(5_000))

    /** Key for a number in the local lead cache and upload queue, so QCaller never stores the number itself. */
    fun numberKey(e164: String): String = MessageDigest.getInstance("SHA-256")
        .digest(e164.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * When each logged call (start time and talk seconds) really ended, given that the phone went idle at [idleAt].
     * The log leaves out ringing time, so only the call that ended last is exact.
     */
    fun endTimes(calls: List<Pair<Long, Long>>, idleAt: Long): List<Long> {
        val logged = calls.map { (started, seconds) -> started + seconds * 1000 }
        val last = logged.indexOf(logged.maxOrNull())
        return logged.mapIndexed { index, end -> if (index == last) maxOf(end, idleAt) else end }
    }

    /** Stable per call so retries are idempotent on the server. */
    fun callId(callLogId: Long, startMillis: Long): String = "c-$callLogId-$startMillis"

    fun uploadDecision(policy: UploadPolicy, isCrmLead: Boolean): UploadDecision = when (policy) {
        UploadPolicy.All -> UploadDecision.Upload
        UploadPolicy.Leads -> if (isCrmLead) UploadDecision.Upload else UploadDecision.Skip
        // Calls with CRM leads always go to the CRM; the rep is asked only about other calls.
        UploadPolicy.Choose -> if (isCrmLead) UploadDecision.Upload else UploadDecision.Ask
    }

    /**
     * Whether a finished call goes into the review list for details. Only answered calls with CRM leads do: a missed or
     * unanswered call has nothing to tell, and calls with other people stay off the list (and off the CRM).
     */
    fun needsReview(answered: Boolean, isCrmLead: Boolean, decision: UploadDecision): Boolean =
        answered && isCrmLead && decision == UploadDecision.Upload

    /** The Content-Type the CRM accepts for a recording, or null when the format can't be uploaded. */
    fun audioType(fileName: String, reported: String?): String? {
        val byExtension = when (fileName.substringAfterLast('.', "").lowercase()) {
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "m4a", "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "webm" -> "audio/webm"
            "flac" -> "audio/flac"
            else -> null
        }
        if (byExtension != null) return byExtension
        return when (reported?.substringBefore(';')?.trim()?.lowercase()) {
            "audio/ogg", "application/ogg" -> "audio/ogg"
            "audio/opus" -> "audio/opus"
            "audio/mp4", "audio/m4a", "audio/x-m4a" -> "audio/mp4"
            "audio/aac", "audio/aacp" -> "audio/aac"
            "audio/mpeg", "audio/mp3" -> "audio/mpeg"
            "audio/wav", "audio/x-wav", "audio/wave" -> "audio/wav"
            "audio/webm" -> "audio/webm"
            "audio/flac", "audio/x-flac" -> "audio/flac"
            else -> null
        }
    }

    /**
     * The next `since` for notification polling. The server returns at most [pageSize] items oldest first,
     * so a full page continues from its last item instead of skipping the rest.
     */
    fun nextNotificationsSince(serverTime: Long, createdAt: List<Long>, pageSize: Int = 50): Long =
        if (createdAt.size >= pageSize) createdAt.max() else serverTime
}
