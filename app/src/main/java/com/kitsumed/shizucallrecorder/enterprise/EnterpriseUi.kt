package com.kitsumed.shizucallrecorder.enterprise

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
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
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.phone.FeaturePanel
import com.kitsumed.shizucallrecorder.phone.PhoneTone
import java.util.Calendar
import java.util.Date
import java.util.TimeZone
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
            FollowUpReminderSettings()
            if (!current.isRep) {
                WhatsAppMessageSettings(current)
                ArchivedLeadsSettings()
            }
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

@Composable
private fun WhatsAppMessageSettings(account: EnterpriseAccount) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(LeadMessage.enabled(context)) }
    var saved by remember(account) { mutableStateOf(LeadMessage.text(context, account)) }
    var text by rememberSaveable(account.server) { mutableStateOf(saved) }
    Section(R.string.enterprise_message_title) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.enterprise_message_summary), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Switch(checked = enabled, onCheckedChange = { value ->
                LeadMessage.setEnabled(context, value)
                enabled = value
            })
        }
        if (enabled) {
            OutlinedTextField(text, { text = it.take(1_000) }, Modifier.fillMaxWidth().heightIn(min = 140.dp), shape = MaterialTheme.shapes.large,
                label = { Text(stringResource(R.string.enterprise_message_label)) },
                supportingText = { Text(stringResource(R.string.enterprise_message_hint, LeadMessage.NAME)) })
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(enabled = text.isNotBlank() && text != saved, modifier = Modifier.heightIn(min = 52.dp), onClick = {
                    LeadMessage.setText(context, text.trim())
                    saved = text.trim()
                    text = saved
                }) { Text(stringResource(R.string.enterprise_save)) }
                OutlinedButton(enabled = text != LeadMessage.default(context, account), modifier = Modifier.heightIn(min = 52.dp), onClick = {
                    LeadMessage.setText(context, null)
                    saved = LeadMessage.default(context, account)
                    text = saved
                }) { Text(stringResource(R.string.general_reset)) }
            }
        }
    }
}

@Composable
private fun ArchivedLeadsSettings() {
    var open by rememberSaveable { mutableStateOf(false) }
    Section(R.string.enterprise_archived_title) {
        Text(stringResource(R.string.enterprise_archived_summary), color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 52.dp)) { Text(stringResource(R.string.enterprise_archived_show)) }
    }
    if (open) ArchivedLeadsDialog(onClose = { open = false })
}

@Composable
private fun ArchivedLeadsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(LeadListState(loading = true)) }
    var restoring by remember { mutableStateOf<String?>(null) }
    suspend fun run(action: suspend (EnterpriseApi) -> LeadListState) {
        state = try {
            action(EnterpriseApi.paired(context) ?: throw EnterpriseApi.Unpaired())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            state.copy(loading = false, error = enterpriseErrorText(context, error))
        }
    }
    LaunchedEffect(Unit) {
        run { api -> LeadListState(api.leads(archived = true).sortedByDescending { it.archivedAt }, loaded = true) }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(horizontal = 12.dp).widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.padding(top = 14.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.enterprise_archived_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, stringResource(R.string.general_close)) }
                }
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                state.error?.let { Text(it, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.error) }
                if (state.loaded && state.items.isEmpty()) Text(stringResource(R.string.enterprise_archived_empty),
                    Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(state.items, key = CrmLead::id) { lead ->
                        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
                            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                LeadAvatar(lead.name)
                                Column(Modifier.weight(1f)) {
                                    Text(lead.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    lead.shownPhone(context)?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) }
                                }
                                OutlinedButton(enabled = restoring == null, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                                    restoring = lead.id
                                    scope.launch {
                                        run { api ->
                                            api.archive(lead.id, false)
                                            state.copy(items = state.items.filter { it.id != lead.id }, error = null)
                                        }
                                        restoring = null
                                    }
                                }) { Text(stringResource(R.string.enterprise_restore)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FollowUpReminderSettings() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(FollowUpReminders.enabled(context)) }
    var notificationAccess by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    var precise by remember { mutableStateOf(FollowUpReminders.canScheduleExactly(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        notificationAccess = NotificationManagerCompat.from(context).areNotificationsEnabled()
        precise = FollowUpReminders.canScheduleExactly(context)
        if (enabled) FollowUpReminders.restore(context)
    }
    Section(R.string.enterprise_follow_up_reminders) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.enterprise_follow_up_reminders_summary), Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Switch(checked = enabled, onCheckedChange = { value ->
                FollowUpReminders.setEnabled(context, value)
                enabled = value
                if (value) Enterprise.pollNow(context.applicationContext, replace = true)
            })
        }
        if (enabled && !notificationAccess) {
            TextButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }) { Text(stringResource(R.string.enterprise_allow_reminder_notifications)) }
        }
        if (enabled && !precise) {
            Text(stringResource(R.string.enterprise_precise_reminder_summary), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
            }) { Text(stringResource(R.string.enterprise_allow_precise_reminders)) }
        }
    }
}

