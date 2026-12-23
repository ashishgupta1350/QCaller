package com.kitsumed.shizucallrecorder.phone

import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale

internal enum class MessageBucket { Otp, Spend, Received, Review, Government, Voting, Investing, MissedCall, Balance, Other }

internal data class MessageClassification(
    val bucket: MessageBucket,
    val paise: Long = 0,
    val reference: String? = null
)

internal object MessageClassifier {
    private const val OPTIONS = "otp|one[ -]time (?:password|passcode|pin|code)|verification code|security code|login code"
    private const val CODE = "(?<![\\w.])([0-9]{4,8})(?!\\w|[.,/\\-][0-9])"
    private val codeAfter = Regex("\\b(?:$OPTIONS)\\b(?:\\s+for\\s+[^:.,\\n]{1,36}?(?=\\s+is\\b|:))?(?:\\s+(?:is|value))?\\s*[:=\\-]?\\s*$CODE", RegexOption.IGNORE_CASE)
    private val codeBefore = Regex("$CODE\\s+(?:(?:is|use as)\\s+)?(?:(?:your|the)\\s+)?(?:$OPTIONS)\\b", RegexOption.IGNORE_CASE)
    private val rupees = Regex("(?<![a-z])(?:₹|inr\\b|rs\\.?(?=\\s|[0-9]))\\s*([0-9]+(?:,[0-9]+)*(?:\\.[0-9]{1,2})?)(?![0-9]|[,.][0-9])|(?<![0-9.,])([0-9]+(?:,[0-9]+)*(?:\\.[0-9]{1,2})?)\\s*(?:inr\\b|rupees\\b)|(?<=\\bdebited by |\\bcredited by )([0-9]+(?:,[0-9]+)*\\.[0-9]{1,2})(?![0-9]|[,.][0-9])")
    private val amountFormat = Regex("(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,2}(?:,[0-9]{2})*,[0-9]{3})(?:\\.[0-9]{1,2})?")
    private val debit = Regex("\\b(?:debited|deducted|withdrawn|spent|charged|paid(?:\\s+to)?|sent\\s+(?:to|from)|sent(?=\\s+(?:rs|inr|₹))|transferred\\s+to|cash withdrawal)\\b")
    private val credit = Regex("\\b(?:credited|deposited|(?<!sms )(?<!message )(?<!request )received|transferred\\s+from)\\b")
    private val paymentContext = Regex("\\b(?:upi|imps|neft|rtgs|a/c|acct|account|bank|txn|transaction|withdrawal|wallet|card|payment|funds|atm)\\b")
    private val nonPosted = Regex("\\b(?:failed|declined|unsuccessful|pending|unsuccessfully|rejected|cancelled|canceled|requested|request to pay|collect request|payment due|amount due|due amount|minimum due|will be (?:debited|credited)|will (?:debit|credit)|to be (?:debited|credited)|scheduled|refund initiated|payment request|not (?:been )?(?:debited|credited)|no amount (?:was )?(?:debited|credited))\\b")
    private val balance = Regex("\\b(?:bal(?:ance)?|avl\\.? bal|available limit|margin|ledger|eod|end of day|statement|buying power|credit limit)\\b")
    private val nonCash = Regex("\\b(?:credited|debited)\\s+(?:to|from|in|into)\\s+(?:your\\s+)?demat\\b|\\b(?:shares|units|securities)\\s+(?:have been\\s+)?(?:credited|debited)\\b")
    private val government = Regex("\\b(?:e[ -]?)?chal{1,2}ans?\\b|\\b(?:pocc|parivahan|mparivahan|traffic police|income tax department|uidai|digilocker|seva kendra)\\b")
    private val governmentSenders = setOf("pocc", "echaln", "parivh", "uidai")
    private val postedBankMovement = Regex("\\b(?:debited|credited|withdrawn)\\b")
    private val voting = Regex("\\b(?:e[ -]?vot(?:e|ing)|postal ballot|evsn|agm|egm|voting rights|general meeting)\\b")
    private val investing = Regex("\\b(?:demat|securities|brokerage|depository|mutual fund|dividend|ipo|buyback|stock exchange|shareholder|cdsl|nsdl|nse|bse|contract note|trade confirmation|trade executed)\\b")
    private val missedCall = Regex("\\bmissed calls?\\b|\\btried (?:to call|calling) you\\b")
    private val reference = Regex("\\b(?:utr|rrn|upi (?:ref(?:erence)?|txn id)|(?:transaction|txn) (?:ref(?:erence)?|id))\\b(?:\\s+no\\.?)?[ .:#=-]{0,8}([a-z0-9]{8,32})\\b")
    private val clauseBreak = Regex("[.!?;]\\s+|\\n")
    private val rupeeAbbreviation = Regex("\\brs\\.(?=\\s*[0-9])")
    private val balanceBeforeAmount = Regex("\\b(?:bal(?:ance)?|limit|margin|avl amt|available funds)\\s*(?:is\\s*)?[:=]?\\s*$")
    private val balanceAfterAmount = Regex("^\\s*(?:is\\s+)?(?:available|closing)\\s+bal(?:ance)?\\b")
    private val alertsOnly = Regex("\\b(?:daily|monthly|eod|end of day|ledger|statement|margin|buying power|credit limit)\\b")

    fun otp(body: String): String? {
        val text = Normalizer.normalize(body, Normalizer.Form.NFKC)
        return (codeAfter.find(text) ?: codeBefore.find(text))?.groupValues?.get(1)
    }

