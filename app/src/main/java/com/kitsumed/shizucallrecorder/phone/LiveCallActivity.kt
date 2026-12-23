package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.CallLog
import android.telecom.Call
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.text.format.DateUtils
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MergeType
import androidx.compose.material.icons.automirrored.outlined.Message
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Dialpad
import androidx.compose.material.icons.outlined.FiberManualRecord
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SwapCalls
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsumed.shizucallrecorder.MainActivity
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.services.RecordingDecisionEngine
import com.kitsumed.shizucallrecorder.services.recording.RecordingForegroundService
import com.kitsumed.shizucallrecorder.ui.theme.ShizuCallRecorderTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class LiveCallActivity : AppCompatActivity() {
    private var selectedId by mutableStateOf<String?>(null)
    private var showDialpad by mutableStateOf(false)
    private val locked get() = getSystemService(KeyguardManager::class.java).isDeviceLocked

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        val bar = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bar, navigationBarStyle = bar)
        readIntent(intent)
        setContent {
            val calls by PhoneCalls.calls.collectAsStateWithLifecycle()
            val audio by PhoneCalls.audio.collectAsStateWithLifecycle()
            val lines = calls.filter { it.parent == null }
            val selected = calls.firstOrNull { it.id == selectedId }
            val call = lines.firstOrNull { it.id == (selected?.parent ?: selected?.id) }
                ?: lines.firstOrNull(PhoneCall::ringing)
                ?: lines.firstOrNull { it.state == Call.STATE_ACTIVE }
                ?: lines.lastOrNull()
            LaunchedEffect(calls.isEmpty()) { if (calls.isEmpty()) finish() }
            ShizuCallRecorderTheme(darkTheme = true, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF0D1320), contentColor = Color(0xFFF3F6FC)) {
                    if (call != null) key(call.id) { CallContent(call, calls, audio) }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        RecordingForegroundService.inCallControlsVisible.value = true
    }

    override fun onStop() {
        RecordingForegroundService.inCallControlsVisible.value = false
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readIntent(intent)
    }

    private fun readIntent(intent: Intent) {
        selectedId = intent.data?.lastPathSegment
        showDialpad = intent.getBooleanExtra(QCallerInCallService.EXTRA_DIALPAD, false)
        if (intent.action == QCallerInCallService.ANSWER_CALL) {
            intent.action = null
            selectedId?.let { PhoneCalls.action(it, CallAction.Answer) }
        }
    }

    @Composable
    private fun CallContent(call: PhoneCall, calls: List<PhoneCall>, audio: CallAudio) {
        var deviceLocked by remember { mutableStateOf(locked) }
        val recorder = remember { RecordingDecisionEngine.getInstance(this) }
        var canRecord by remember { mutableStateOf(recorder.canRecord()) }
        var sheet by remember { mutableStateOf<CallSheet?>(null) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            deviceLocked = locked
            canRecord = recorder.canRecord()
        }
        LaunchedEffect(deviceLocked) {
            while (deviceLocked) {
                delay(750)
                deviceLocked = locked
            }
        }
        val caller by produceState<CallerLookup?>(null, call.number, call.started, call.incoming, deviceLocked) {
            value = null
            if (!deviceLocked) call.number?.let { value = withContext(Dispatchers.IO) { lookup(it, call) } }
        }
        val title = callTitle(call)
        val spam = caller?.spam == true
        val lines = calls.filter { it.parent == null }
        val alternatives = lines.filter { it.id != call.id }
        val mergeTargets = alternatives.filter { it.id in call.mergeable }
        val participants = calls.filter { it.parent == call.id }
        val recording by RecordingForegroundService.serviceState.collectAsStateWithLifecycle()
        val capture = recordingControl(this, call, recording, lines.size == 1)
        val showRecording = canRecord || capture == InCallRecording.Starting ||
            capture == InCallRecording.Active || capture == InCallRecording.Paused
        val top = if (spam) Color(0xFF472328) else Color(0xFF20364F)
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(top, Color(0xFF0D1320))))
                .systemBarsPadding()
        ) {
            val availableHeight = maxHeight
            val compact = availableHeight < 640.dp || showDialpad
            Column(
                Modifier.align(Alignment.TopCenter).widthIn(max = 520.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).heightIn(min = availableHeight)
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        IconButton(onClick = { finish() }) {
                            Icon(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.call_minimize))
                        }
                        if (!deviceLocked && caller != null) {
                            IconButton(onClick = { sheet = CallSheet.Details }) {
                                Icon(Icons.Outlined.Info, stringResource(R.string.call_details))
                            }
                        }
                    }
                    CallerIdentity(call, title, spam, capture, compact)
                }
                Spacer(Modifier.height(16.dp))
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (alternatives.isNotEmpty()) TextButton(onClick = { sheet = CallSheet.Lines }) {
                        Icon(Icons.Outlined.SwapCalls, null)
                        Text(stringResource(R.string.call_other_lines), Modifier.padding(start = 8.dp))
                    }
                    if (call.ringing) {
                        if (!deviceLocked && !call.answering && call.replies.isNotEmpty()) {
                            TextButton(onClick = { sheet = CallSheet.Reply }) {
                                Icon(Icons.AutoMirrored.Outlined.Message, null)
                                Text(stringResource(R.string.call_reply), Modifier.padding(start = 8.dp))
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            CallButton(R.string.call_decline, Icons.Filled.CallEnd, Color(declineCallColor), Modifier.weight(1f)) {
                                PhoneCalls.action(call.id, CallAction.Decline)
                            }
                            CallButton(R.string.call_answer, Icons.Filled.Call, Color(answerCallColor), Modifier.weight(1f),
                                enabled = !call.answering) { PhoneCalls.action(call.id, CallAction.Answer) }
                        }
                    } else {
                        if (call.state == Call.STATE_SELECT_PHONE_ACCOUNT) Accounts(call)
                        if (call.ongoing) {
                            if (showDialpad && call.state == Call.STATE_ACTIVE) Dialpad(call)
                            OngoingControls(call, audio, capture, showRecording, deviceLocked,
                                showDialpad && call.state == Call.STATE_ACTIVE)
                            val canSwitch = call.canSwapConference || alternatives.any { it.state == Call.STATE_HOLDING }
                            if (mergeTargets.isNotEmpty() || call.canMergeConference || canSwitch || participants.isNotEmpty()) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (mergeTargets.isNotEmpty() || call.canMergeConference) {
                                        CallTool(R.string.call_merge, Icons.AutoMirrored.Outlined.MergeType, Modifier.weight(1f)) {
                                            when (mergeTargets.size) {
                                                0 -> PhoneCalls.service?.merge(call.id)
                                                1 -> PhoneCalls.service?.merge(call.id, mergeTargets.first().id)
                                                else -> sheet = CallSheet.Merge
                                            }
                                        }
                                    }
                                    if (canSwitch) {
                                        CallTool(R.string.call_switch, Icons.Outlined.SwapCalls, Modifier.weight(1f)) {
                                            if (call.canSwapConference) PhoneCalls.service?.swapConference(call.id)
                                            else alternatives.firstOrNull { it.state == Call.STATE_HOLDING }?.let { held ->
                                                PhoneCalls.action(held.id, CallAction.Resume)
                                                focusCall(held)
                                            }
                                        }
                                    }
                                    if (participants.isNotEmpty()) {
                                        CallTool(R.string.call_participants, Icons.Outlined.Groups, Modifier.weight(1f)) {
                                            sheet = CallSheet.Participants
                                        }
                                    }
                                }
                            }
                        }
                        CallButton(R.string.call_end, Icons.Filled.CallEnd, Color(declineCallColor), Modifier.fillMaxWidth()) {
                            PhoneCalls.action(call.id, CallAction.End)
                        }
                    }
                }
            }
        }

        val visibleSheet = sheet ?: return
        if (deviceLocked && visibleSheet in listOf(CallSheet.Details, CallSheet.Reply)) return
        if (visibleSheet == CallSheet.Reply && (!call.ringing || call.answering)) return
        AlertDialog(onDismissRequest = { sheet = null },
            title = { Text(stringResource(visibleSheet.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    when (visibleSheet) {
                        CallSheet.Details -> caller?.let { Details(it) }
                        CallSheet.Reply -> call.replies.forEach { reply ->
                            TextButton(onClick = { sheet = null; PhoneCalls.service?.declineWithReply(call.id, reply) }) { Text(reply) }
                        }
                        CallSheet.Lines -> alternatives.forEach { other ->
                            TextButton(onClick = { sheet = null; focusCall(other) }) { Text(callTitle(other)) }
                        }
                        CallSheet.Merge -> mergeTargets.forEach { other ->
                            TextButton(onClick = { sheet = null; PhoneCalls.service?.merge(call.id, other.id) }) {
                                Text(callTitle(other))
                            }
                        }
                        CallSheet.Participants -> participants.forEach { participant ->
                            Text(callTitle(participant), style = MaterialTheme.typography.titleSmall)
                            Row {
                                if (participant.canSeparate) TextButton(onClick = {
                                    PhoneCalls.service?.manageParticipant(call.id, participant.id, separate = true)
                                    sheet = null
                                }) { Text(stringResource(R.string.call_separate)) }
                                if (participant.canDisconnectParticipant) TextButton(onClick = {
                                    PhoneCalls.service?.manageParticipant(call.id, participant.id, separate = false)
                                }) { Text(stringResource(R.string.call_remove_participant)) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { sheet = null }) { Text(stringResource(android.R.string.ok)) } })
    }

    private fun focusCall(call: PhoneCall) {
        selectedId = call.id
        showDialpad = false
    }

    private enum class CallSheet(val title: Int) {
        Details(R.string.call_details), Reply(R.string.call_reply), Lines(R.string.call_other_lines),
        Merge(R.string.call_merge), Participants(R.string.call_participants)
    }

    @Composable
    private fun OngoingControls(
        call: PhoneCall,
        audio: CallAudio,
        capture: InCallRecording,
        showRecording: Boolean,
        deviceLocked: Boolean,
        compact: Boolean
    ) {
        var showRoutes by remember { mutableStateOf(false) }
        val canAdd by PhoneCalls.canAddCall.collectAsStateWithLifecycle()
        val held = call.state == Call.STATE_HOLDING
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                // Always usable during a call: with two or more routes show the list, otherwise toggle speaker.
                // Names where the sound is going, so a call playing on forgotten earbuds isn't mistaken for a silent one.
                CallTool(R.string.call_audio, Icons.AutoMirrored.Outlined.VolumeUp, Modifier.fillMaxWidth(),
                    selected = showRoutes || audio.awayFromEar, compact = compact, detail = audio.route) {
                    if (audio.routes.size >= 2) showRoutes = true else PhoneCalls.service?.toggleSpeaker()
                }
                DropdownMenu(expanded = showRoutes, onDismissRequest = { showRoutes = false }) {
                    audio.routes.forEach { route ->
                        DropdownMenuItem(text = { Text(route, fontWeight = if (route == audio.route) FontWeight.Bold else FontWeight.Normal) },
                            onClick = { PhoneCalls.service?.route(route); showRoutes = false })
                    }
                }
            }
            CallTool(if (audio.muted) R.string.call_unmute else R.string.call_mute,
                if (audio.muted) Icons.Outlined.MicOff else Icons.Outlined.Mic, Modifier.weight(1f),
                selected = audio.muted, compact = compact) { PhoneCalls.service?.setMuted(!audio.muted) }
            CallTool(R.string.phone_keypad, Icons.Outlined.Dialpad, Modifier.weight(1f),
                enabled = !held, selected = showDialpad && !held, compact = compact) { showDialpad = !showDialpad }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CallTool(if (held) R.string.call_resume else R.string.call_hold, if (held) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                Modifier.weight(1f), enabled = held || call.canHold, selected = held, compact = compact) {
                PhoneCalls.action(call.id, if (held) CallAction.Resume else CallAction.Hold)
            }
            CallTool(R.string.call_add, Icons.Outlined.Add, Modifier.weight(1f), enabled = canAdd && !deviceLocked, compact = compact) {
                startActivity(Intent(this@LiveCallActivity, MainActivity::class.java).setAction(Intent.ACTION_DIAL)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            if (showRecording) {
                val recordLabel = when (capture) {
                    InCallRecording.Starting -> R.string.call_record_starting
                    InCallRecording.Active -> R.string.call_record_pause
                    InCallRecording.Paused -> R.string.call_record_resume
                    else -> R.string.call_record
                }
                CallTool(recordLabel, Icons.Outlined.FiberManualRecord, Modifier.weight(1f),
                    enabled = capture != InCallRecording.Unavailable && capture != InCallRecording.Starting,
                    selected = capture == InCallRecording.Active, recording = capture == InCallRecording.Active, compact = compact) {
                    PhoneCalls.service?.toggleRecording(call.id)
                }
            }
        }
    }

    @Composable
    private fun Dialpad(call: PhoneCall) {
        listOf("123", "456", "789", "*0#").forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { digit ->
                    Button(onClick = { PhoneCalls.service?.digit(call.id, digit) }, modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF253247), contentColor = Color(0xFFF1F5FB))) {
                        Text(digit.toString(), style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
        }
    }

    @Composable
    private fun CallerIdentity(call: PhoneCall, title: String, spam: Boolean, capture: InCallRecording, compact: Boolean) {
        val elapsed by produceState(0L, call.connected) {
            if (call.connected > 0) while (true) {
                value = (System.currentTimeMillis() - call.connected).coerceAtLeast(0) / 1000
                delay(1000)
            }
        }
        val status = when {
            call.answering -> R.string.call_answering
            call.ringing -> R.string.call_incoming
            call.state == Call.STATE_HOLDING -> R.string.call_held
            call.ongoing -> R.string.call_ongoing
            else -> R.string.call_calling
        }
        val indicator = if (call.state == Call.STATE_ACTIVE || call.answering) Color(0xFFACE9C1) else Color(0xFFD1DDEA)
        val initials = call.name?.split(Regex("\\s+"))?.filter { it.isNotBlank() }?.take(2)
            ?.joinToString("") { it.take(1) }?.uppercase()
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(color = indicator.copy(alpha = 0.12f), contentColor = indicator, shape = CircleShape) {
                Row(Modifier.padding(horizontal = 13.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.labelLarge)
                    if (call.connected > 0) Text(DateUtils.formatElapsedTime(elapsed), style = MaterialTheme.typography.labelLarge)
                }
            }
            if (!compact) {
                Surface(Modifier.padding(vertical = 6.dp).size(76.dp), shape = RoundedCornerShape(26.dp),
                    color = Color.White.copy(alpha = 0.10f), contentColor = Color(0xFFDDE9F8)) {
                    Box(contentAlignment = Alignment.Center) {
                        if (!initials.isNullOrBlank()) Text(initials, style = MaterialTheme.typography.headlineSmall)
                        else Icon(if (call.conference) Icons.Outlined.Groups else Icons.Outlined.Person, null, Modifier.size(34.dp))
                    }
                }
            }
            Text(title, style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (call.number != null && call.name != null && !call.conference) {
                val number = remember(call.number, call.maskedNumber) {
                    call.maskedNumber ?: displayPhoneNumber(call.number, phoneRegion(this@LiveCallActivity))
                }
                if (number != title) Text(number, style = MaterialTheme.typography.bodyLarge, color = Color(0xFFCDD7E5))
            }
            if (spam) Text(stringResource(R.string.call_spam), color = Color(0xFFFFC1BD), style = MaterialTheme.typography.labelLarge)
            if (capture == InCallRecording.Active || capture == InCallRecording.Paused) {
                val recording = capture == InCallRecording.Active
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.FiberManualRecord, null, Modifier.size(12.dp), tint = Color(0xFFFF958B))
                    Text(stringResource(if (recording) R.string.call_record_active else R.string.a11y_overlay_recording_paused),
                        color = Color(0xFFFFB3AC), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }

    @Composable
    private fun callTitle(call: PhoneCall): String =
        if (call.conference) stringResource(R.string.call_conference)
        else call.name ?: call.maskedNumber ?: call.number?.let { remember(it) { displayPhoneNumber(it, phoneRegion(this@LiveCallActivity)) } }
            ?: stringResource(R.string.call_unknown)

    @SuppressLint("MissingPermission")
    @Composable
    private fun Accounts(call: PhoneCall) {
        val telecom = getSystemService(TelecomManager::class.java)
        val accounts by produceState(emptyList<Pair<PhoneAccountHandle, String>>(), call.id) {
            value = withContext(Dispatchers.IO) {
                // The call itself lists the SIMs it can use when the phone-state permission is off.
                val handles = runCatching { telecom.callCapablePhoneAccounts }.getOrNull().orEmpty()
                    .ifEmpty { PhoneCalls.service?.selectableAccounts(call.id).orEmpty() }
                handles.map { handle ->
                    handle to (runCatching { telecom.getPhoneAccount(handle)?.label?.toString() }.getOrNull() ?: getString(R.string.settings_sim))
                }
            }
        }
        Text(stringResource(R.string.call_choose_sim), style = MaterialTheme.typography.titleMedium)
        accounts.forEach { (account, label) ->
            TextButton(onClick = { PhoneCalls.service?.chooseAccount(call.id, account) }) { Text(label) }
        }
    }

    @Composable
    private fun Details(caller: CallerLookup) {
        val history = caller.recent
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text(stringResource(when {
                    history == null -> R.string.call_recent_unavailable
                    history.isEmpty() -> R.string.call_first_time
                    else -> R.string.call_recent_title
                }), style = MaterialTheme.typography.titleMedium)
                history.orEmpty().forEach { recent ->
                    val direction = when (recent.type) {
                        CallLog.Calls.INCOMING_TYPE -> R.string.call_incoming
                        CallLog.Calls.OUTGOING_TYPE -> R.string.call_outgoing
                        CallLog.Calls.MISSED_TYPE -> R.string.call_missed
                        CallLog.Calls.REJECTED_TYPE -> R.string.call_decline
                        else -> R.string.call_recent_entry
                    }
                    val date = DateUtils.getRelativeTimeSpanString(recent.date, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                    Text(stringResource(R.string.call_recent_format, stringResource(direction), date),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    private data class RecentCall(val date: Long, val type: Int)
    private data class CallerLookup(val recent: List<RecentCall>?, val spam: Boolean)

    private fun lookup(number: String, call: PhoneCall): CallerLookup {
        val spam = call.incoming && PhoneOptions(this).callerIdEnabled && runCatching {
            val canonical = reputationNumber(number, phoneRegion(this))
            canonical?.let { SpamReputation.get(this).lookup(it) } != null
        }.getOrDefault(false)
        val recent = if (hasPermission(Manifest.permission.READ_CALL_LOG)) runCatching {
            val filter = Uri.withAppendedPath(CallLog.Calls.CONTENT_FILTER_URI, Uri.encode(number))
            contentResolver.query(filter, arrayOf(CallLog.Calls.DATE, CallLog.Calls.TYPE),
                "${CallLog.Calls.DATE} < ?", arrayOf(call.started.toString()), "${CallLog.Calls.DATE} DESC")
                ?.use { cursor ->
                    buildList {
                        while (size < 3 && cursor.moveToNext()) add(RecentCall(cursor.getLong(0), cursor.getInt(1)))
                    }
                }
        }.getOrNull() else null
        return CallerLookup(recent, spam)
    }
}

@Composable
private fun CallButton(
    label: Int,
    icon: ImageVector,
    color: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(onClick = onClick, modifier = modifier.heightIn(min = 64.dp), enabled = enabled,
        shape = RoundedCornerShape(22.dp), colors = ButtonDefaults.buttonColors(
            containerColor = color, contentColor = Color.White,
            disabledContainerColor = color.copy(alpha = 0.35f), disabledContentColor = Color(0xFFC5CFD8)
        )) {
        Icon(icon, null, Modifier.size(23.dp))
        Text(stringResource(label), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun CallTool(
    label: Int,
    icon: ImageVector,
    modifier: Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    compact: Boolean = false,
    recording: Boolean = false,
    detail: String? = null,
    onClick: () -> Unit
) {
    val background = when {
        recording -> Color(0xFF502929)
        selected -> Color(0xFF354D69)
        else -> Color(0xFF1C293B)
    }
    Surface(onClick = onClick, modifier = modifier.heightIn(min = if (compact) 56.dp else 72.dp),
        enabled = enabled, shape = RoundedCornerShape(18.dp), color = background,
        contentColor = when {
            !enabled -> Color(0xFF9AA8B8)
            recording -> Color(0xFFFFB3AC)
            else -> Color(0xFFF1F5FB)
        }) {
        Column(Modifier.padding(horizontal = 4.dp, vertical = if (compact) 6.dp else 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(icon, null, Modifier.size(22.dp))
            Spacer(Modifier.height(4.dp))
            Text(detail ?: stringResource(label), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                maxLines = if (detail == null) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
