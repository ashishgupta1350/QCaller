package com.kitsumed.shizucallrecorder.enterprise

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipboardManager
import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.phone.FeaturePanel
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------- Settings › Company

@Composable
internal fun CompanySettings(pairLink: String?) {
    val context = LocalContext.current
    val session = remember(context) { EnterpriseSession.get(context) }
    val account by session.account.collectAsStateWithLifecycle()
    val unpaired by session.unpairedNotice.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val initial = remember(pairLink) { pairLink?.let(EnterpriseRules::parsePairLink) }
    var server by rememberSaveable(pairLink) { mutableStateOf(initial?.server.orEmpty()) }
    var code by rememberSaveable(pairLink) { mutableStateOf(initial?.code.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmUnpair by remember { mutableStateOf(false) }

    fun fill(link: PairLink) {
        server = link.server
        code = link.code
        error = null
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val current = account
        if (current != null) {
            val queue by produceState(0 to null as String?, current) {
                val store = EnterpriseStore.get(context)
                store.revisions.collect { value = withContext(Dispatchers.IO) { store.pendingUploads() to store.lastError() } }
            }
            Text(current.settings?.companyName ?: stringResource(R.string.enterprise_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.enterprise_paired_as, current.userName.ifBlank { "?" },
                stringResource(roleLabel(current.role))))
            Text(current.server, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(when (current.settings?.policy ?: UploadPolicy.Choose) {
                UploadPolicy.All -> R.string.enterprise_policy_all
                UploadPolicy.Leads -> R.string.enterprise_policy_leads
                UploadPolicy.Choose -> R.string.enterprise_policy_choose
            }))
            if (queue.first > 0) Text(stringResource(R.string.enterprise_queue, queue.first))
            queue.second?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (current.isRep) Text(stringResource(R.string.enterprise_masking_note), color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(enabled = !busy, onClick = {
                Enterprise.requestUpload(context)
                Enterprise.appOpened(context)
            }) { Text(stringResource(R.string.enterprise_sync)) }
            TextButton(enabled = !busy, onClick = { confirmUnpair = true }) { Text(stringResource(R.string.enterprise_unpair)) }
        } else {
            if (unpaired) Text(stringResource(R.string.enterprise_unpaired), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.enterprise_pair_explanation))
            OutlinedTextField(
                value = server,
                onValueChange = { value ->
                    val link = EnterpriseRules.parsePairLink(value)
                    if (link != null) fill(link) else server = value.trim().take(300)
                },
                label = { Text(stringResource(R.string.enterprise_server)) },
                placeholder = { Text("https://crm.example.com") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
            )
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filter { char -> char in '0'..'9' }.take(8) },
                label = { Text(stringResource(R.string.enterprise_code)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
            )
            TextButton(enabled = !busy, onClick = {
                val text = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                    ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                val link = text?.let(EnterpriseRules::parsePairLink)
                if (link != null) fill(link) else error = context.getString(R.string.enterprise_pair_link_invalid)
            }) { Text(stringResource(R.string.enterprise_paste_link)) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Button(enabled = !busy && EnterpriseRules.isPairCode(code) && server.isNotBlank(), onClick = {
                val normalized = EnterpriseRules.normalizeServer(server)
                if (normalized == null) {
                    error = context.getString(R.string.enterprise_server_invalid)
                    return@Button
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        Enterprise.pair(context, PairLink(normalized, code))
                        code = ""
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = enterpriseErrorText(context, failure)
                    } finally {
                        busy = false
                    }
                }
            }) { Text(stringResource(R.string.enterprise_pair)) }
            Text(stringResource(R.string.enterprise_pair_privacy), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (confirmUnpair) AlertDialog(
        onDismissRequest = { confirmUnpair = false },
        title = { Text(stringResource(R.string.enterprise_unpair)) },
        text = { Text(stringResource(R.string.enterprise_unpair_confirm)) },
        confirmButton = {
            TextButton(onClick = {
                confirmUnpair = false
                busy = true
                scope.launch {
                    try {
                        Enterprise.unpair(context)
                    } finally {
                        busy = false
                    }
                }
            }) { Text(stringResource(R.string.enterprise_unpair)) }
        },
        dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text(stringResource(R.string.general_cancel)) } }
    )
}

private fun roleLabel(role: String): Int = when (role) {
    "owner" -> R.string.enterprise_role_owner
    "manager" -> R.string.enterprise_role_manager
    else -> R.string.enterprise_role_rep
}

// ---------------------------------------------------------------- Phone › Today

@Composable
internal fun UnpairedBanner(onPair: () -> Unit, onDismiss: () -> Unit) {
    FeaturePanel(Icons.Outlined.Info, R.string.enterprise_unpaired, R.string.enterprise_unpaired_detail) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPair) { Text(stringResource(R.string.enterprise_pair_again)) }
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_close)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TodayPane(
    viewModel: EnterpriseViewModel,
    account: EnterpriseAccount,
    onCall: (CrmLead) -> Unit,
    onOpenLead: (String) -> Unit
) {
    val state by viewModel.today.collectAsStateWithLifecycle()
    val dialing by viewModel.dialing.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { if (!state.loaded) viewModel.refreshToday() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (state.loaded) viewModel.refreshToday() }
    PullToRefreshBox(isRefreshing = state.loading, onRefresh = viewModel::refreshToday, modifier = Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
            if (state.items.isEmpty()) item {
                FeaturePanel(Icons.Outlined.Today, R.string.enterprise_today,
                    if (state.loaded) R.string.enterprise_today_empty else R.string.archive_loading)
            }
            items(state.items, key = CrmLead::id) { lead ->
                TodayRow(lead, account, dialing == lead.id, { onCall(lead) }, { onOpenLead(lead.id) })
            }
        }
    }
}

@Composable
private fun TodayRow(lead: CrmLead, account: EnterpriseAccount, dialing: Boolean, onCall: () -> Unit, onOpen: () -> Unit) {
    Surface(onClick = onCall, enabled = !dialing, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            overlineContent = lead.projectName?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
            headlineContent = { Text(lead.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        ReasonChip(lead)
                        // A brand-new lead already says "New" in its chip; show the stage only when it adds something.
                        if (!(lead.reason == "new" && lead.stage == "new")) {
                            Text(account.settings?.stageLabel(lead.stage) ?: lead.stage, style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    lead.phoneMasked?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            },
            leadingContent = {
                if (dialing) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                else Icon(Icons.Default.Call, stringResource(R.string.phone_call_contact, lead.name), tint = MaterialTheme.colorScheme.primary)
            },
            trailingContent = {
                IconButton(onClick = onOpen) { Icon(Icons.Outlined.Info, stringResource(R.string.enterprise_lead_details)) }
            }
        )
    }
}

@Composable
private fun ReasonChip(lead: CrmLead) {
    val context = LocalContext.current
    val text = when (lead.reason) {
        "new" -> stringResource(R.string.enterprise_reason_new)
        "retry" -> stringResource(R.string.enterprise_reason_retry)
        "followup" -> lead.nextCallAt?.let { stringResource(R.string.enterprise_reason_follow_up_at, whenText(context, it)) }
            ?: stringResource(R.string.enterprise_reason_follow_up)
        else -> return
    }
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.padding(horizontal = 10.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium)
    }
}

private fun whenText(context: Context, at: Long): String {
    val today = DateUtils.isToday(at)
    val flags = DateUtils.FORMAT_SHOW_TIME or (if (today) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    return DateUtils.formatDateTime(context, at, flags)
}

// ---------------------------------------------------------------- Lead screen

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LeadDialog(viewModel: EnterpriseViewModel, account: EnterpriseAccount, onCall: (CrmLead) -> Unit) {
    val state = viewModel.lead.collectAsStateWithLifecycle().value ?: return
    val context = LocalContext.current
    val dialing by viewModel.dialing.collectAsStateWithLifecycle()
    var note by rememberSaveable(state.id) { mutableStateOf("") }
    var askLostReason by remember(state.id) { mutableStateOf(false) }
    val settings = account.settings
    Dialog(onDismissRequest = viewModel::closeLead, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.padding(horizontal = 12.dp).widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(Modifier.padding(top = 12.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(state.detail?.lead?.name ?: stringResource(R.string.enterprise_lead_details), Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = viewModel::closeLead) { Icon(Icons.Outlined.Close, stringResource(R.string.general_close)) }
                }
                if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    state.error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                    state.saved?.let { saved -> item { Text(stringResource(saved), color = MaterialTheme.colorScheme.primary) } }
                    val detail = state.detail ?: return@LazyColumn
                    val lead = detail.lead
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOfNotNull(lead.projectName, lead.phoneMasked,
                                listOfNotNull(lead.configuration, lead.budget, lead.purpose).joinToString(" · ").ifBlank { null }
                            ).forEach { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            lead.nextCallAt?.let {
                                Text(stringResource(R.string.enterprise_next_call, whenText(context, it)) +
                                    (lead.nextCallReason?.let { reason -> " · $reason" } ?: ""))
                            }
                            lead.notes?.let { Text(it) }
                        }
                    }
                    item {
                        Button(enabled = dialing == null, onClick = { onCall(lead) }) {
                            Icon(Icons.Default.Call, null, Modifier.padding(end = 8.dp))
                            Text(stringResource(R.string.phone_call))
                        }
                    }
                    item {
                        Section(R.string.enterprise_stage) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                stages(settings).forEach { option ->
                                    FilterChip(selected = lead.stage == option.id, enabled = !state.busy, onClick = {
                                        if (option.id == lead.stage) return@FilterChip
                                        if (option.id == "lost") askLostReason = true else viewModel.setStage(option.id, null)
                                    }, label = { Text(option.label) })
                                }
                            }
                            if (lead.stage == "lost") lead.lostReason?.let { Text(stringResource(R.string.enterprise_lost_reason_value, it)) }
                        }
                    }
                    item {
                        Section(R.string.enterprise_follow_up) {
                            FollowUpChooser(enabled = !state.busy, allowClear = lead.nextCallAt != null) { viewModel.setFollowUp(it) }
                        }
                    }
                    item {
                        Section(R.string.enterprise_add_note) {
                            OutlinedTextField(note, { note = it.take(4000) }, Modifier.fillMaxWidth().heightIn(min = 90.dp),
                                label = { Text(stringResource(R.string.enterprise_note)) }, enabled = !state.busy)
                            TextButton(enabled = !state.busy && note.isNotBlank(), onClick = {
                                viewModel.addNote(note)
                                note = ""
                            }) { Text(stringResource(R.string.enterprise_save_note)) }
                        }
                    }
                    val calls = detail.calls
                    if (calls.isNotEmpty()) item { Text(stringResource(R.string.enterprise_calls), style = MaterialTheme.typography.titleMedium) }
                    items(calls, key = { "call:${it.id}" }) { call -> CallHistory(call, settings?.repsSeeScores != false || !account.isRep) }
                    val events = detail.events.filter { it.kind != "call" }
                    if (events.isNotEmpty()) item { Text(stringResource(R.string.enterprise_history), style = MaterialTheme.typography.titleMedium) }
                    items(events, key = { "event:${it.id}:${it.createdAt}" }) { event -> EventRow(event, settings) }
                }
            }
        }
    }
    if (askLostReason) LostReasonDialog(onDismiss = { askLostReason = false }) { reason ->
        askLostReason = false
        viewModel.setStage("lost", reason)
    }
}