private fun roleLabel(role: String): Int = when (role) {
    "owner" -> R.string.enterprise_role_owner
    "manager" -> R.string.enterprise_role_manager
    else -> R.string.enterprise_role_rep
}

// ---------------------------------------------------------------- Phone › Leads

@Composable
internal fun UnpairedBanner(onPair: () -> Unit, onDismiss: () -> Unit) {
    FeaturePanel(Icons.Outlined.Info, R.string.enterprise_unpaired, R.string.enterprise_unpaired_detail) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPair) { Text(stringResource(R.string.enterprise_pair_again)) }
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.general_close)) }
        }
    }
}

private enum class LeadsSection(val label: Int) {
    Today(R.string.enterprise_today), FollowUps(R.string.enterprise_follow_ups), All(R.string.enterprise_all_leads)
}

/** Everything about leads on one tab: who to call today, who to call back, and all of them. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LeadsHome(
    viewModel: EnterpriseViewModel,
    account: EnterpriseAccount,
    onCall: (CrmLead) -> Unit,
    onOpenLead: (String) -> Unit
) {
    val context = LocalContext.current
    val today by viewModel.today.collectAsStateWithLifecycle()
    val dialing by viewModel.dialing.collectAsStateWithLifecycle()
    val listError by viewModel.listError.collectAsStateWithLifecycle()
    val revision by viewModel.leadsRevision.collectAsStateWithLifecycle()
    val form by viewModel.leadForm.collectAsStateWithLifecycle()
    val openChat = rememberWhatsApp(viewModel, account)
    val now = rememberMinute()
    var section by rememberSaveable { mutableStateOf(LeadsSection.Today) }
    var showActivity by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var all by remember(account.server, account.userName, account.role) { mutableStateOf(LeadListState(loading = true)) }
    LaunchedEffect(account.server, account.userName, account.role, revision, refresh) {
        all = all.copy(loading = true, error = null)
        all = try {
            LeadListState(items = viewModel.allLeads(), loaded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            all.copy(loading = false, error = enterpriseErrorText(context, error))
        }
    }
    LaunchedEffect(Unit) { if (!today.loaded) viewModel.refreshToday() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (!all.loading) refresh += 1
        if (today.loaded) viewModel.refreshToday()
    }
    var search by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(LeadSort.Newest) }
    var within by rememberSaveable { mutableStateOf(CalledWithin.All) }
    var scheduling by remember { mutableStateOf<CrmLead?>(null) }
    val query = search.trim()
    val latest = remember(all.items) { LeadList.latest(all.items) }
    val state = if (section == LeadsSection.Today) today else all
    val followUps = remember(all.items, within, now) { LeadList.followUps(all.items, within, now) }
    val due = remember(all.items, now) {
        LeadList.followUps(all.items, CalledWithin.All, now).let { (it[FollowUpGroup.Overdue]?.size ?: 0) + (it[FollowUpGroup.Today]?.size ?: 0) }
    }
    val shown = remember(section, today.items, all.items, followUps, query, sort) {
        when (section) {
            LeadsSection.Today -> today.items
            LeadsSection.FollowUps -> followUps.values.flatten()
            LeadsSection.All -> LeadList.sorted(LeadList.matching(all.items, query), sort)
        }
    }

    form?.let { AddWhatsAppLeadDialog(viewModel, it) }
    scheduling?.let { lead ->
        AlertDialog(
            onDismissRequest = { scheduling = null },
            title = { Text(stringResource(R.string.enterprise_call_back_when, lead.name)) },
            text = {
                FollowUpChooser(enabled = true, allowClear = lead.nextCallAt != null) { at ->
                    scheduling = null
                    viewModel.scheduleFollowUp(lead.id, at)
                }
            },
            confirmButton = { TextButton(onClick = { scheduling = null }) { Text(stringResource(R.string.general_cancel)) } }
        )
    }
    if (showActivity) DailyActivityDialog(viewModel, onClose = { showActivity = false })
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.weight(1f).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer).padding(4.dp).selectableGroup()) {
                LeadsSection.entries.forEach { option ->
                    val chosen = section == option
                    Box(Modifier.weight(if (option == LeadsSection.FollowUps) 1.3f else 1f).heightIn(min = 48.dp).clip(CircleShape)
                        .background(if (chosen) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .selectable(chosen, role = Role.Tab) { section = option }, contentAlignment = Alignment.Center) {
                        BadgedBox(badge = { if (option == LeadsSection.FollowUps && due > 0) Badge { Text("$due") } }) {
                            Text(stringResource(option.label), maxLines = 1, style = MaterialTheme.typography.labelLarge,
                                color = if (chosen) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            IconButton(onClick = { showActivity = true }) { Icon(Icons.Outlined.BarChart, stringResource(R.string.enterprise_daily_activity)) }
        }
        if (section == LeadsSection.All) Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                shape = CircleShape,
                placeholder = { Text(stringResource(if (account.isRep) R.string.enterprise_leads_search else R.string.enterprise_leads_search_number),
                    maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = { Icon(Icons.Outlined.Search, null) }
            )
            IconButton(onClick = viewModel::startLeadForm) { Icon(Icons.Outlined.PersonAdd, stringResource(R.string.enterprise_whatsapp_add)) }
        }
        PullToRefreshBox(
            isRefreshing = state.loading,
            onRefresh = { refresh += 1; viewModel.refreshToday() },
            modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp)
        ) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (section) {
                    LeadsSection.Today -> if (latest.isNotEmpty()) item(key = "latest") { LatestLeads(latest, now, onOpenLead) }
                    LeadsSection.FollowUps -> item(key = "within") { ChoiceChips(CalledWithin.entries, within, CalledWithin::label) { within = it } }
                    LeadsSection.All -> item(key = "sort") { ChoiceChips(LeadSort.entries, sort, LeadSort::label) { sort = it } }
                }
                listError?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                state.error?.let { message ->
                    item {
                        Text(message, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { refresh += 1; viewModel.refreshToday() }) { Text(stringResource(R.string.enterprise_leads_retry)) }
                    }
                }
                if (shown.isEmpty() && state.error == null) item {
                    FeaturePanel(if (section == LeadsSection.Today) Icons.Outlined.Today else Icons.Outlined.Search, section.label, when {
                        !state.loaded -> R.string.archive_loading
                        section == LeadsSection.Today -> R.string.enterprise_today_empty
                        section == LeadsSection.FollowUps -> if (within == CalledWithin.All) R.string.enterprise_follow_ups_empty else R.string.enterprise_called_empty
                        query.isNotEmpty() -> R.string.enterprise_leads_no_match
                        state.items.isNotEmpty() -> R.string.enterprise_leads_all_contacted
                        else -> R.string.enterprise_leads_empty
                    })
                }
                if (section == LeadsSection.FollowUps) followUps.forEach { (group, leads) ->
                    item(key = group) {
                        Text(stringResource(R.string.enterprise_due_heading, stringResource(group.label), leads.size), Modifier.padding(top = 8.dp),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            color = if (group == FollowUpGroup.Overdue) PhoneTone.Rose.ink else MaterialTheme.colorScheme.onSurface)
                    }
                    items(leads, key = CrmLead::id) { lead ->
                        LeadRowCard(lead, now, dialing == lead.id, { onCall(lead) }, openChat?.let { open -> { open(lead) } }, { onOpenLead(lead.id) },
                            footer = {
                                FollowUpBar(lead, group, lead.nextCallAt?.let { whenText(context, it) }, enabled = dialing == null) { scheduling = lead }
                            })
                    }
                } else items(shown, key = CrmLead::id) { lead ->
                    LeadRowCard(lead, now, dialing == lead.id, { onCall(lead) }, openChat?.let { open -> { open(lead) } }, { onOpenLead(lead.id) },
                        // The time and "Never" already say a lead is new.
                        tag = when {
                            section == LeadsSection.Today && lead.reason != "new" -> { { ReasonChip(lead) } }
                            section != LeadsSection.Today && lead.stage != "new" -> {
                                { StagePill(lead.stage, account.settings?.stageLabel(lead.stage) ?: lead.stage) }
                            }
                            else -> null
                        })
                }
            }
        }
    }
}

/** Opens a lead's chat with the saved message typed in, or null for reps, whose numbers stay masked. */
@Composable
private fun rememberWhatsApp(viewModel: EnterpriseViewModel, account: EnterpriseAccount): ((CrmLead) -> Unit)? {
    val context = LocalContext.current
    if (account.isRep) return null
    return { lead ->
        viewModel.whatsApp(lead.id) { phone ->
            if (!context.openWhatsApp(phone, LeadMessage.forLead(context, account, lead.name))) viewModel.whatsAppMissing(lead.id)
        }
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

/** Names of the buyer fields: a property buyer's, or an agency client's. */
internal data class NeedLabels(val title: Int, val budget: Int, val configuration: Int, val configurationHint: Int, val purpose: Int)

internal fun needLabels(settings: EnterpriseSettings?) =
    if (settings?.agency == true) NeedLabels(R.string.enterprise_agency_needs, R.string.enterprise_agency_budget, R.string.enterprise_agency_services,
        R.string.enterprise_agency_services, R.string.enterprise_agency_business)
    else NeedLabels(R.string.enterprise_buyer_needs, R.string.enterprise_buyer_budget, R.string.enterprise_unit_type,
        R.string.enterprise_unit_configuration, R.string.enterprise_purchase_purpose)

private enum class LeadEditorType { Needs, FollowUp }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LeadDialog(viewModel: EnterpriseViewModel, account: EnterpriseAccount, onCall: (CrmLead) -> Unit) {
    val state = viewModel.lead.collectAsStateWithLifecycle().value ?: return
    val context = LocalContext.current
    val dialing by viewModel.dialing.collectAsStateWithLifecycle()
    val openChat = rememberWhatsApp(viewModel, account)
    var note by rememberSaveable(state.id) { mutableStateOf("") }
    var askLostReason by remember(state.id) { mutableStateOf(false) }
    var askArchive by remember(state.id) { mutableStateOf(false) }
    var editor by rememberSaveable(state.id) { mutableStateOf<LeadEditorType?>(null) }
    LaunchedEffect(state.saved) {
        when (state.saved) {
            R.string.enterprise_saved_needs -> if (editor == LeadEditorType.Needs) editor = null
            R.string.enterprise_saved_follow_up -> if (editor == LeadEditorType.FollowUp) editor = null
            R.string.enterprise_saved_note -> note = "" // Kept until saved, so a failed save doesn't lose it.
            else -> Unit
        }
    }
    val settings = account.settings
    val labels = needLabels(settings)
    Dialog(onDismissRequest = viewModel::closeLead, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.padding(horizontal = 12.dp).widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(Modifier.padding(top = 14.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    state.detail?.lead?.let { LeadAvatar(it.name, 48.dp) }
                    Column(Modifier.weight(1f)) {
                        Text(state.detail?.lead?.name ?: stringResource(R.string.enterprise_lead_details),
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        state.detail?.lead?.let { lead ->
                            Text(listOfNotNull(lead.source, lead.projectName, lead.shownPhone(context)).joinToString(" · "),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(onClick = viewModel::closeLead) { Icon(Icons.Outlined.Close, stringResource(R.string.general_close)) }
                }
                if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                // Above the list, so a message is seen wherever the list is scrolled to.
                state.error?.let { Text(it, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.error) }
                state.saved?.let { Text(stringResource(it), Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.primary) }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val detail = state.detail ?: return@LazyColumn
                    val lead = detail.lead
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            WideButton(Icons.Default.Call, R.string.phone_call, onClick = { onCall(lead) }, modifier = Modifier.weight(1f),
                                enabled = dialing == null, main = true)
                            // WhatsApp shows the full number, which stays masked for reps.
                            if (!account.isRep) WideButton(Icons.AutoMirrored.Outlined.Chat, R.string.enterprise_whatsapp, modifier = Modifier.weight(1.35f),
                                enabled = dialing == null, onClick = { openChat?.invoke(lead) })
                            if (!account.isRep) FilledIconButton(modifier = Modifier.size(52.dp), enabled = !state.busy, shape = MaterialTheme.shapes.large,
                                onClick = { if (lead.archivedAt == null) askArchive = true else viewModel.restoreLead() },
                                colors = IconButtonDefaults.filledIconButtonColors(containerColor = PhoneTone.Clay.tint, contentColor = PhoneTone.Clay.ink)) {
                                if (lead.archivedAt == null) Icon(Icons.Outlined.Archive, stringResource(R.string.enterprise_archive_lead))
                                else Icon(Icons.Outlined.Unarchive, stringResource(R.string.enterprise_restore_lead))
                            }
                        }
                    }
                    lead.notes?.let { notes -> item { LeadCard(stringResource(R.string.enterprise_lead_notes)) { Text(notes, style = MaterialTheme.typography.bodyMedium) } } }
                    item { WhatsAppChatCard(detail.chat, state.busy, labels) { viewModel.editChat(copiedText(context)?.takeIf(EnterpriseRules::looksLikeChat).orEmpty()) } }
                    item {
                        LeadCard(stringResource(R.string.enterprise_follow_up), action = {
                            TextButton(enabled = !state.busy, onClick = {
                                viewModel.beginLeadEdit()
                                editor = LeadEditorType.FollowUp
                            }) {
                                Text(stringResource(if (lead.nextCallAt == null) R.string.enterprise_add_follow_up else R.string.enterprise_edit_follow_up))
                            }
                        }) {
                            if (lead.nextCallAt == null) Text(stringResource(R.string.enterprise_no_follow_up))
                            else {
                                Text(followUpDateTime(context, lead.nextCallAt))
                                lead.nextCallReason?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            }
                        }
                    }
                    item {
                        LeadCard(stringResource(labels.title), action = {
                            TextButton(enabled = !state.busy, onClick = {
                                viewModel.beginLeadEdit()
                                editor = LeadEditorType.Needs
                            }) { Text(stringResource(R.string.enterprise_edit_needs)) }
                        }) {
                            Fact(stringResource(labels.budget), lead.budget ?: stringResource(R.string.enterprise_need_empty))
                            Fact(stringResource(labels.configuration), lead.configuration ?: stringResource(R.string.enterprise_need_empty))
                            Fact(stringResource(labels.purpose), lead.purpose ?: stringResource(R.string.enterprise_need_empty))
                        }
                    }
                    item {
                        LeadCard(stringResource(R.string.enterprise_stage)) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                stages(settings).forEach { option ->
                                    ChoiceChip(selected = lead.stage == option.id, enabled = !state.busy, onClick = {
                                        if (option.id == lead.stage) return@ChoiceChip
                                        if (option.id == "lost") askLostReason = true else viewModel.setStage(option.id, null)
                                    }, label = { Text(option.label) })
                                }
                            }
                            if (lead.stage == "lost") lead.lostReason?.let { Text(stringResource(R.string.enterprise_lost_reason_value, it)) }
                        }
                    }
                    item {
                        LeadCard(stringResource(R.string.enterprise_add_note)) {
                            OutlinedTextField(note, { note = it.take(4000) }, Modifier.fillMaxWidth().heightIn(min = 90.dp), shape = MaterialTheme.shapes.large,
                                label = { Text(stringResource(R.string.enterprise_note)) }, enabled = !state.busy)
                            TextButton(enabled = !state.busy && note.isNotBlank(), onClick = {
                                viewModel.addNote(note)
                            }) { Text(stringResource(R.string.enterprise_save_note)) }
                        }
                    }
                    val calls = detail.calls
                    if (calls.isNotEmpty()) item { Text(stringResource(R.string.enterprise_calls), Modifier.padding(start = 6.dp, top = 6.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
                    items(calls, key = { "call:${it.id}" }) { call -> CallHistory(call, settings?.repsSeeScores != false || !account.isRep) }
                    val events = detail.events.filter { it.kind != "call" }
                    if (events.isNotEmpty()) item { Text(stringResource(R.string.enterprise_history), Modifier.padding(start = 6.dp, top = 6.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
                    items(events, key = { "event:${it.id}:${it.createdAt}" }) { event -> EventRow(event, settings) }
                }
            }
        }
    }
    if (askArchive) AlertDialog(
        onDismissRequest = { askArchive = false },
        title = { Text(stringResource(R.string.enterprise_archive_title, state.detail?.lead?.name.orEmpty())) },
        text = { Text(stringResource(R.string.enterprise_archive_text)) },
        confirmButton = {
            TextButton(onClick = {
                askArchive = false
                viewModel.archiveLead()
            }) { Text(stringResource(R.string.enterprise_archive)) }
        },
        dismissButton = { TextButton(onClick = { askArchive = false }) { Text(stringResource(R.string.general_cancel)) } }
    )
    if (askLostReason) LostReasonDialog(onDismiss = { askLostReason = false }) { reason ->
        askLostReason = false
        viewModel.setStage("lost", reason)
    }
    state.detail?.lead?.let { lead ->
        when (editor) {
            LeadEditorType.Needs -> NeedsEditor(lead, labels, state.busy, state.error, { editor = null }, viewModel::updateNeeds)
            LeadEditorType.FollowUp -> FollowUpEditor(lead, state.busy, state.error, { editor = null }, viewModel::setFollowUp)
            null -> Unit
        }
    }
    state.chatDraft?.let { draft ->
        PasteChatDialog(draft, state.busy, state.chatError, onChange = viewModel::editChat, onSave = viewModel::saveChat, onDismiss = { viewModel.editChat(null) })
    }
}

@Composable
private fun Section(title: Int, action: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider()
        if (action == null) Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            action()
        }
        content()
    }
}

@Composable
private fun NeedsEditor(
    lead: CrmLead,
    labels: NeedLabels,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (String?, String?, String?) -> Unit
) {
    var budget by rememberSaveable(lead.id) { mutableStateOf(lead.budget.orEmpty()) }
    var configuration by rememberSaveable(lead.id) { mutableStateOf(lead.configuration.orEmpty()) }
    var purpose by rememberSaveable(lead.id) { mutableStateOf(lead.purpose.orEmpty()) }
    val editedBudget = budget.trim().takeIf { it != lead.budget.orEmpty() }
    val editedConfiguration = configuration.trim().takeIf { it != lead.configuration.orEmpty() }
    val editedPurpose = purpose.trim().takeIf { it != lead.purpose.orEmpty() }
    LeadEditorDialog(R.string.enterprise_edit_needs, busy, error,
        canSave = editedBudget != null || editedConfiguration != null || editedPurpose != null,
        onDismiss = onDismiss, onSave = { onSave(editedBudget, editedConfiguration, editedPurpose) }) {
        OutlinedTextField(budget, { budget = it.take(200) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, singleLine = true, enabled = !busy,
            label = { Text(stringResource(labels.budget)) })
        OutlinedTextField(configuration, { configuration = it.take(200) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, singleLine = true, enabled = !busy,
            label = { Text(stringResource(labels.configurationHint)) })
        OutlinedTextField(purpose, { purpose = it.take(200) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, singleLine = true, enabled = !busy,
            label = { Text(stringResource(labels.purpose)) })
    }
}

@Composable
private fun FollowUpEditor(
    lead: CrmLead,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (Long?, String?) -> Unit
) {
    val context = LocalContext.current
    val defaultAt = remember(lead.id) {
        Calendar.getInstance(crmTimeZone).apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 10)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
    var at by rememberSaveable(lead.id) { mutableStateOf<Long?>(lead.nextCallAt ?: defaultAt) }
    var reason by rememberSaveable(lead.id) { mutableStateOf(lead.nextCallReason.orEmpty()) }
    val editedReason = reason.trim().takeIf { it != lead.nextCallReason.orEmpty() }
    val time = at
    LeadEditorDialog(if (lead.nextCallAt == null) R.string.enterprise_add_follow_up else R.string.enterprise_edit_follow_up,
        busy, error, canSave = time != lead.nextCallAt || (time != null && editedReason != null),
        onDismiss = onDismiss, onSave = { onSave(time, editedReason) }) {
        if (time == null) {
            Text(stringResource(R.string.enterprise_no_follow_up))
            OutlinedButton(enabled = !busy, onClick = { at = lead.nextCallAt ?: defaultAt }) {
                Text(stringResource(R.string.enterprise_add_follow_up))
            }
        } else {
            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                val date = crmCalendar(time)
                DatePickerDialog(context, { _, year, month, day ->
                    at = date.apply { set(year, month, day) }.timeInMillis
                }, date.get(Calendar.YEAR), date.get(Calendar.MONTH), date.get(Calendar.DAY_OF_MONTH)).show()
            }) {
                Text(stringResource(R.string.enterprise_follow_up_date_value, followUpDate(context, time)))
            }
            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                val date = crmCalendar(time)
                TimePickerDialog(context, { _, hour, minute ->
                    at = date.apply {
                        set(Calendar.HOUR_OF_DAY, hour)
                        set(Calendar.MINUTE, minute)
                    }.timeInMillis
                }, date.get(Calendar.HOUR_OF_DAY), date.get(Calendar.MINUTE), DateFormat.is24HourFormat(context)).show()
            }) {
                Text(stringResource(R.string.enterprise_follow_up_time_value, followUpTime(context, time)))
            }
            OutlinedTextField(reason, { reason = it.take(200) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, enabled = !busy,
                label = { Text(stringResource(R.string.enterprise_follow_up_reason)) }, minLines = 2)
            if (lead.nextCallAt != null) TextButton(enabled = !busy, onClick = { at = null }) {
                Text(stringResource(R.string.enterprise_remove_follow_up))
            }
        }
    }
}

@Composable
private fun LeadEditorDialog(
    title: Int,
    busy: Boolean,
    error: String?,
    canSave: Boolean,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    fields: @Composable () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                fields()
            }
        },
        confirmButton = {
            TextButton(enabled = canSave && !busy, onClick = onSave) { Text(stringResource(R.string.enterprise_save)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.general_cancel)) }
        }
    )
}

