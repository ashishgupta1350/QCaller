package com.kitsumed.shizucallrecorder.phone

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.OutcomeReceiver
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.drive.DriveBackup
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun Context.isDefaultPhoneApp(): Boolean =
    getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true

internal data class PhoneCall(
    val id: String,
    val state: Int,
    val name: String?,
    val number: String?,
    val started: Long,
    val connected: Long,
    val canHold: Boolean,
    val incoming: Boolean
) {
    val ringing get() = state == Call.STATE_RINGING || state == Call.STATE_SIMULATED_RINGING
}

internal enum class CallAction { Answer, Decline, End, Hold, Resume }

internal data class CallAudio(val muted: Boolean = false, val route: String? = null, val routes: List<String> = emptyList())

internal object PhoneCalls {
    private val active = MutableStateFlow<List<PhoneCall>>(emptyList())
    val calls = active.asStateFlow()
    val audio = MutableStateFlow(CallAudio())
    var service: QCallerInCallService? = null

    fun replace(calls: List<PhoneCall>) { active.value = calls }
    fun action(id: String, action: CallAction) { service?.action(id, action) }
}

class CallControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.lastPathSegment ?: return
        val action = CallAction.entries.firstOrNull { it.name == intent.action } ?: return
        PhoneCalls.action(id, action)
    }
}