    fun classify(address: String, body: String, sent: Boolean): MessageClassification {
        if (sent) return MessageClassification(MessageBucket.Other)
        if (otp(body) != null) return MessageClassification(MessageBucket.Otp)
        val text = Normalizer.normalize(body, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(rupeeAbbreviation, "rs")
        val sender = senderKey(address).lowercase(Locale.ROOT)
        val officialSender = sender in governmentSenders
        val governmentNotice = officialSender || government.containsMatchIn(text)
        if (officialSender) return MessageClassification(MessageBucket.Government)
        if (voting.containsMatchIn(text)) return MessageClassification(MessageBucket.Voting)
        if (missedCall.containsMatchIn(text)) return MessageClassification(MessageBucket.MissedCall)
        val securities = investing.containsMatchIn(text)
        if (nonCash.containsMatchIn(text) || (securities && alertsOnly.containsMatchIn(text))) {
            return MessageClassification(if (balance.containsMatchIn(text)) MessageBucket.Balance else MessageBucket.Investing)
        }

        val amounts = rupees.findAll(text).mapNotNull { match ->
            val value = match.groupValues.drop(1).first(String::isNotEmpty)
            if (!amountFormat.matches(value)) return@mapNotNull null
            val paise = runCatching { BigDecimal(value.replace(",", "")).movePointRight(2).longValueExact() }.getOrNull()
            paise?.takeIf { it in 1..10_000_000_000_000L }?.let { match to it }
        }.toList()
        val directions = (debit.findAll(text).map { it to MessageBucket.Spend } +
            credit.findAll(text).map { it to MessageBucket.Received }).toList()
        if (amounts.isNotEmpty() && directions.isNotEmpty() && paymentContext.containsMatchIn(text) &&
            !nonPosted.containsMatchIn(text) && (!governmentNotice || postedBankMovement.containsMatchIn(text))) {
            val fields = clauseBreak.splitToSequence(text).filter(String::isNotBlank).toList()
            var offset = 0
            val matches = fields.flatMap { field ->
                val start = text.indexOf(field, offset)
                offset = start + field.length
                val end = offset
                val fieldDirections = directions.filter { it.first.range.first in start until end }
                amounts.mapNotNull { (amount, paise) ->
                    if (amount.range.first !in start until end || amount.range.last >= end) return@mapNotNull null
                    val prefix = text.substring(maxOf(start, amount.range.first - 24), amount.range.first)
                    val suffix = text.substring(amount.range.last + 1, minOf(end, amount.range.last + 17))
                    if (balanceBeforeAmount.containsMatchIn(prefix) || balanceAfterAmount.containsMatchIn(suffix)) return@mapNotNull null
                    val direction = fieldDirections.minByOrNull { distance(it.first, amount) } ?: return@mapNotNull null
                    if (distance(direction.first, amount) > 80) null else direction.second to paise
                }
            }.distinct()
            if (matches.size == 1) {
                val (bucket, amount) = matches.single()
                val ref = reference.find(text)?.groupValues?.get(1)?.takeIf { it.any(Char::isDigit) }
                return MessageClassification(bucket, amount, ref)
            }
        }
        if (governmentNotice) return MessageClassification(MessageBucket.Government)
        if (amounts.isNotEmpty() && (directions.isNotEmpty() || nonPosted.containsMatchIn(text)) && paymentContext.containsMatchIn(text)) {
            return MessageClassification(MessageBucket.Review)
        }
        if (balance.containsMatchIn(text) && (securities || amounts.isNotEmpty() || paymentContext.containsMatchIn(text) || alertsOnly.containsMatchIn(text))) {
            return MessageClassification(MessageBucket.Balance)
        }
        if (securities) return MessageClassification(MessageBucket.Investing)
        if (amounts.isNotEmpty() && paymentContext.containsMatchIn(text)) return MessageClassification(MessageBucket.Review)
        return MessageClassification(inferTopic(text))
    }

    fun senderKey(address: String): String = address.trim().uppercase(Locale.ROOT)
        .replace(Regex("^[A-Z]{2}-(?=[A-Z])"), "").replace(Regex("(?<=[A-Z0-9])-[TPSG]$"), "")

    private fun distance(first: MatchResult, second: MatchResult): Int = maxOf(
        first.range.first - second.range.last, second.range.first - first.range.last, 0
    )

    private val terms = Regex("[\\p{L}]{3,}")
    // Topic examples use generic wording. This fallback can suggest a folder but cannot create a payment or an OTP.
    private val topicExamples = mapOf(
        MessageBucket.Government to listOf("municipal corporation property tax assessment notice", "passport appointment regional office verification",
            "district magistrate registration certificate public service", "vehicle registration driving licence penalty transport authority"),
        MessageBucket.Investing to listOf("equity allotment portfolio holding buyback issue registrar", "broker contract exchange executed trade equity position",
            "fund folio redemption scheme allotment investor units"),
        MessageBucket.Voting to listOf("shareholder resolution proxy ballot remote quorum", "equity holders vote corporate meeting resolutions"),
        MessageBucket.Balance to listOf("closing available cash collateral ledger snapshot", "opening funds statement portfolio credit limit utilisation")
    ).mapValues { (_, examples) -> examples.map { it.split(' ').toSet() } }

    private fun inferTopic(text: String): MessageBucket {
        val words = terms.findAll(text).map { it.value }.toSet()
        val scores = topicExamples.map { (bucket, templates) ->
            bucket to templates.maxOf { template -> template.count(words::contains) }
        }.sortedByDescending { it.second }
        val best = scores.first()
        return best.first.takeIf { best.second >= 3 && best.second > scores[1].second } ?: MessageBucket.Other
    }
}
