package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.compose.material.icons.automirrored.outlined.CallReceived
import androidx.compose.material.icons.automirrored.outlined.CallMade
import androidx.compose.material.icons.automirrored.outlined.CallMissed
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material.icons.outlined.Voicemail
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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

/** Calls with CRM leads. Every other filter is one of Android's call types, which are positive. */
private const val LEADS_FILTER = -1

@Composable
internal fun RecentCallsPane(editing: Boolean, onEdit: (Boolean) -> Unit, onCall: (String) -> Unit, onEditNumber: (String) -> Unit) {
    val context = LocalContext.current
    val region = remember(context) { phoneRegion(context) }
    val options = remember(context) { PhoneOptions(context) }
    val scope = rememberCoroutineScope()
    val (permission, requestPermission) = rememberPermission(Manifest.permission.READ_CALL_LOG)
    val history: PhoneHistoryViewModel = viewModel()
    val entries by history.recents.collectAsStateWithLifecycle()
    LaunchedEffect(permission) { history.observeRecents(permission) }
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
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(crmAccount == null) { if (crmAccount == null && filter == LEADS_FILTER) filter = 0 }
    val list = rememberLazyListState()
    val directory: ContactsDirectoryViewModel = viewModel()
    val contactsAllowed = context.hasPermission(Manifest.permission.READ_CONTACTS)
    LaunchedEffect(contactsAllowed) { directory.observe(contactsAllowed, canReadCallLog = true) }
    val numbers = directory.directory.collectAsStateWithLifecycle().value?.getOrNull()?.numbers
    val named = remember(entries, numbers) {
        entries?.getOrNull().orEmpty().map { call -> numbers?.nameOf(call.number)?.let { call.copy(name = it) } ?: call }
    }
    val calls = remember(named, filter, query, crmAccount) {
        named.filter { call ->
            (filter == 0 || (if (filter == LEADS_FILTER) crm(call.number) != null else call.type == filter)) && (query.isBlank() || run {
                val lead = crm(call.number)
                matchesPhoneSearch(lead?.name ?: call.name, lead?.masked ?: call.number, query)
            })
        }
    }
    KeepNewestInView(list, calls.firstOrNull()?.id)
    LaunchedEffect(calls) {
        selected = selected.intersect(calls.mapTo(mutableSetOf(), RecentCall::id))
    }
    fun finishEditing() {
        selected = emptySet()
        confirmDeletion = false
        onEdit(false)
    }
    fun toggle(id: Long) {
        selected = if (id in selected) selected - id else selected + id
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (editing) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::finishEditing) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.recent_done))
                }
                Text(stringResource(R.string.phone_selection_count, selected.size),
                    Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val all = selected.size == calls.size && calls.isNotEmpty()
                IconButton(enabled = calls.isNotEmpty(), onClick = {
                    selected = if (all) emptySet() else calls.mapTo(mutableSetOf(), RecentCall::id)
                }) {
                    Icon(if (all) Icons.Outlined.Deselect else Icons.Outlined.SelectAll,
                        stringResource(if (all) R.string.phone_deselect_all else R.string.phone_select_all))
                }
                IconButton(enabled = selected.isNotEmpty(), onClick = {
                    if (context.hasPermission(Manifest.permission.WRITE_CALL_LOG)) confirmDeletion = true
                    else writePermission.launch(Manifest.permission.WRITE_CALL_LOG)
                }) {
                    Icon(Icons.Outlined.Delete, stringResource(R.string.general_delete))
                }
            }
        } else {
            PhoneSearch(query, R.string.phone_search_calls) { query = it; list.requestScrollToItem(0) }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOfNotNull(if (crmAccount == null) null else LEADS_FILTER to R.string.enterprise_leads, 0 to R.string.phone_short_all, CallLog.Calls.MISSED_TYPE to R.string.phone_missed,
                    CallLog.Calls.INCOMING_TYPE to R.string.phone_incoming,
                    CallLog.Calls.OUTGOING_TYPE to R.string.phone_outgoing,
                    CallLog.Calls.BLOCKED_TYPE to R.string.phone_blocked)) { (type, label) ->
                    FilterChip(filter == type, { filter = type; list.requestScrollToItem(0) }, { Text(stringResource(label), maxLines = 1) })
                }
            }
        }
        if (editing) BackHandler { finishEditing() }
        feedback?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (calls.isEmpty()) item {
                Text(stringResource(when {
                    entries == null -> R.string.archive_loading
                    entries?.isFailure == true -> R.string.phone_call_log_unavailable
                    query.isNotBlank() || filter != 0 -> R.string.phone_no_matches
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
                    modifier = Modifier.toggleable(value = call.id in selected, onValueChange = { toggle(call.id) }),
                    headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(subtitle, style = MaterialTheme.typography.bodySmall) },
                    leadingContent = { Checkbox(call.id in selected, onCheckedChange = null) }
                ) else PhoneListRow(title, subtitle, onCall = { dialRecent(number) },
                    dialable = number.isNotBlank(), onDetails = { details = call },
                    missed = call.type == CallLog.Calls.MISSED_TYPE,
                    indicator = callDirectionIcon(call.type), tone = callDirectionTone(call.type),
                    onLongPress = {
                        feedback = null
                        selected = setOf(call.id)
                        onEdit(true)
                    })
            }
            if (entries?.getOrNull()?.size == history.callLimit && !editing) item {
                TextButton(onClick = { history.showOlderCalls() }) { Text(stringResource(R.string.phone_load_more_calls)) }
            }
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
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (displayNumber.isNotBlank()) Text(displayNumber)
                    Text(stringResource(R.string.phone_call_details, stringResource(callDirectionLabel(call.type)),
                        date.format(Date(call.date))))
                    if (call.duration > 0) Text(stringResource(R.string.recent_duration, DateUtils.formatElapsedTime(call.duration)))
                    if (number.isNotBlank() && !masked) {
                        TextButton(onClick = {
                            details = null
                            onEditNumber(number)
                        }) { Text(stringResource(R.string.phone_edit_number)) }
                        TextButton(onClick = {
                            if (!context.openCallIntent(Intent.ACTION_SENDTO, "smsto", number)) feedback = R.string.phone_no_sms_app
                            details = null
                        }) { Text(stringResource(R.string.phone_message)) }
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
                    if (result.getOrNull() != ids.size) feedback = R.string.recent_delete_permission
                    selected = emptySet()
                    history.refreshRecents()
                    onEdit(false)
                }
            }) { Text(stringResource(R.string.general_delete)) }
        },
        dismissButton = { TextButton(onClick = { confirmDeletion = false }) { Text(stringResource(R.string.general_close)) } }
    )
}