class QCallerInCallService : InCallService() {
    private val entries = linkedMapOf<String, Call>()
    private val shown = mutableMapOf<String, PhoneCall>()
    private val main = Handler(Looper.getMainLooper())
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = publish()
        override fun onDetailsChanged(call: Call, details: Call.Details) = publish()
    }

    override fun onCreate() {
        super.onCreate()
        PhoneCalls.service = this
        notifications.createNotificationChannels(listOf(
            NotificationChannel(INCOMING, getString(R.string.call_channel_incoming), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false) // Telecom manages the ringtone and vibration.
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
            },
            NotificationChannel(ONGOING, getString(R.string.call_channel_ongoing), NotificationManager.IMPORTANCE_LOW)
        ))
    }

    override fun onCallAdded(call: Call) {
        if (call.details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)) return
        val id = UUID.randomUUID().toString()
        entries[id] = call
        call.registerCallback(callback, main)
        publish()
        if (call.details.callDirection == Call.Details.DIRECTION_OUTGOING) showCall(id)
    }

    override fun onCallRemoved(call: Call) {
        val id = entries.entries.firstOrNull { it.value === call }?.key ?: return
        call.unregisterCallback(callback)
        entries.remove(id)
        publish()
        if (entries.isEmpty()) DriveBackup.scanAfterCall(applicationContext)
    }

    override fun onBringToForeground(showDialpad: Boolean) {
        val call = PhoneCalls.calls.value.let { list -> list.firstOrNull(PhoneCall::ringing) ?: list.lastOrNull() }
        call?.let { showCall(it.id, showDialpad) }
    }

    override fun onDestroy() {
        entries.values.forEach { it.unregisterCallback(callback) }
        entries.clear()
        publish()
        if (PhoneCalls.service === this) {
            PhoneCalls.service = null
            PhoneCalls.audio.value = CallAudio()
        }
        super.onDestroy()
    }

    internal fun action(id: String, action: CallAction) {
        val call = entries[id] ?: return
        val state = stateOf(call)
        val ringing = isRinging(state)
        when (action) {
            CallAction.Answer -> if (ringing) call.answer(VideoProfile.STATE_AUDIO_ONLY)
            CallAction.Decline -> if (ringing) call.reject(false, null)
            CallAction.End -> if (!ringing && state != Call.STATE_DISCONNECTED) call.disconnect()
            CallAction.Hold -> if (state == Call.STATE_ACTIVE && call.details.can(Call.Details.CAPABILITY_HOLD)) call.hold()
            CallAction.Resume -> if (state == Call.STATE_HOLDING) call.unhold()
        }
    }

    internal fun chooseAccount(id: String, account: PhoneAccountHandle) {
        val call = entries[id] ?: return
        if (stateOf(call) == Call.STATE_SELECT_PHONE_ACCOUNT) call.phoneAccountSelected(account, false)
    }

    internal fun digit(id: String, digit: Char) {
        val call = entries[id] ?: return
        if (stateOf(call) != Call.STATE_ACTIVE || digit !in "0123456789*#") return
        call.playDtmfTone(digit)
        main.postDelayed({ call.stopDtmfTone() }, 150)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        if (Build.VERSION.SDK_INT >= 34) return
        val routes = legacyRoutes.filterKeys { it and audioState.supportedRouteMask != 0 }
        PhoneCalls.audio.value = CallAudio(audioState.isMuted, legacyRoutes[audioState.route], routes.values.toList())
    }

    @RequiresApi(34)
    private var endpoints = emptyList<CallEndpoint>()

    @RequiresApi(34)
    override fun onAvailableCallEndpointsChanged(availableEndpoints: MutableList<CallEndpoint>) {
        endpoints = availableEndpoints
        PhoneCalls.audio.value = PhoneCalls.audio.value.copy(routes = endpoints.map { it.endpointName.toString() })
    }

    @RequiresApi(34)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        PhoneCalls.audio.value = PhoneCalls.audio.value.copy(route = callEndpoint.endpointName.toString())
    }

    @RequiresApi(34)
    override fun onMuteStateChanged(isMuted: Boolean) {
        PhoneCalls.audio.value = PhoneCalls.audio.value.copy(muted = isMuted)
    }

    @Suppress("DEPRECATION")
    internal fun route(name: String) {
        if (Build.VERSION.SDK_INT >= 34) {
            val endpoint = endpoints.firstOrNull { it.endpointName.toString() == name } ?: return
            requestCallEndpointChange(endpoint, mainExecutor, object : OutcomeReceiver<Void?, CallEndpointException> {
                override fun onResult(result: Void?) = Unit
                override fun onError(error: CallEndpointException) = Unit
            })
        } else legacyRoutes.entries.firstOrNull { it.value == name }?.let { setAudioRoute(it.key) }
    }

    private val legacyRoutes get() = mapOf(
        CallAudioState.ROUTE_EARPIECE to getString(R.string.call_earpiece),
        CallAudioState.ROUTE_BLUETOOTH to getString(R.string.call_bluetooth),
        CallAudioState.ROUTE_WIRED_HEADSET to getString(R.string.call_headset),
        CallAudioState.ROUTE_SPEAKER to getString(R.string.call_speaker)
    )

    private fun publish() {
        val current = entries.mapNotNull { (id, call) ->
            val state = stateOf(call)
            if (state == Call.STATE_DISCONNECTED || state == Call.STATE_DISCONNECTING) return@mapNotNull null
            val details = call.details
            val presentationAllowed = details.handlePresentation == android.telecom.TelecomManager.PRESENTATION_ALLOWED
            val name = details.contactDisplayName ?: details.callerDisplayName
            PhoneCall(id, state, name?.takeIf { presentationAllowed && it.isNotBlank() },
                details.handle?.takeIf { presentationAllowed }?.schemeSpecificPart?.takeIf(String::isNotBlank),
                details.creationTimeMillis, details.connectTimeMillis, details.can(Call.Details.CAPABILITY_HOLD),
                details.callDirection == Call.Details.DIRECTION_INCOMING)
        }
        PhoneCalls.replace(current)
        val removed = shown.keys - current.map(PhoneCall::id).toSet()
        removed.forEach { shown.remove(it); notifications.cancel(it, NOTIFICATION_ID) }
        current.forEach {
            val previous = shown.put(it.id, it)
            if (previous != it) {
                if (previous != null && previous.ringing != it.ringing) notifications.cancel(it.id, NOTIFICATION_ID)
                post(it)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun post(call: PhoneCall) {
        val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val channel = if (call.ringing) INCOMING else ONGOING
        val open = PendingIntent.getActivity(this, 0, callIntent(call.id), flag)
        fun control(action: CallAction): PendingIntent = PendingIntent.getBroadcast(this, 0,
            Intent(this, CallControlReceiver::class.java).setAction(action.name).setData(callUri(call.id)), flag)
        val person = Person.Builder()
            .setName(call.name ?: call.number ?: getString(R.string.call_unknown))
            .setImportant(true)
            .build()
        val canShowFullScreen = call.ringing && (Build.VERSION.SDK_INT < 34 || notifications.canUseFullScreenIntent())
        val public = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_qcaller_call)
            .setContentTitle(getString(if (call.ringing) R.string.call_incoming else R.string.call_ongoing))
            .setContentIntent(open).build()
        val notification = NotificationCompat.Builder(this, channel)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setSmallIcon(R.drawable.ic_qcaller_call)
            .addPerson(person)
            .setContentTitle(person.name)
            .setContentIntent(open)
            .setContentText(if (call.ringing) getString(R.string.call_incoming) else getString(R.string.call_ongoing))
            .setPublicVersion(public)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(call.connected > 0)
            .setUsesChronometer(call.connected > 0)
            .setWhen(call.connected.takeIf { it > 0 } ?: call.started)
            .setPriority(if (call.ringing) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
        if (call.ringing) {
            if (!notifications.areNotificationsEnabled()) showCall(call.id)
            val decline = control(CallAction.Decline)
            val answer = control(CallAction.Answer)
            if (canShowFullScreen) {
                notification.setStyle(NotificationCompat.CallStyle.forIncomingCall(person, decline, answer))
                    .setFullScreenIntent(open, true)
                try {
                    notifications.notify(call.id, NOTIFICATION_ID, notification.build())
                    return
                } catch (_: IllegalArgumentException) {
                    notification.setStyle(null).setFullScreenIntent(null, false)
                } catch (_: SecurityException) {
                    showCall(call.id)
                    return
                }
            }
            notification.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.call_decline), decline)
                .addAction(R.drawable.ic_qcaller_call, getString(R.string.call_answer), answer)
        } else notification.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.call_end),
            control(CallAction.End))
        try {
            notifications.notify(call.id, NOTIFICATION_ID, notification.build())
        } catch (_: SecurityException) {
            if (call.ringing) showCall(call.id)
        }
    }

    private fun showCall(id: String, showDialpad: Boolean = false) {
        startActivity(callIntent(id).putExtra(EXTRA_DIALPAD, showDialpad))
    }

    private fun callIntent(id: String) = Intent(this, LiveCallActivity::class.java)
        .setData(callUri(id))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun callUri(id: String) = Uri.Builder().scheme("qcaller").authority("call").appendPath(id).build()

    @Suppress("DEPRECATION")
    private fun stateOf(call: Call): Int =
        if (Build.VERSION.SDK_INT >= 31) call.details.state else call.state

    private fun isRinging(state: Int) = state == Call.STATE_RINGING || state == Call.STATE_SIMULATED_RINGING

    internal companion object {
        const val EXTRA_DIALPAD = "show_dialpad"
        private const val INCOMING = "incoming_calls"
        private const val ONGOING = "ongoing_calls"
        private const val NOTIFICATION_ID = 1
    }
}
