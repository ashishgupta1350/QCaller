package com.kitsumed.shizucallrecorder.phone

private const val T9_DIGITS = "22233344455566677778889999"

internal fun List<ContactNumber>.byLastCall(latest: Map<Long, Long>): List<ContactNumber> =
    sortedByDescending { latest[it.contactId] ?: Long.MIN_VALUE }

internal fun matchesT9(name: String, digits: String): Boolean {
    if (digits.isEmpty()) return false
    // Start at each word in turn so a partial match on one word can't hide the next.
    for (start in name.indices) {
        if (start > 0 && (name[start - 1].lowercaseChar() - 'a') in T9_DIGITS.indices) continue
        var matched = 0
        for (i in start until name.length) {
            val index = name[i].lowercaseChar() - 'a'
            if (index !in T9_DIGITS.indices) {
                if (matched == 0) break
                continue
            }
            if (T9_DIGITS[index] != digits[matched]) break
            if (++matched == digits.length) return true
        }
    }
    return false
}

internal fun matchesPhoneSearch(name: String?, number: String, query: String): Boolean {
    val text = query.trim()
    if (text.isEmpty() || name?.contains(text, ignoreCase = true) == true) return true
    if (text.any(Char::isLetter)) return false
    val digits = text.filter(Char::isDigit)
    return digits.isNotEmpty() && digits in number.filter(Char::isDigit)
}