@Composable
private fun Section(title: Int, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider()
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        content()
    }
}

private val fallbackStages = listOf("new", "contacted", "interested", "visit_booked", "visit_done", "negotiation", "booked", "lost")

private fun stages(settings: EnterpriseSettings?): List<StageOption> =
    settings?.stages?.takeIf(List<StageOption>::isNotEmpty)
        ?: fallbackStages.map { StageOption(it, it.replace('_', ' ').replaceFirstChar(Char::uppercase)) }

@Composable
private fun CallHistory(call: CrmCall, showScore: Boolean) {
    val context = LocalContext.current
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val direction = stringResource(if (call.direction == "in") R.string.phone_incoming else R.string.phone_outgoing)
            val duration = if (call.answered) DateUtils.formatElapsedTime(call.durationSec) else stringResource(R.string.enterprise_not_answered)
            Text("${whenText(context, call.startedAt)} · $direction · $duration", style = MaterialTheme.typography.labelLarge)
            if (showScore) call.score?.let { Text(stringResource(R.string.enterprise_score, it), color = MaterialTheme.colorScheme.primary) }
            call.summary?.let { Text(it) } ?: Text(stringResource(R.string.enterprise_call_status, call.status),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            call.nextStep?.let { Text(stringResource(R.string.enterprise_next_step, it)) }
            if (showScore && call.tips.isNotEmpty()) {
                Text(stringResource(R.string.enterprise_tips), style = MaterialTheme.typography.labelLarge)
                call.tips.forEach { Text("• $it") }
            }
        }
    }
}

