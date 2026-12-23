package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract.PhoneLookup
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.Connection
import android.telephony.PhoneNumberUtils
import com.kitsumed.shizucallrecorder.enterprise.Enterprise
import java.util.concurrent.Executors

internal class NumberBlocklist(private val context: Context) {
    private val preferences = context.getSharedPreferences("number_blocklist", Context.MODE_PRIVATE)

    fun numbers(): Set<String> = preferences.getStringSet("numbers", emptySet()).orEmpty().toSet()

    fun add(input: String): Boolean {
        val number = canonicalNumber(input) ?: return false
        preferences.edit().putStringSet("numbers", numbers() + number).apply()
        return true
    }

    fun remove(number: String) {
        preferences.edit().putStringSet("numbers", numbers() - number).apply()
    }

    fun contains(number: String): Boolean = canonicalNumber(number)?.let { it in numbers() } ?: false

    private fun canonicalNumber(input: String): String? {
        if (input.any { !it.isDigit() && it !in "+-(). " }) return null
        val normalized = PhoneNumberUtils.normalizeNumber(input)
        if (normalized.count(Char::isDigit) !in 3..15) return null
        return PhoneNumberUtils.formatNumberToE164(normalized, phoneRegion(context)) ?: normalized
    }
}

class NumberScreeningService : CallScreeningService() {
    private val main = Handler(Looper.getMainLooper())

    override fun onScreenCall(callDetails: Call.Details) {
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) return
        val handle = callDetails.handle
        val options = PhoneOptions(this)
        val number = handle?.takeIf { it.scheme == "tel" }?.schemeSpecificPart
        val blocked = number != null && runCatching { NumberBlocklist(this).contains(number) }.getOrDefault(false)
        val failedVerification = callDetails.callerNumberVerificationStatus == Connection.VERIFICATION_STATUS_FAILED
        var responded = false

        fun deliver(contact: ContactResult?, spam: SpamMatch?) {
            if (responded) return
            responded = true
            val risk = when {
                blocked -> CallerRisk.Blocked
                spam?.signal == SpamSignal.Marked -> CallerRisk.Marked
                spam?.signal == SpamSignal.ListMatch -> CallerRisk.Listed
                failedVerification -> CallerRisk.VerificationFailed
                else -> CallerRisk.Normal
            }
            val silence = !blocked && (
                (options.silenceFailedVerification && failedVerification) ||
                    (options.silenceUnknownContacts && contact?.found == false)
                )
            val response = CallResponse.Builder()
                .setDisallowCall(blocked)
                .setRejectCall(blocked)
                .setSilenceCall(silence)
                .setSkipCallLog(false)
                .setSkipNotification(false)
                .build()
            // Answer Android first: nothing below may delay or lose the reply that lets the call ring.
            respondToCall(callDetails, response)
            val lead = Enterprise.identity(this, number)
            val identity = CallerIdentity(lead?.name ?: contact?.name, number, risk, spam?.description, lead?.masked)
            val defaultPhone = isDefaultPhoneApp()
            if (defaultPhone && options.callerIdEnabled && !blocked) CallerIdBanner.rememberCaller(identity)
            val overlayShown = options.callerIdEnabled && !defaultPhone && CallerIdBanner.show(this, identity)
            if (!blocked && !silence && options.edgeLightingEnabled) {
                IncomingEdgeLighting.show(this, options.edgeColor, if (overlayShown) 0.20f else 0.72f)
            }
        }
        if (number == null || (!options.callerIdEnabled && !options.silenceUnknownContacts)) {
            deliver(null, null)
            return
        }
        // Carrier call setup must never wait for a contacts provider or reputation database.
        val fallback = Runnable { deliver(null, null) }
        main.postDelayed(fallback, 1_200)
        lookups.execute {
            val contact = lookupContact(number)
            val spam = if (options.callerIdEnabled) runCatching {
                reputationNumber(number, phoneRegion(this))?.let { SpamReputation.get(this).lookup(it) }
            }.getOrNull() else null
            main.post {
                main.removeCallbacks(fallback)
                deliver(contact, spam)
            }
        }
    }

    private fun lookupContact(number: String): ContactResult? {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            contentResolver.query(
                Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use {
                if (it.moveToFirst()) ContactResult(true, it.getString(0)?.takeIf(String::isNotBlank))
                else ContactResult(false, null)
            }
        }.getOrNull()
    }

    private data class ContactResult(val found: Boolean, val name: String?)

    private companion object {
        val lookups = Executors.newFixedThreadPool(2)
    }
}
