package com.kitsumed.shizucallrecorder.phone

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.OutcomeReceiver
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.data.call.EnrichedCallData
import com.kitsumed.shizucallrecorder.data.call.RawCallData
import com.kitsumed.shizucallrecorder.drive.DriveBackup
import com.kitsumed.shizucallrecorder.enterprise.Enterprise
import com.kitsumed.shizucallrecorder.services.RecordingDecisionEngine
import com.kitsumed.shizucallrecorder.services.recording.RecordingForegroundService
import com.kitsumed.shizucallrecorder.services.recording.RecordingServiceState
import com.kitsumed.shizucallrecorder.utils.AppLogger
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal fun Context.isDefaultPhoneApp(): Boolean =
    getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true

internal val usesOxygenOsCallIcon = Build.VERSION.SDK_INT <= 34 &&
    (Build.MANUFACTURER.equals("oneplus", ignoreCase = true) ||
        Build.MANUFACTURER.equals("oppo", ignoreCase = true))

internal val ongoingCallsChannel = if (usesOxygenOsCallIcon) "ongoing_call_status" else "ongoing_calls"

internal fun Context.createOngoingCallsChannel() {
    getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(ongoingCallsChannel, getString(R.string.call_channel_ongoing),
            NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
    )
}

internal data class PhoneCall(
    val id: String,
    val state: Int,
    val name: String?,
    val number: String?,
    val started: Long,
    val connected: Long,
    val canHold: Boolean,
    val incoming: Boolean,
    val answering: Boolean = false,
    val mergeable: List<String> = emptyList(),
    val canMergeConference: Boolean = false,
    val canSwapConference: Boolean = false,
    val conference: Boolean = false,
    val parent: String? = null,
    val canSeparate: Boolean = false,
    val canDisconnectParticipant: Boolean = false,
    val replies: List<String> = emptyList(),
    /** Set for a CRM lead's number when the rep may only see it masked (QCaller Enterprise). */
    val maskedNumber: String? = null
) {
    val ringing get() = state == Call.STATE_RINGING || state == Call.STATE_SIMULATED_RINGING
    val ongoing get() = state == Call.STATE_ACTIVE || state == Call.STATE_HOLDING
    val settingUp get() = state == Call.STATE_CONNECTING || state == Call.STATE_DIALING || state == Call.STATE_SELECT_PHONE_ACCOUNT
    val direction get() = if (incoming) CallDirection.INCOMING else CallDirection.OUTGOING
}

internal enum class CallAction { Answer, Decline, End, Hold, Resume }
internal enum class InCallRecording { Ready, Starting, Active, Paused, Unavailable }

internal fun recordingControl(context: Context, call: PhoneCall, state: RecordingServiceState, singleCall: Boolean): InCallRecording {
    if (!call.ongoing || call.conference || call.parent != null) return InCallRecording.Unavailable
    if (state is RecordingServiceState.Standby) {
        return if (singleCall && call.state == Call.STATE_ACTIVE) InCallRecording.Ready else InCallRecording.Unavailable
    }
    val metadata = state.metadata ?: return InCallRecording.Unavailable
    val number = PhoneNumberUtils.normalizeNumber(call.number.orEmpty())
    val recorded = metadata.getBestNumber()
    val sameNumber = if (number.isBlank() || recorded.isBlank()) {
        singleCall && number.isBlank() && recorded.isBlank()
    } else {
        number == recorded || number == metadata.normalisedPhoneNumber ||
            (Build.VERSION.SDK_INT >= 31 && PhoneNumberUtils.areSamePhoneNumber(number, recorded, phoneRegion(context)))
    }
    if (!sameNumber || metadata.direction != call.direction) return InCallRecording.Unavailable
    return when {
        state.isStarting -> InCallRecording.Starting
        state.isRecordingPaused -> InCallRecording.Paused
        else -> InCallRecording.Active
    }
}

/** [awayFromEar] is true while the call plays through the speaker or a Bluetooth device. */
internal data class CallAudio(
    val muted: Boolean = false,
    val route: String? = null,
    val routes: List<String> = emptyList(),
    val awayFromEar: Boolean = false
)