private val crmTimeZone = TimeZone.getTimeZone("Asia/Kolkata")

private fun crmCalendar(at: Long) = Calendar.getInstance(crmTimeZone).apply { timeInMillis = at }

private fun followUpDate(context: Context, at: Long): String =
    DateFormat.getMediumDateFormat(context).apply { timeZone = crmTimeZone }.format(Date(at))

private fun followUpTime(context: Context, at: Long): String =
    DateFormat.getTimeFormat(context).apply { timeZone = crmTimeZone }.format(Date(at))

internal fun followUpDateTime(context: Context, at: Long): String =
    context.getString(R.string.enterprise_follow_up_datetime, followUpDate(context, at), followUpTime(context, at))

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
        "followup" -> data?.let { entry ->
            val at = entry.optLong("at", entry.optLong("next_call_at"))
            if (at > 0) listOfNotNull(followUpDateTime(context, at),
                entry.optString("reason").takeIf { it.isNotBlank() && !entry.isNull("reason") }).joinToString(" · ")
            else stringResource(R.string.enterprise_no_follow_up)
        }
        else -> null
    }?.takeIf(String::isNotBlank)
    val kind = when (event.kind) {
        "note" -> stringResource(R.string.enterprise_event_note)
        "stage" -> stringResource(R.string.enterprise_stage)
        "dial" -> stringResource(R.string.enterprise_event_dial)
        "whatsapp" -> stringResource(R.string.enterprise_event_whatsapp)
        "chat" -> stringResource(R.string.enterprise_event_chat)
        "enquiry" -> stringResource(R.string.enterprise_event_enquiry)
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
            OutlinedTextField(reason, { reason = it.take(500) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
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
    val requests by Enterprise.sheetRequests.collectAsStateWithLifecycle()
    var hidden by remember(requests) { mutableStateOf(emptySet<Long>()) }
    val pending by produceState<QueuedCall?>(null, store, hidden) {
        store.revisions.collect { value = withContext(Dispatchers.IO) { runCatching { store.pendingSheet(hidden) }.getOrNull() } }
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
    var budget by rememberSaveable { mutableStateOf("") }
    var configuration by rememberSaveable { mutableStateOf("") }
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
            budget = budget.trim().takeIf(String::isNotEmpty),
            configuration = configuration.trim().takeIf(String::isNotEmpty),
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
                    ChoiceChip(answered, { answered = true }, { Text(stringResource(R.string.enterprise_yes)) }, enabled = call.crmCallId == null)
                    ChoiceChip(!answered, { answered = false }, { Text(stringResource(R.string.enterprise_no)) }, enabled = call.crmCallId == null)
                }
                Text(stringResource(R.string.enterprise_stage), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    stages(settings).filter { it.id != "new" }.forEach { option ->
                        ChoiceChip(stage == option.id, { stage = if (stage == option.id) null else option.id }, { Text(option.label) })
                    }
                }
                if (stage == "lost") OutlinedTextField(lostReason, { lostReason = it.take(500) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                    label = { Text(stringResource(R.string.enterprise_lost_reason)) })
                OutlinedTextField(budget, { budget = it.take(120) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, singleLine = true,
                    label = { Text(stringResource(needLabels(settings).budget)) })
                OutlinedTextField(configuration, { configuration = it.take(120) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, singleLine = true,
                    label = { Text(stringResource(needLabels(settings).configurationHint)) })
                Text(stringResource(if (stage == "visit_booked" && settings?.agency != true) R.string.enterprise_site_visit_time else R.string.enterprise_follow_up),
                    style = MaterialTheme.typography.labelLarge)
                FollowUpChooser(enabled = true, allowClear = followUpSet, selected = followUpAt) { at ->
                    followUpSet = at != null
                    followUpAt = at
                }
                OutlinedTextField(note, { note = it.take(2000) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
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
