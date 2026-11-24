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
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.outlined.Dialpad
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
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
        enableEdgeToEdge()
        readIntent(intent)
        val preferences = AppPreferences(this)
        setContent {
            val calls by PhoneCalls.calls.collectAsStateWithLifecycle()
            val audio by PhoneCalls.audio.collectAsStateWithLifecycle()
            val call = calls.firstOrNull { it.id == selectedId } ?: calls.firstOrNull(PhoneCall::ringing) ?: calls.lastOrNull()
            val dark = when (preferences.getThemeMode()) {
                AppPreferences.ThemeMode.LIGHT -> false
                AppPreferences.ThemeMode.DARK -> true
                AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            LaunchedEffect(calls.isEmpty()) { if (calls.isEmpty()) finish() }
            ShizuCallRecorderTheme(darkTheme = dark, dynamicColor = preferences.isDynamicColorEnabled()) {
                Surface(Modifier.fillMaxSize()) {
                    if (call != null) CallContent(call, calls, audio)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readIntent(intent)
    }

    private fun readIntent(intent: Intent) {
        selectedId = intent.data?.lastPathSegment
        showDialpad = intent.getBooleanExtra(QCallerInCallService.EXTRA_DIALPAD, false)
    }

    @Composable
    private fun CallContent(call: PhoneCall, calls: List<PhoneCall>, audio: CallAudio) {
        var deviceLocked by remember { mutableStateOf(locked) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { deviceLocked = locked }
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
        val duration by produceState(0L, call.connected) {
            if (call.connected > 0) while (true) {
                value = (System.currentTimeMillis() - call.connected).coerceAtLeast(0) / 1000
                delay(1000)
            }
        }
        val scheme = MaterialTheme.colorScheme
        val title = call.name ?: call.number ?: stringResource(R.string.call_unknown)
        val spam = caller?.spam == true
        val tint = if (spam) scheme.errorContainer else scheme.primaryContainer
        val ink = if (spam) scheme.onErrorContainer else scheme.onPrimaryContainer
        Column(
            Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Surface(color = tint, contentColor = ink, shape = MaterialTheme.shapes.extraLarge,
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 26.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Surface(shape = CircleShape, color = ink.copy(alpha = 0.12f), contentColor = ink) {
                        Icon(Icons.Filled.Call, null, Modifier.padding(16.dp).size(26.dp))
                    }
                    Text(when {
                        spam -> stringResource(R.string.call_spam)
                        call.ringing -> stringResource(R.string.call_incoming)
                        call.state == Call.STATE_HOLDING -> stringResource(R.string.call_held)
                        call.connected > 0 -> DateUtils.formatElapsedTime(duration)
                        else -> stringResource(R.string.call_outgoing)
                    }, style = MaterialTheme.typography.labelLarge)
                    Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center)
                    if (call.number != null && call.number != title) {
                        Text(call.number, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            when {
                call.ringing -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { PhoneCalls.action(call.id, CallAction.Decline) }, modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError)) {
                        Icon(Icons.Filled.CallEnd, null)
                        Text(stringResource(R.string.call_decline), Modifier.padding(start = 7.dp))
                    }
                    Button(onClick = { PhoneCalls.action(call.id, CallAction.Answer) }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Call, null)
                        Text(stringResource(R.string.call_answer), Modifier.padding(start = 7.dp))
                    }
                }
                else -> {
                    if (call.state == Call.STATE_SELECT_PHONE_ACCOUNT) Accounts(call)
                    if (call.state == Call.STATE_ACTIVE || call.state == Call.STATE_HOLDING) {
                        AudioControls(call, audio)
                    }
                    if (showDialpad && call.state == Call.STATE_ACTIVE) {
                        listOf("123", "456", "789", "*0#").forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                row.forEach { digit ->
                                    TextButton(onClick = { PhoneCalls.service?.digit(call.id, digit) }) {
                                        Text(digit.toString(), style = MaterialTheme.typography.titleLarge)
                                    }
                                }
                            }
                        }
                    }
                    Button(onClick = { PhoneCalls.action(call.id, CallAction.End) },
                        colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError)) {
                        Icon(Icons.Filled.CallEnd, null)
                        Text(stringResource(R.string.call_end), Modifier.padding(start = 8.dp))
                    }
                }
            }
            calls.filter { it.id != call.id }.forEach { other ->
                AssistChip(onClick = { selectedId = other.id; showDialpad = false },
                    label = { Text(other.name ?: other.number ?: stringResource(R.string.call_unknown)) })
            }
            if (!deviceLocked && call.number != null) caller?.let { Details(it) }
        }
    }

    @Composable
    private fun AudioControls(call: PhoneCall, audio: CallAudio) {
        var showRoutes by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton(onClick = { PhoneCalls.service?.setMuted(!audio.muted) }) {
                Icon(if (audio.muted) Icons.Outlined.MicOff else Icons.Outlined.Mic, null)
                Text(stringResource(if (audio.muted) R.string.call_unmute else R.string.call_mute), Modifier.padding(start = 3.dp))
            }
            androidx.compose.foundation.layout.Box {
                TextButton(onClick = { showRoutes = true }, enabled = audio.routes.isNotEmpty()) {
                    Icon(Icons.AutoMirrored.Outlined.VolumeUp, null)
                    Text(stringResource(R.string.call_audio), Modifier.padding(start = 3.dp))
                }
                DropdownMenu(expanded = showRoutes, onDismissRequest = { showRoutes = false }) {
                    audio.routes.forEach { route ->
                        DropdownMenuItem(text = { Text(route, fontWeight = if (route == audio.route) FontWeight.Bold else FontWeight.Normal) },
                            onClick = { PhoneCalls.service?.route(route); showRoutes = false })
                    }
                }
            }
            TextButton(onClick = { showDialpad = !showDialpad }, enabled = call.state == Call.STATE_ACTIVE) {
                Icon(Icons.Outlined.Dialpad, null)
                Text(stringResource(R.string.phone_keypad), Modifier.padding(start = 3.dp))
            }
        }
        if (call.canHold || call.state == Call.STATE_HOLDING) {
            val held = call.state == Call.STATE_HOLDING
            TextButton(onClick = { PhoneCalls.action(call.id, if (held) CallAction.Resume else CallAction.Hold) }) {
                Text(stringResource(if (held) R.string.call_resume else R.string.call_hold))
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Composable
    private fun Accounts(call: PhoneCall) {
        val telecom = getSystemService(TelecomManager::class.java)
        val accounts by produceState(emptyList<Pair<PhoneAccountHandle, String>>(), call.id) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    telecom.callCapablePhoneAccounts.map { handle ->
                        handle to (telecom.getPhoneAccount(handle)?.label?.toString() ?: getString(R.string.settings_sim))
                    }
                }.getOrDefault(emptyList())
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
