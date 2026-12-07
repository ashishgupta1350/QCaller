package com.kitsumed.shizucallrecorder.phone

import android.telecom.Call
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsumed.shizucallrecorder.R
import kotlinx.coroutines.delay

@Composable
internal fun CallNavigationStatus(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val calls by PhoneCalls.calls.collectAsStateWithLifecycle()
    val ended by CallEndedNotice.visibleNotice.collectAsStateWithLifecycle()
    val active = calls.firstOrNull { it.parent == null && it.state == Call.STATE_ACTIVE }
        ?: calls.firstOrNull { it.parent == null && it.ongoing }
    if (active != null) {
        ActiveCallStatus(active, modifier, onOpen = { PhoneCalls.open(active.id) })
    } else ended?.let { notice ->
        Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.CallEnd, contentDescription = null)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.call_ended), style = MaterialTheme.typography.titleSmall)
                    Text(notice.call.caller, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                }
                Text(notice.call.durationText, style = MaterialTheme.typography.labelLarge)
                IconButton(onClick = { CallEndedNotice.dismiss(context, notice.until) }) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.call_dismiss_ended))
                }
            }
        }
    }
}

@Composable
internal fun ActiveCallStatus(call: PhoneCall, modifier: Modifier = Modifier, onOpen: (() -> Unit)? = null) {
    val context = LocalContext.current
    val region = remember(context) { phoneRegion(context) }
    val shape = MaterialTheme.shapes.large
    val base = modifier.fillMaxWidth()
    val elapsed by produceState(0L, call.connected) {
        if (call.connected > 0) while (true) {
            value = (System.currentTimeMillis() - call.connected).coerceAtLeast(0) / 1000
            delay(1000)
        }
    }
    Surface(if (onOpen != null) base.clip(shape).clickable(onClick = onOpen) else base, shape = shape,
        color = Color(answerCallColor), contentColor = Color.White) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.Call, contentDescription = null)
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (call.state == Call.STATE_HOLDING) R.string.call_held else R.string.call_ongoing),
                    style = MaterialTheme.typography.titleSmall)
                val identity = if (call.conference) stringResource(R.string.call_conference)
                    else call.name ?: call.maskedNumber ?: call.number?.let { displayPhoneNumber(it, region) } ?: stringResource(R.string.call_unknown)
                Text(identity, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
            if (call.connected > 0) Text(DateUtils.formatElapsedTime(elapsed), style = MaterialTheme.typography.labelLarge)
        }
    }
}
