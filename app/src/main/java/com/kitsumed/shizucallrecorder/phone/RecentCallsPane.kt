package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.provider.CallLog
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.enterprise.Enterprise
import com.kitsumed.shizucallrecorder.enterprise.EnterpriseSession
import com.kitsumed.shizucallrecorder.enterprise.LeadIdentity
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RecentCallsPane(editing: Boolean, onEdit: (Boolean) -> Unit, onCall: (String) -> Unit) {
    val context = LocalContext.current
    val region = remember(context) { phoneRegion(context) }
    val options = remember(context) { PhoneOptions(context) }
    val scope = rememberCoroutineScope()
    val (permission, requestPermission) = rememberPermission(Manifest.permission.READ_CALL_LOG)
    val history: PhoneHistoryViewModel = viewModel()
    val entries by history.recents.collectAsStateWithLifecycle()
    LaunchedEffect(permission) { history.observeRecents(permission) }
    var missedOnly by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<Long>()) }
    var details by remember { mutableStateOf<RecentCall?>(null) }
    var redial by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDeletion by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    // QCaller Enterprise: CRM leads show the lead name and, for reps, a masked number.
    val crmAccount by remember(context) { EnterpriseSession.get(context).account }.collectAsStateWithLifecycle()
    val crmLeads = remember(crmAccount, entries) { mutableMapOf<String, LeadIdentity?>() }
    fun crm(number: String): LeadIdentity? =
        if (crmAccount == null) null else crmLeads.getOrPut(number) { Enterprise.identity(context, number) }
    val writePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) confirmDeletion = true else feedback = R.string.recent_delete_permission
    }

    fun dialRecent(number: String) {
        if (options.confirmRecentCalls) redial = number else onCall(number)
    }

    if (!permission) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            FeaturePanel(Icons.Outlined.History, R.string.phone_recents, R.string.phone_call_log_permission) {
                TextButton(onClick = requestPermission) { Text(stringResource(R.string.phone_allow_call_log)) }
            }
        }
        return
    }
    val calls = entries?.getOrNull()?.filter { !missedOnly || it.type == CallLog.Calls.MISSED_TYPE }.orEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(!missedOnly, {
                    missedOnly = false
                    selected = emptySet()
                }, { Text(stringResource(R.string.recent_all)) })
                FilterChip(missedOnly, {
                    missedOnly = true
                    selected = emptySet()
                }, { Text(stringResource(R.string.phone_missed)) })
                TextButton(onClick = {
                    selected = emptySet()
                    feedback = null
                    onEdit(!editing)
                }) { Text(stringResource(if (editing) R.string.recent_done else R.string.phone_edit_recents)) }
            }
            feedback?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            if (editing && selected.isNotEmpty()) TextButton(onClick = {
                if (context.hasPermission(Manifest.permission.WRITE_CALL_LOG)) confirmDeletion = true
                else writePermission.launch(Manifest.permission.WRITE_CALL_LOG)
            }) { Text(pluralStringResource(R.plurals.recent_remove_selected, selected.size, selected.size)) }
            if (calls.isEmpty()) Text(stringResource(when {
                entries == null -> R.string.archive_loading
                entries?.isFailure == true -> R.string.phone_call_log_unavailable
                else -> R.string.phone_call_log_empty
            }), Modifier.padding(10.dp))
        }
        items(calls, key = RecentCall::id) { call ->
            val number = dialable(call.number)
            val lead = crm(call.number)
            val title = lead?.name ?: call.name?.takeIf(String::isNotBlank)
                ?: displayPhoneNumber(call.number, region).ifBlank { stringResource(R.string.sms_unknown_sender) }
            val subtitle = stringResource(R.string.phone_call_details,
                stringResource(callDirectionLabel(call.type)), date.format(Date(call.date)))
            if (editing) ListItem(
                headlineContent = { Text(title) },
                supportingContent = { Text(subtitle) },
                leadingContent = {
                    Checkbox(call.id in selected, onCheckedChange = { checked ->
                        selected = if (checked) selected + call.id else selected - call.id
                    })
                }
            ) else PhoneListRow(title, subtitle, onCall = { dialRecent(number) },
                dialable = number.isNotBlank(), onDetails = { details = call })
        }
    }
    details?.let { call ->
        val number = dialable(call.number)
        val normalized = remember(number, region) { reputationNumber(number, region) }
        val lead = crm(call.number)
        val masked = lead?.masked != null
        val displayNumber = lead?.masked ?: displayPhoneNumber(call.number, region)
        val reputation = remember(context) { SpamReputation.get(context) }
        val marked by produceState(false, normalized) {
            if (normalized != null) value = withContext(Dispatchers.IO) {
                runCatching { reputation.lookup(normalized)?.signal == SpamSignal.Marked }.getOrDefault(false)
            }
        }
        AlertDialog(
            onDismissRequest = { details = null },
            title = { Text(lead?.name ?: call.name ?: displayNumber.ifBlank { stringResource(R.string.sms_unknown_sender) }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (displayNumber.isNotBlank()) Text(displayNumber)
                    Text(stringResource(R.string.phone_call_details, stringResource(callDirectionLabel(call.type)),
                        date.format(Date(call.date))))
                    if (call.duration > 0) Text(stringResource(R.string.recent_duration, DateUtils.formatElapsedTime(call.duration)))
                    if (number.isNotBlank() && !masked) {
                        TextButton(onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText(null, call.number))
                            details = null
                        }) { Text(stringResource(R.string.recent_copy_number)) }
                        TextButton(onClick = {
                            if (!context.openContactEditor(number = call.number)) feedback = R.string.contact_editor_unavailable
                            details = null
                        }) { Text(stringResource(R.string.contact_add)) }
                    }
                    if (normalized != null) TextButton(onClick = {
                        val mark = !marked
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) { runCatching { reputation.setMarked(normalized, mark) }.isSuccess }
                            feedback = if (saved) {
                                if (mark) R.string.spam_marked_saved else R.string.spam_marked_removed
                            } else R.string.spam_marked_failed
                        }
                        details = null
                    }) { Text(stringResource(if (marked) R.string.spam_remove_mark else R.string.spam_mark_as)) }
                }
            },
            confirmButton = {
                TextButton(enabled = number.isNotBlank(), onClick = {
                    details = null
                    dialRecent(number)
                }) { Text(stringResource(R.string.phone_call)) }
            },
            dismissButton = { TextButton(onClick = { details = null }) { Text(stringResource(R.string.general_close)) } }
        )
    }
    redial?.let { number ->
        AlertDialog(
            onDismissRequest = { redial = null },
            title = { Text(stringResource(R.string.recent_confirm_title)) },
            text = { Text(crm(number)?.masked ?: displayPhoneNumber(number, region)) },
            confirmButton = {
                TextButton(onClick = { redial = null; onCall(number) }) { Text(stringResource(R.string.phone_call)) }
            },
            dismissButton = { TextButton(onClick = { redial = null }) { Text(stringResource(R.string.general_close)) } }
        )
    }
    if (confirmDeletion && selected.isNotEmpty()) AlertDialog(
        onDismissRequest = { confirmDeletion = false },
        title = { Text(pluralStringResource(R.plurals.recent_remove_selected, selected.size, selected.size)) },
        text = { Text(stringResource(R.string.recent_remove_explanation)) },
        confirmButton = {
            TextButton(onClick = {
                confirmDeletion = false
                val ids = selected.toList()
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { deleteRecentCalls(context, ids) } }
                    if (result.isFailure) feedback = R.string.recent_delete_permission
                    selected = emptySet()
                    history.refreshRecents()
                    onEdit(false)
                }
            }) { Text(stringResource(R.string.general_delete)) }
        },
        dismissButton = { TextButton(onClick = { confirmDeletion = false }) { Text(stringResource(R.string.general_close)) } }
    )
}

private fun callDirectionLabel(type: Int): Int = when (type) {
    CallLog.Calls.INCOMING_TYPE -> R.string.phone_incoming
    CallLog.Calls.OUTGOING_TYPE -> R.string.phone_outgoing
    CallLog.Calls.MISSED_TYPE -> R.string.phone_missed
    CallLog.Calls.BLOCKED_TYPE -> R.string.phone_blocked
    else -> R.string.phone_call
}
