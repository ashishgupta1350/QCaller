package com.kitsumed.shizucallrecorder.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.annotation.StringRes
import com.kitsumed.shizucallrecorder.R

internal data class SpeedDialEntry(val name: String, val number: String)

internal enum class EdgeColor(@param:StringRes val label: Int, val argb: Int) {
    Mint(R.string.edge_mint, 0xff82e5b4.toInt()),
    Blue(R.string.edge_blue, 0xff7fbfff.toInt()),
    Amber(R.string.edge_amber, 0xffffc66d.toInt()),
    Violet(R.string.edge_violet, 0xffbe9bff.toInt())
}

internal class PhoneOptions(context: Context) {
    private val preferences = context.getSharedPreferences("phone_options", Context.MODE_PRIVATE)

    fun speedDial(digit: Int): SpeedDialEntry? {
        val number = preferences.getString("speed_number_$digit", null) ?: return null
        return SpeedDialEntry(preferences.getString("speed_name_$digit", "").orEmpty(), number)
    }

    fun setSpeedDial(digit: Int, entry: SpeedDialEntry?) {
        require(digit in 2..9)
        preferences.edit().putString("speed_number_$digit", entry?.number)
            .putString("speed_name_$digit", entry?.name).apply()
    }

    var confirmRecentCalls: Boolean
        get() = preferences.getBoolean("confirm_recents", false)
        set(value) { preferences.edit().putBoolean("confirm_recents", value).apply() }
    var showRecentsOnOpen: Boolean
        get() = preferences.getBoolean("open_recents", false)
        set(value) { preferences.edit().putBoolean("open_recents", value).apply() }
    var silenceUnknownContacts: Boolean
        get() = preferences.getBoolean("silence_outside_contacts", false)
        set(value) { preferences.edit().putBoolean("silence_outside_contacts", value).apply() }
    var silenceFailedVerification: Boolean
        get() = preferences.getBoolean("silence_failed_verification", false)
        set(value) { preferences.edit().putBoolean("silence_failed_verification", value).apply() }
    var callerIdEnabled: Boolean
        get() = preferences.getBoolean("caller_id_banner", true)
        set(value) { preferences.edit().putBoolean("caller_id_banner", value).apply() }
    var edgeLightingEnabled: Boolean
        get() = preferences.getBoolean("edge_lighting", false)
        set(value) { preferences.edit().putBoolean("edge_lighting", value).apply() }
    var edgeColor: EdgeColor
        get() = EdgeColor.entries.firstOrNull { it.name == preferences.getString("edge_color", null) } ?: EdgeColor.Mint
        set(value) { preferences.edit().putString("edge_color", value.name).apply() }
}

internal enum class PhoneAction { ReviewRecents, ManageContacts }

internal fun Context.openIntent(intent: Intent): Boolean =
    runCatching { startActivity(intent) }.isSuccess

internal fun Context.openContacts(): Boolean =
    openIntent(Intent(Intent.ACTION_VIEW).setType(ContactsContract.Contacts.CONTENT_TYPE)) ||
        openIntent(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI))

internal fun Context.openContactEditor(name: String = "", number: String = "", email: String = ""): Boolean =
    openIntent(Intent(Intent.ACTION_INSERT).setType(ContactsContract.RawContacts.CONTENT_TYPE).apply {
        if (name.isNotBlank()) putExtra(ContactsContract.Intents.Insert.NAME, name)
        if (number.isNotBlank()) putExtra(ContactsContract.Intents.Insert.PHONE, number)
        if (email.isNotBlank()) putExtra(ContactsContract.Intents.Insert.EMAIL, email)
    })

internal fun Context.openCallIntent(action: String, scheme: String, number: String): Boolean =
    openIntent(Intent(action, Uri.fromParts(scheme, number, null)))

@android.annotation.SuppressLint("MissingPermission")
internal fun Context.placePhoneCall(number: String): Boolean {
    // A second tap while the first call is still being set up would start a competing call.
    val now = android.os.SystemClock.elapsedRealtime()
    if (lastPlacedCall != 0L && now - lastPlacedCall < 2_000) return true
    PhoneCalls.calls.value.firstOrNull(PhoneCall::settingUp)?.let {
        PhoneCalls.open(it.id)
        return true
    }
    val placed = if (!isDefaultPhoneApp()) openCallIntent(Intent.ACTION_CALL, "tel", number) else runCatching {
        getSystemService(android.telecom.TelecomManager::class.java)
            .placeCall(Uri.fromParts("tel", number, null), android.os.Bundle.EMPTY)
    }.isSuccess
    if (placed) lastPlacedCall = now
    return placed
}

private var lastPlacedCall = 0L

internal fun Context.openOtherDialer(number: String): Boolean {
    val intent = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
    val telecom = getSystemService(android.telecom.TelecomManager::class.java)
    val packages = listOf(telecom?.defaultDialerPackage, telecom?.systemDialerPackage)
    return packages.filterNotNull().distinct().any { it != packageName && openIntent(Intent(intent).setPackage(it)) } ||
        packageManager.queryIntentActivities(intent, 0).any { handler ->
            handler.activityInfo.packageName != packageName &&
                openIntent(Intent(intent).setClassName(handler.activityInfo.packageName, handler.activityInfo.name))
        }
}