@Composable
private fun EventRow(event: CrmEvent, settings: EnterpriseSettings?) {
    val context = LocalContext.current
    val data = event.data
    val detail = when (event.kind) {
        "note" -> data?.optString("text")
        "stage" -> listOf(data?.optString("from").orEmpty(), data?.optString("to").orEmpty())
            .filter(String::isNotBlank).joinToString(" → ") { settings?.stageLabel(it) ?: it }
        "followup" -> data?.optLong("next_call_at")?.takeIf { it > 0 }?.let { whenText(context, it) }
        else -> null
    }?.takeIf(String::isNotBlank)
    val kind = when (event.kind) {
        "note" -> stringResource(R.string.enterprise_event_note)
        "stage" -> stringResource(R.string.enterprise_stage)
        "dial" -> stringResource(R.string.enterprise_event_dial)
        "followup" -> stringResource(R.string.enterprise_follow_up)
        else -> event.kind.replace('_', ' ').replaceFirstChar(Char::uppercase)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(listOfNotNull(kind, event.userName, whenText(context, event.createdAt)).joinToString(" · "),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        detail?.let { Text(it) }
    }
}

@Composable
private fun LostReasonDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var reason by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.enterprise_lost_reason)) },
        text = {
            OutlinedTextField(reason, { reason = it.take(500) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.enterprise_lost_reason_hint)) })
        },
        confirmButton = { TextButton(enabled = reason.isNotBlank(), onClick = { onConfirm(reason.trim()) }) { Text(stringResource(R.string.general_ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) } }
    )
}