internal object PhoneCalls {
    private val active = MutableStateFlow<List<PhoneCall>>(emptyList())
    val calls = active.asStateFlow()
    val audio = MutableStateFlow(CallAudio())
    val canAddCall = MutableStateFlow(false)
    var service: QCallerInCallService? = null

    fun replace(calls: List<PhoneCall>) { active.value = calls }
    fun action(id: String, action: CallAction) { service?.action(id, action) }
    fun open(id: String) { service?.showCall(id) }
}

class CallControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.lastPathSegment ?: return
        if (intent.action == CallEndedNotice.DISMISS) {
            id.toLongOrNull()?.let { CallEndedNotice.dismiss(context, it) }
            return
        }
        val action = CallAction.entries.firstOrNull { it.name == intent.action } ?: return
        PhoneCalls.action(id, action)
    }
}

class QCallerInCallService : InCallService() {
    private val entries = linkedMapOf<String, Call>()
    private data class ConnectedCall(val caller: String, val startElapsed: Long, val hasConnectTime: Boolean) {
        fun ended() = EndedCall(caller, (SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0) / 1_000)
    }

    private val connectedCalls = mutableMapOf<String, ConnectedCall>()
    private val answering = mutableSetOf<String>()
    private val shown = mutableMapOf<String, PhoneCall>()
    private var foregroundCall: PhoneCall? = null
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pendingRecordingId: String? = null
    private var manualRecordingId: String? = null
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var bannerCall: PhoneCall? = null
    private var dismissBanner: (() -> Unit)? = null
    private var earpiece = false
    private var proximityLock: PowerManager.WakeLock? = null

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = publish()
        override fun onDetailsChanged(call: Call, details: Call.Details) = publish()
        override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) = publish()
        override fun onParentChanged(call: Call, parent: Call?) = publish()
        override fun onChildrenChanged(call: Call, children: MutableList<Call>) = publish()
        override fun onCannedTextResponsesLoaded(call: Call, cannedTextResponses: MutableList<String>) = publish()
    }

    override fun onCreate() {
        super.onCreate()
        PhoneCalls.service = this
        notifications.createNotificationChannel(
            NotificationChannel(INCOMING, getString(R.string.call_channel_incoming), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false) // Telecom manages the ringtone and vibration.
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
            }
        )
        createOngoingCallsChannel()
    }

    override fun onCallAdded(call: Call) {
        if (call.details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)) return
        CallEndedNotice.dismiss(this)
        val id = UUID.randomUUID().toString()
        entries[id] = call
        call.registerCallback(callback, main)
        PhoneCalls.canAddCall.value = canAddCall()
        publish()
        if (call.details.callDirection == Call.Details.DIRECTION_OUTGOING) showCall(id)
        else if (Enterprise.isPaired(this)) scope.launch {
            // Shows a CRM lead's name (and masked number) on incoming calls.
            if (Enterprise.lookupCaller(applicationContext, call.details.handle?.schemeSpecificPart) && id in entries) publish()
        }
    }

    override fun onCallRemoved(call: Call) {
        val id = entries.entries.firstOrNull { it.value === call }?.key ?: return
        call.unregisterCallback(callback)
        // Says who ended the call (this phone, the other side, the network), so a dropped call can be explained.
        call.details.disconnectCause?.let {
            AppLogger.i("Call removed: cause=${it.code} reason=${it.reason} connected=${call.details.connectTimeMillis > 0} " +
                "route=${PhoneCalls.audio.value.route} muted=${PhoneCalls.audio.value.muted}")
        }
        Enterprise.callEnded(applicationContext, call.details)
        stopManualRecording(id)
        entries.remove(id)
        answering.remove(id)
        publish(removedConnectedCall = connectedCalls.remove(id)?.ended())
        if (entries.isEmpty()) DriveBackup.scanAfterCall(applicationContext)
    }

    override fun onBringToForeground(showDialpad: Boolean) {
        val lines = PhoneCalls.calls.value.filter { it.parent == null }
        val call = lines.firstOrNull(PhoneCall::ringing) ?: lines.firstOrNull { it.state == Call.STATE_ACTIVE } ?: lines.lastOrNull()
        call?.let { showCall(it.id, showDialpad) }
    }

    override fun onCanAddCallChanged(canAddCall: Boolean) {
        PhoneCalls.canAddCall.value = canAddCall
    }

    override fun onDestroy() {
        manualRecordingId?.let(::stopManualRecording)
        scope.cancel()
        entries.values.forEach { it.unregisterCallback(callback) }
        entries.clear()
        connectedCalls.clear()
        answering.clear()
        publish()
        if (PhoneCalls.service === this) {
            PhoneCalls.service = null
            PhoneCalls.audio.value = CallAudio()
            PhoneCalls.canAddCall.value = false
        }
        super.onDestroy()
    }

    internal fun action(id: String, action: CallAction) {
        val call = entries[id] ?: return
        val state = stateOf(call)
        val ringing = isRinging(state)
        when (action) {
            CallAction.Answer -> if (ringing && answering.add(id)) {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
                publish()
                main.postDelayed({ if (answering.remove(id)) publish() }, 8_000)
            }
            CallAction.Decline -> if (ringing) call.reject(false, null)
            CallAction.End -> if (!ringing && state != Call.STATE_DISCONNECTED) call.disconnect()
            CallAction.Hold -> if (state == Call.STATE_ACTIVE && call.details.can(Call.Details.CAPABILITY_HOLD)) call.hold()
            CallAction.Resume -> if (state == Call.STATE_HOLDING) call.unhold()
        }
    }

    internal fun merge(id: String, otherId: String? = null) {
        val call = entries[id] ?: return
        if (stateOf(call) !in listOf(Call.STATE_ACTIVE, Call.STATE_HOLDING)) return
        if (otherId == null) {
            if (call.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)) call.mergeConference()
            return
        }
        val other = entries[otherId] ?: return
        if (other in call.conferenceableCalls) call.conference(other)
    }

    internal fun swapConference(id: String) {
        val call = entries[id] ?: return
        if (call.details.can(Call.Details.CAPABILITY_SWAP_CONFERENCE)) call.swapConference()
    }

    internal fun declineWithReply(id: String, reply: String) {
        val call = entries[id] ?: return
        if (isRinging(stateOf(call)) && id !in answering &&
            call.details.can(Call.Details.CAPABILITY_RESPOND_VIA_TEXT) && reply in call.cannedTextResponses.orEmpty()) {
            call.reject(true, reply)
        }
    }

    internal fun toggleRecording(id: String) {
        val calls = PhoneCalls.calls.value
        val call = calls.firstOrNull { it.id == id } ?: return
        val recording = RecordingForegroundService.serviceState.value
        when (recordingControl(this, call, recording, calls.count { it.parent == null } == 1)) {
            InCallRecording.Ready -> {
                if (pendingRecordingId != null) return
                pendingRecordingId = id
                scope.launch {
                    try {
                        val raw = RawCallData(call.number.orEmpty(), call.direction, call.name)
                        val started = RecordingDecisionEngine.getInstance(this@QCallerInCallService)
                            .startManualRecording(raw, id) {
                                entries[id]?.let { stateOf(it) == Call.STATE_ACTIVE && it.parent == null } == true &&
                                    PhoneCalls.calls.value.count { it.parent == null } == 1 &&
                                    RecordingForegroundService.serviceState.value is RecordingServiceState.Standby
                            }
                        if (started) manualRecordingId = id
                        else if (id in entries && RecordingForegroundService.serviceState.value is RecordingServiceState.Standby) {
                            Toast.makeText(this@QCallerInCallService, R.string.call_record_unavailable, Toast.LENGTH_LONG).show()
                        }
                    } finally {
                        pendingRecordingId = null
                    }
                }
            }
            InCallRecording.Active -> recordingCommand(RecordingForegroundService.ACTION_PAUSE_RECORDING, recording.metadata)
            InCallRecording.Paused -> recordingCommand(RecordingForegroundService.ACTION_RESUME_RECORDING, recording.metadata)
            InCallRecording.Starting, InCallRecording.Unavailable -> Unit
        }
    }

    private fun recordingCommand(action: String, metadata: EnrichedCallData?) {
        if (metadata == null) return
        try {
            startService(Intent(this, RecordingForegroundService::class.java).setAction(action)
                .putExtra(EnrichedCallData.EXTRA_METADATA, metadata))
        } catch (_: IllegalStateException) {
            // The recorder may have already stopped while the call was disconnecting.
        }
    }

    private fun stopManualRecording(id: String) {
        if (manualRecordingId != id) return
        manualRecordingId = null
        try {
            startService(Intent(this, RecordingForegroundService::class.java)
                .setAction(RecordingForegroundService.ACTION_STOP_RECORDING)
                .putExtra(RecordingForegroundService.EXTRA_PHONE_CALL_ID, id))
        } catch (_: IllegalStateException) {
            // The existing call detector may have already stopped the recorder.
        }
    }

    internal fun manageParticipant(conferenceId: String, participantId: String, separate: Boolean) {
        val conference = entries[conferenceId] ?: return
        val call = entries[participantId]?.takeIf { it.parent === conference } ?: return
        if (separate) {
            if (call.details.can(Call.Details.CAPABILITY_SEPARATE_FROM_CONFERENCE)) call.splitFromConference()
        } else if (call.details.can(Call.Details.CAPABILITY_DISCONNECT_FROM_CONFERENCE)) call.disconnect()
    }

    /** SIMs Telecom attached to a call that is waiting for a choice. */
    @Suppress("DEPRECATION")
    internal fun selectableAccounts(id: String): List<PhoneAccountHandle> {
        val details = entries[id]?.details ?: return emptyList()
        return listOfNotNull(details.intentExtras, details.extras).firstNotNullOfOrNull {
            it.getParcelableArrayList<PhoneAccountHandle>(Call.AVAILABLE_PHONE_ACCOUNTS)
        }.orEmpty()
    }

    internal fun chooseAccount(id: String, account: PhoneAccountHandle) {
        val call = entries[id] ?: return
        if (stateOf(call) == Call.STATE_SELECT_PHONE_ACCOUNT) call.phoneAccountSelected(account, false)
    }

    internal fun digit(id: String, digit: Char) {
        val call = entries[id] ?: return
        if (stateOf(call) != Call.STATE_ACTIVE || digit !in "0123456789*#") return
        // Finish the previous tone first: its delayed stop would otherwise cut this one short.
        stopTone?.let { main.removeCallbacks(it); it.run() }
        call.playDtmfTone(digit)
        stopTone = Runnable { stopTone = null; call.stopDtmfTone() }.also { main.postDelayed(it, 150) }
    }

    private var stopTone: Runnable? = null

    /*
     * Audio route (earpiece / speaker / headset / Bluetooth).
     *
     * Android 14+ reports routes through CallEndpoint callbacks, older versions through CallAudioState.
     * Telecom can report an empty endpoint list for a moment (call setup, Bluetooth or wired headset
     * connecting/disconnecting), and the endpoint callbacks can arrive after the call screen opens.
     * Previously that left `routes` empty and greyed out the Audio button. We now keep the legacy
     * CallAudioState as a fallback on every version, so the route list is filled from whichever source
     * currently has data, and the button stays usable for the whole call.
     */
    @Suppress("DEPRECATION")
    private var legacyAudio: CallAudioState? = null

    /** Last endpoint type reported by Telecom on Android 14+, or -1. Stored as Int so older versions never load CallEndpoint. */
    private var endpointType = -1

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        legacyAudio = audioState
        AppLogger.d("Call audio state: route=${audioState.route} supported=${audioState.supportedRouteMask} muted=${audioState.isMuted}")
        if (Build.VERSION.SDK_INT >= 34 && endpoints.isNotEmpty()) {
            // Endpoints are the primary source; only refresh mute here.
            PhoneCalls.audio.value = PhoneCalls.audio.value.copy(muted = audioState.isMuted)
            return
        }
        publishLegacyAudio(audioState)
        earpiece = audioState.route == CallAudioState.ROUTE_EARPIECE
        updateProximity()
    }

    @Suppress("DEPRECATION")
    private fun publishLegacyAudio(audioState: CallAudioState) {
        val routes = legacyRoutes.filterKeys { it and audioState.supportedRouteMask != 0 }
        PhoneCalls.audio.value = CallAudio(audioState.isMuted, legacyRoutes[audioState.route], routes.values.toList(),
            awayFromEar = audioState.route == CallAudioState.ROUTE_SPEAKER || audioState.route == CallAudioState.ROUTE_BLUETOOTH)
    }

    @RequiresApi(34)
    private var endpoints = emptyList<CallEndpoint>()

    @RequiresApi(34)
    override fun onAvailableCallEndpointsChanged(availableEndpoints: MutableList<CallEndpoint>) {
        endpoints = availableEndpoints.toList()
        AppLogger.d("Available call endpoints: ${endpoints.joinToString { "${it.endpointName}(${it.endpointType})" }}")
        if (endpoints.isEmpty()) {
            // Keep the button usable: fall back to the legacy route list instead of an empty one.
            legacyAudio?.let(::publishLegacyAudio)
            return
        }
        PhoneCalls.audio.value = PhoneCalls.audio.value.copy(
            routes = endpoints.map { it.endpointName.toString() },
            route = endpoints.firstOrNull { it.endpointType == endpointType }?.endpointName?.toString() ?: PhoneCalls.audio.value.route
        )
    }

    @RequiresApi(34)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        endpointType = callEndpoint.endpointType
        AppLogger.d("Call endpoint changed: ${callEndpoint.endpointName}(${callEndpoint.endpointType})")
        PhoneCalls.audio.value = PhoneCalls.audio.value.copy(route = callEndpoint.endpointName.toString(),
            awayFromEar = endpointType == CallEndpoint.TYPE_SPEAKER || endpointType == CallEndpoint.TYPE_BLUETOOTH)
        earpiece = callEndpoint.endpointType == CallEndpoint.TYPE_EARPIECE
        updateProximity()
    }

    @RequiresApi(34)
    override fun onMuteStateChanged(isMuted: Boolean) {
        PhoneCalls.audio.value = PhoneCalls.audio.value.copy(muted = isMuted)
    }

    @Suppress("DEPRECATION")
    internal fun route(name: String) {
        if (Build.VERSION.SDK_INT >= 34) {
            val endpoint = endpoints.firstOrNull { it.endpointName.toString() == name }
            if (endpoint != null) {
                requestEndpoint(endpoint)
                return
            }
        }
        legacyRoutes.entries.firstOrNull { it.value == name }?.let { setAudioRoute(it.key) }
    }

    /**
     * Switches between speaker and the handset (earpiece or wired headset). Used when Android lists fewer
     * than two routes, so the Audio button still does something useful instead of being greyed out.
     */
    @Suppress("DEPRECATION")
    internal fun toggleSpeaker() {
        val onSpeaker = if (Build.VERSION.SDK_INT >= 34 && endpointType != -1) endpointType == CallEndpoint.TYPE_SPEAKER
            else legacyAudio?.route == CallAudioState.ROUTE_SPEAKER
        if (Build.VERSION.SDK_INT >= 34) {
            val target = endpoints.firstOrNull {
                if (onSpeaker) it.endpointType == CallEndpoint.TYPE_WIRED_HEADSET || it.endpointType == CallEndpoint.TYPE_EARPIECE
                else it.endpointType == CallEndpoint.TYPE_SPEAKER
            }
            if (target != null) {
                requestEndpoint(target)
                return
            }
        }
        setAudioRoute(if (onSpeaker) CallAudioState.ROUTE_WIRED_OR_EARPIECE else CallAudioState.ROUTE_SPEAKER)
    }

    @RequiresApi(34)
    @Suppress("DEPRECATION")
    private fun requestEndpoint(endpoint: CallEndpoint) {
        requestCallEndpointChange(endpoint, mainExecutor, object : OutcomeReceiver<Void?, CallEndpointException> {
            override fun onResult(result: Void?) = Unit
            override fun onError(error: CallEndpointException) {
                // Some OEM builds reject endpoint requests; the legacy route API still works there.
                AppLogger.w("Call endpoint change to ${endpoint.endpointName} failed (${error.code}); using legacy route.")
                legacyRouteFor(endpoint.endpointType)?.let(::setAudioRoute)
            }
        })
    }

    @RequiresApi(34)
    private fun legacyRouteFor(endpointType: Int): Int? = when (endpointType) {
        CallEndpoint.TYPE_EARPIECE -> CallAudioState.ROUTE_EARPIECE
        CallEndpoint.TYPE_SPEAKER -> CallAudioState.ROUTE_SPEAKER
        CallEndpoint.TYPE_BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
        CallEndpoint.TYPE_WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
        else -> null
    }

    private val legacyRoutes get() = mapOf(
        CallAudioState.ROUTE_EARPIECE to getString(R.string.call_earpiece),
        CallAudioState.ROUTE_BLUETOOTH to getString(R.string.call_bluetooth),
        CallAudioState.ROUTE_WIRED_HEADSET to getString(R.string.call_headset),
        CallAudioState.ROUTE_SPEAKER to getString(R.string.call_speaker)
    )

    private fun publish(removedConnectedCall: EndedCall? = null) {
        var ended = removedConnectedCall
        val ids = entries.entries.associate { it.value to it.key }
        val current = entries.mapNotNull { (id, call) ->
            val state = stateOf(call)
            val details = call.details
            if (!isRinging(state)) answering.remove(id)
            if (state == Call.STATE_DISCONNECTING || state == Call.STATE_DISCONNECTED) stopManualRecording(id)
            if (state == Call.STATE_DISCONNECTED) {
                connectedCalls.remove(id)?.let { ended = it.ended() }
                return@mapNotNull null
            }
            if (state == Call.STATE_DISCONNECTING) return@mapNotNull null
            val presentationAllowed = details.handlePresentation == android.telecom.TelecomManager.PRESENTATION_ALLOWED
            val number = details.handle?.takeIf { presentationAllowed }?.schemeSpecificPart?.takeIf(String::isNotBlank)
            val lead = Enterprise.identity(this, number)
            val name = lead?.name ?: details.contactDisplayName ?: details.callerDisplayName
            PhoneCall(id, state, name?.takeIf { presentationAllowed && it.isNotBlank() },
                number,
                details.creationTimeMillis, details.connectTimeMillis, details.can(Call.Details.CAPABILITY_HOLD),
                details.callDirection == Call.Details.DIRECTION_INCOMING,
                answering = id in answering,
                mergeable = call.conferenceableCalls.mapNotNull(ids::get),
                canMergeConference = details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE),
                canSwapConference = details.can(Call.Details.CAPABILITY_SWAP_CONFERENCE),
                conference = details.hasProperty(Call.Details.PROPERTY_CONFERENCE),
                parent = call.parent?.let(ids::get),
                canSeparate = details.can(Call.Details.CAPABILITY_SEPARATE_FROM_CONFERENCE),
                canDisconnectParticipant = details.can(Call.Details.CAPABILITY_DISCONNECT_FROM_CONFERENCE),
                replies = if (isRinging(state) && details.can(Call.Details.CAPABILITY_RESPOND_VIA_TEXT))
                    call.cannedTextResponses.orEmpty() else emptyList(),
                maskedNumber = lead?.masked
            ).also(::trackConnectedCall)
        }
        PhoneCalls.replace(current)
        updateProximity()
        updateBanner(current.firstOrNull { it.ringing && !it.answering })
        if (current.isEmpty()) ended?.let { CallEndedNotice.show(this, it) }
        val previousForeground = foregroundCall
        val primary = current.firstOrNull { it.parent == null && it.state == Call.STATE_ACTIVE }
            ?: current.firstOrNull { it.parent == null && it.ongoing }
        foregroundCall = primary?.takeIf { it == previousForeground || post(it, asForeground = true) }
        if (foregroundCall == null && previousForeground != null) stopForeground(STOP_FOREGROUND_REMOVE)

        val removed = shown.keys - current.map(PhoneCall::id).toSet()
        removed.forEach { shown.remove(it); notifications.cancel(it, NOTIFICATION_ID) }
        current.forEach {
            val previous = shown.put(it.id, it)
            if (it.parent != null || it.id == foregroundCall?.id) {
                if (previous != null && previous.parent == null && it.id != previousForeground?.id) {
                    notifications.cancel(it.id, NOTIFICATION_ID)
                }
            } else if (previous != it || it.id == previousForeground?.id) {
                if (previous != null && previous.ringing != it.ringing) notifications.cancel(it.id, NOTIFICATION_ID)
                post(it)
            }
        }
    }

    private fun trackConnectedCall(call: PhoneCall) {
        if (call.parent != null) {
            connectedCalls.remove(call.id)
            return
        }
        if (!call.ongoing && call.connected <= 0) return
        val previous = connectedCalls[call.id]
        if (previous != null && (previous.hasConnectTime || call.connected <= 0)) {
            connectedCalls[call.id] = previous.copy(caller = displayCaller(call))
        } else {
            val elapsed = if (call.connected > 0) (System.currentTimeMillis() - call.connected).coerceAtLeast(0) else 0
            connectedCalls[call.id] = ConnectedCall(displayCaller(call), SystemClock.elapsedRealtime() - elapsed, call.connected > 0)
        }
    }

    private fun displayCaller(call: PhoneCall): String =
        if (call.conference) getString(R.string.call_conference)
        else call.name ?: call.maskedNumber ?: call.number?.let { displayPhoneNumber(it, phoneRegion(this)) } ?: getString(R.string.call_unknown)

    @SuppressLint("WakelockTimeout") // Telecom call/route callbacks release this display-only lock.
    private fun updateProximity() {
        val hasHandsetCall = entries.values.any { call ->
            val state = stateOf(call)
            VideoProfile.isAudioOnly(call.details.videoState) && (state == Call.STATE_ACTIVE ||
                (call.details.callDirection == Call.Details.DIRECTION_OUTGOING &&
                    (state == Call.STATE_DIALING || state == Call.STATE_CONNECTING)))
        }
        if (!earpiece || !hasHandsetCall) {
            proximityLock?.takeIf { it.isHeld }?.release(
                if (earpiece && !hasHandsetCall) PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY else 0
            )
            return
        }
        val lock = proximityLock ?: getSystemService(PowerManager::class.java)?.let { power ->
            if (!power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
            power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "$packageName:call-proximity").apply {
                setReferenceCounted(false)
            }.also { proximityLock = it }
        } ?: return
        if (!lock.isHeld) lock.acquire()
    }

    private fun updateBanner(call: PhoneCall?) {
        if (bannerCall == call) return
        dismissBanner?.invoke()
        dismissBanner = null
        bannerCall = call
        if (call == null || !PhoneOptions(this).callerIdEnabled || !isDefaultPhoneApp()) return
        dismissBanner = CallerIdBanner.showControls(this, call, open = { showCall(call.id) }) { selected ->
            if (selected == CallAction.Answer) {
                // Keep answering from the banner even if Android blocks a background launch.
                runCatching { showCall(call.id) }
            }
            action(call.id, selected)
        }
    }

    @SuppressLint("MissingPermission")
    private fun post(call: PhoneCall, asForeground: Boolean = false): Boolean {
        val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val channel = if (call.ringing) INCOMING else ongoingCallsChannel
        val open = PendingIntent.getActivity(this, 0, callIntent(call.id), flag)
        fun control(action: CallAction): PendingIntent = PendingIntent.getBroadcast(this, 0,
            Intent(this, CallControlReceiver::class.java).setAction(action.name).setData(callUri(call.id)), flag)
        val person = Person.Builder()
            .setName(displayCaller(call))
            .setImportant(true)
            .build()
        val hasBanner = call.ringing && bannerCall?.id == call.id && dismissBanner != null
        val canShowFullScreen = call.ringing && !call.answering && !hasBanner && (Build.VERSION.SDK_INT < 34 || notifications.canUseFullScreenIntent())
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
            .setContentText(getString(when {
                call.answering -> R.string.call_answering
                call.ringing -> R.string.call_incoming
                call.state == Call.STATE_HOLDING -> R.string.call_held
                call.ongoing -> R.string.call_ongoing
                else -> R.string.call_calling
            }))
            .setPublicVersion(public)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(call.connected > 0)
            .setUsesChronometer(call.connected > 0)
            .setWhen(call.connected.takeIf { it > 0 } ?: call.started)
            .setPriority(if (call.ringing) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
        if (hasBanner || call.answering) notification.setSilent(true)
        if (asForeground) {
            notification.setColor(answerCallColor)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            if (usesOxygenOsCallIcon) {
                // OxygenOS 14 can keep the phone app marked visible after Home, which hides its
                // native CallStyle chip. An ordinary ongoing notification supplies a status icon.
                notification.addAction(R.drawable.ic_qcaller_call, getString(R.string.call_end), control(CallAction.End))
            } else {
                notification.setSilent(true)
                    .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, control(CallAction.End)))
                if (Build.VERSION.SDK_INT >= 36) notification.setRequestPromotedOngoing(true)
            }
            // Android requires a foreground service or full-screen intent for CallStyle.
            // Keep the active call in System UI without making an ongoing alert launch the screen.
            return try {
                startForeground(ONGOING_NOTIFICATION_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                true
            } catch (e: RuntimeException) {
                AppLogger.w("Could not post the foreground call notification", e)
                false
            }
        }
        if (call.ringing && !call.answering) {
            if (!hasBanner && (!notifications.areNotificationsEnabled() ||
                    notifications.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE)) {
                showCall(call.id)
            }
            val decline = control(CallAction.Decline)
            val answer = PendingIntent.getActivity(this, 0, callIntent(call.id).setAction(ANSWER_CALL), flag)
            notification.setStyle(NotificationCompat.CallStyle.forIncomingCall(person, decline, answer)
                .setAnswerButtonColorHint(answerCallColor)
                .setDeclineButtonColorHint(declineCallColor))
            if (canShowFullScreen) notification.setFullScreenIntent(open, true)
            try {
                notifications.notify(call.id, NOTIFICATION_ID, notification.build())
                return true
            } catch (_: IllegalArgumentException) {
                // Some Android versions require a full-screen intent for a CallStyle card.
                notification.setStyle(null)
            } catch (_: SecurityException) {
                notification.setStyle(null).setFullScreenIntent(null, false)
            }
            notification.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.call_decline), decline)
                .addAction(R.drawable.ic_qcaller_call, getString(R.string.call_answer), answer)
        } else if (!call.answering) {
            notification.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.call_end), control(CallAction.End))
        }
        return try {
            notifications.notify(call.id, NOTIFICATION_ID, notification.build())
            true
        } catch (_: SecurityException) {
            if (call.ringing && !hasBanner) showCall(call.id)
            false
        }
    }

    internal fun showCall(id: String, showDialpad: Boolean = false) {
        if (id !in entries) return
        val intent = callIntent(id).putExtra(EXTRA_DIALPAD, showDialpad)
        startActivity(intent)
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
        const val ANSWER_CALL = "com.callarchive.phone.ANSWER_CALL"
        private const val INCOMING = "incoming_calls"
        private const val NOTIFICATION_ID = 1
        private const val ONGOING_NOTIFICATION_ID = 4810
    }
}