/** The list keeps its place by item, so without this a new first item would land just above the visible ones. */
@Composable
internal fun KeepNewestInView(list: LazyListState, newest: Any?) {
    val shown = remember { arrayOf(newest) }
    SideEffect {
        if (shown[0] != newest) {
            shown[0] = newest
            if (list.firstVisibleItemIndex == 0) list.requestScrollToItem(0)
        }
    }
}

private fun callDirectionTone(type: Int) = when (type) {
    CallLog.Calls.INCOMING_TYPE -> PhoneTone.Jade
    CallLog.Calls.OUTGOING_TYPE -> PhoneTone.Blue
    CallLog.Calls.MISSED_TYPE -> PhoneTone.Rose
    CallLog.Calls.BLOCKED_TYPE, CallLog.Calls.REJECTED_TYPE -> PhoneTone.Clay
    else -> PhoneTone.Plum
}

private fun callDirectionIcon(type: Int) = when (type) {
    CallLog.Calls.INCOMING_TYPE -> Icons.AutoMirrored.Outlined.CallReceived
    CallLog.Calls.OUTGOING_TYPE -> Icons.AutoMirrored.Outlined.CallMade
    CallLog.Calls.MISSED_TYPE -> Icons.AutoMirrored.Outlined.CallMissed
    CallLog.Calls.BLOCKED_TYPE -> Icons.Outlined.Block
    CallLog.Calls.REJECTED_TYPE -> Icons.Outlined.CallEnd
    CallLog.Calls.VOICEMAIL_TYPE -> Icons.Outlined.Voicemail
    else -> Icons.Outlined.History
}

private fun callDirectionLabel(type: Int): Int = when (type) {
    CallLog.Calls.REJECTED_TYPE -> R.string.phone_declined
    CallLog.Calls.VOICEMAIL_TYPE -> R.string.phone_voicemail_type
    CallLog.Calls.INCOMING_TYPE -> R.string.phone_incoming
    CallLog.Calls.OUTGOING_TYPE -> R.string.phone_outgoing
    CallLog.Calls.MISSED_TYPE -> R.string.phone_missed
    CallLog.Calls.BLOCKED_TYPE -> R.string.phone_blocked
    else -> R.string.phone_call
}