/** Quick follow-up times plus a date and time picker. [onPick] gets null to clear the follow-up. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FollowUpChooser(enabled: Boolean, allowClear: Boolean, selected: Long? = null, onPick: (Long?) -> Unit) {
    val context = LocalContext.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(false, { onPick(System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1)) }, enabled = enabled,
            label = { Text(stringResource(R.string.enterprise_follow_up_hour)) })
        FilterChip(false, { onPick(dayAt(1, 10)) }, enabled = enabled,
            label = { Text(stringResource(R.string.enterprise_follow_up_tomorrow)) })
        FilterChip(false, { onPick(dayAt(3, 10)) }, enabled = enabled,
            label = { Text(stringResource(R.string.enterprise_follow_up_days)) })
        FilterChip(false, { pickDateTime(context, onPick) }, enabled = enabled,
            label = { Text(stringResource(R.string.enterprise_follow_up_pick)) })
        if (allowClear) FilterChip(false, { onPick(null) }, enabled = enabled,
            label = { Text(stringResource(R.string.enterprise_follow_up_clear)) })
    }
    selected?.let { Text(stringResource(R.string.enterprise_next_call, whenText(context, it))) }
}

private fun dayAt(days: Int, hour: Int): Long = Calendar.getInstance().apply {
    add(Calendar.DAY_OF_YEAR, days)
    set(Calendar.HOUR_OF_DAY, hour)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun pickDateTime(context: Context, onPick: (Long?) -> Unit) {
    val now = Calendar.getInstance()
    DatePickerDialog(context, { _, year, month, day ->
        TimePickerDialog(context, { _, hour, minute ->
            onPick(Calendar.getInstance().apply {
                set(year, month, day, hour, minute, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis)
        }, 10, 0, DateFormat.is24HourFormat(context)).show()
    }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)).apply {
        datePicker.minDate = now.timeInMillis - 1000
    }.show()
}

// ---------------------------------------------------------------- After-call sheet

@Composable
internal fun EnterpriseAfterCall() {
    val context = LocalContext.current
    val session = remember(context) { EnterpriseSession.get(context) }
    val account by session.account.collectAsStateWithLifecycle()
    val current = account ?: return
    val store = remember(context) { EnterpriseStore.get(context) }
    var hidden by remember { mutableStateOf(emptySet<Long>()) }
    val pending by produceState<QueuedCall?>(null, store) {
        store.revisions.collect { value = withContext(Dispatchers.IO) { runCatching { store.pendingSheet() }.getOrNull() } }
    }
    val call = pending?.takeIf { it.rowId !in hidden } ?: return
    key(call.rowId) {
        AfterCallDialog(call, current.settings) { hidden = hidden + call.rowId }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AfterCallDialog(call: QueuedCall, settings: EnterpriseSettings?, onHide: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var answered by rememberSaveable { mutableStateOf(call.answered) }
    var stage by rememberSaveable { mutableStateOf<String?>(null) }
    var lostReason by rememberSaveable { mutableStateOf("") }
    var followUpSet by rememberSaveable { mutableStateOf(false) }
    var followUpAt by rememberSaveable { mutableStateOf<Long?>(null) }
    var note by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val ask = call.decision == EnterpriseStore.ASK

    fun run(action: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                action()
            } finally {
                busy = false
            }
        }
    }

    fun submit(send: Boolean?) {
        val answer = AfterCallAnswer(
            sendToCrm = send, answered = answered, stage = stage,
            lostReason = lostReason.trim().takeIf { stage == "lost" && it.isNotEmpty() },
            followUpSet = followUpSet, followUpAt = followUpAt, note = note
        )
        run { Enterprise.answerSheet(context, call, answer) }
    }

    AlertDialog(
        onDismissRequest = onHide,
        title = { Text(stringResource(R.string.enterprise_after_call_title)) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(call.label, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.enterprise_answered_question), style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(answered, { answered = true }, { Text(stringResource(R.string.enterprise_yes)) }, enabled = call.crmCallId == null)
                    FilterChip(!answered, { answered = false }, { Text(stringResource(R.string.enterprise_no)) }, enabled = call.crmCallId == null)
                }
                Text(stringResource(R.string.enterprise_stage), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    stages(settings).filter { it.id != "new" }.forEach { option ->
                        FilterChip(stage == option.id, { stage = if (stage == option.id) null else option.id }, { Text(option.label) })
                    }
                }
                if (stage == "lost") OutlinedTextField(lostReason, { lostReason = it.take(500) }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.enterprise_lost_reason)) })
                Text(stringResource(R.string.enterprise_follow_up), style = MaterialTheme.typography.labelLarge)
                FollowUpChooser(enabled = true, allowClear = followUpSet, selected = followUpAt) { at ->
                    followUpSet = at != null
                    followUpAt = at
                }
                OutlinedTextField(note, { note = it.take(2000) }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.enterprise_note)) })
                if (ask) Text(stringResource(R.string.enterprise_choose_explanation), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && (stage != "lost" || lostReason.isNotBlank()), onClick = { submit(if (ask) true else null) }) {
                Text(stringResource(if (ask) R.string.enterprise_send_to_crm else R.string.enterprise_save))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { if (ask) submit(false) else run { Enterprise.skipSheet(context, call) } }) {
                Text(stringResource(if (ask) R.string.enterprise_keep_private else R.string.enterprise_skip))
            }
        }
    )
}
