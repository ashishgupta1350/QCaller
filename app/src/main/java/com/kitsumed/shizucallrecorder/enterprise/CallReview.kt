package com.kitsumed.shizucallrecorder.enterprise

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.phone.displayPhoneNumber
import com.kitsumed.shizucallrecorder.phone.phoneRegion
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * After calls with leads: one list instead of a card per call. It opens by itself when an answered lead call ends,
 * from the after-call notification, and from "Review calls" on the Leads tab. One back press closes it, and closing
 * never skips or drops a call: the call still reaches the CRM, and its details can be added later from the same list.
 */
@Composable
internal fun EnterpriseAfterCall() {
    val context = LocalContext.current
    val session = remember(context) { EnterpriseSession.get(context) }
    val account by session.account.collectAsStateWithLifecycle()
    val current = account ?: return
    val store = remember(context) { EnterpriseStore.get(context) }
    val prefs = remember(context) { context.getSharedPreferences("call_review", Context.MODE_PRIVATE) }
    val requests by Enterprise.sheetRequests.collectAsStateWithLifecycle()
    val reviews by Enterprise.reviewRequests.collectAsStateWithLifecycle()
    var seenRequests by rememberSaveable { mutableStateOf(requests) }
    var seenReviews by rememberSaveable { mutableStateOf(reviews) }
    var open by rememberSaveable { mutableStateOf(false) }
    val pending by produceState(emptyList<QueuedCall>(), store) {
        store.revisions.collect { value = withContext(Dispatchers.IO) { runCatching { store.pendingSheets() }.getOrDefault(emptyList()) } }
    }
    val newest = pending.maxOfOrNull { it.rowId } ?: 0L

    LaunchedEffect(requests, reviews) {
        if (requests != seenRequests || reviews != seenReviews) open = true
        seenRequests = requests
        seenReviews = reviews
    }
    // A lead call that hasn't been shown yet opens the list by itself, once.
    LaunchedEffect(newest) { if (newest > prefs.getLong(CLOSED_UP_TO, 0)) open = true }

    if (open) CallReviewDialog(current.settings, pending, store) {
        open = false
        prefs.edit { putLong(CLOSED_UP_TO, maxOf(newest, prefs.getLong(CLOSED_UP_TO, 0))) }
    }
}

private const val CLOSED_UP_TO = "closed_up_to"
private val REVIEW_WINDOW_MILLIS = TimeUnit.DAYS.toMillis(7)

@Composable
private fun CallReviewDialog(settings: EnterpriseSettings?, pending: List<QueuedCall>, store: EnterpriseStore, onClose: () -> Unit) {
    val context = LocalContext.current
    val viewModel: EnterpriseViewModel = viewModel()
    val recent by produceState(emptyList<QueuedCall>(), store) {
        store.revisions.collect {
            value = withContext(Dispatchers.IO) {
                runCatching { store.recentLeadCalls(System.currentTimeMillis() - REVIEW_WINDOW_MILLIS) }.getOrDefault(emptyList())
            }
        }
    }
    // Names, full numbers and form tags from the CRM; without a connection the list still works from the phone's copy.
    val leads by produceState(emptyMap<String, CrmLead>()) {
        value = try {
            viewModel.allLeads().associateBy { it.id }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
    }
    val pendingIds = pending.map { it.rowId }.toSet()
    val earlier = recent.filter { it.rowId !in pendingIds }
    var expanded by rememberSaveable { mutableStateOf<Long?>(pending.singleOrNull()?.rowId) }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (pending.isEmpty()) stringResource(R.string.enterprise_review_calls)
                        else stringResource(R.string.enterprise_calls_to_review, pending.size),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold
                    )
                    TextButton(onClick = onClose) { Text(stringResource(R.string.enterprise_review_done)) }
                }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (pending.isEmpty() && earlier.isEmpty()) item {
                        Text(stringResource(R.string.enterprise_review_empty), Modifier.padding(20.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(pending, key = { it.rowId }) { call ->
                        ReviewRow(call, leads[call.targetLead], store, settings, expanded == call.rowId) {
                            expanded = if (expanded == call.rowId) null else call.rowId
                        }
                    }
                    if (earlier.isNotEmpty()) item {
                        Text(stringResource(R.string.enterprise_review_earlier), Modifier.padding(start = 20.dp, top = 20.dp, bottom = 4.dp),
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(earlier, key = { it.rowId }) { call ->
                        ReviewRow(call, leads[call.targetLead], store, settings, expanded == call.rowId) {
                            expanded = if (expanded == call.rowId) null else call.rowId
                        }
                    }
                }
            }
        }
    }
}

/** One call: who, the full number, the form tag and how it went. A tap opens its card in place. */
@Composable
private fun ReviewRow(call: QueuedCall, lead: CrmLead?, store: EnterpriseStore, settings: EnterpriseSettings?, expanded: Boolean, onToggle: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val number = remember(call.key, lead) { reviewNumber(context, lead, store, call.key) }
    Column {
        Surface(onClick = onToggle, modifier = Modifier.fillMaxWidth(), color = if (expanded) colors.surfaceContainer else colors.surface) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(lead?.name ?: call.label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(DateUtils.getRelativeTimeSpanString(call.endedAt, maxOf(call.endedAt, System.currentTimeMillis()),
                        DateUtils.MINUTE_IN_MILLIS).toString(), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                number?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FormTag(lead?.formName)
                    Text(callSummary(context, call, settings), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (expanded) ReviewCard(call, lead, settings, onSaved = onToggle)
        HorizontalDivider()
    }
}

private fun reviewNumber(context: Context, lead: CrmLead?, store: EnterpriseStore, key: String): String? {
    val raw = lead?.phone ?: runCatching { store.lead(key)?.masked }.getOrNull() ?: return null
    // The phone's copy may still hold an old masked number until the next sync.
    return if ('X' in raw) raw else displayPhoneNumber(raw.removePrefix("+91"), phoneRegion(context))
}

/** "Outgoing · 4m 12s · Interested", or why there's nothing to add. */
private fun callSummary(context: Context, call: QueuedCall, settings: EnterpriseSettings?): String {
    val parts = mutableListOf(context.getString(if (call.direction == "in") R.string.enterprise_review_incoming else R.string.enterprise_review_outgoing))
    if (call.answered) parts += DateUtils.formatElapsedTime(call.durationSec) else parts += context.getString(R.string.enterprise_review_not_answered)
    when {
        call.sheet -> parts += context.getString(R.string.enterprise_review_add_details)
        call.stage != null -> stages(settings).firstOrNull { it.id == call.stage }?.let { parts += it.label }
    }
    return parts.joinToString(" · ")
}

/** The details of one call, filled in from what was saved before. Save sends them to the CRM. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewCard(call: QueuedCall, lead: CrmLead?, settings: EnterpriseSettings?, onSaved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var answered by rememberSaveable(call.rowId) { mutableStateOf(call.answered) }
    var stage by rememberSaveable(call.rowId) { mutableStateOf(call.stage) }
    var lostReason by rememberSaveable(call.rowId) { mutableStateOf(call.lostReason.orEmpty()) }
    var budget by rememberSaveable(call.rowId) { mutableStateOf(call.budget ?: lead?.budget.orEmpty()) }
    var configuration by rememberSaveable(call.rowId) { mutableStateOf(call.configuration ?: lead?.configuration.orEmpty()) }
    var followUpSet by rememberSaveable(call.rowId) { mutableStateOf(false) }
    var followUpAt by rememberSaveable(call.rowId) { mutableStateOf(call.followUpAt) }
    var note by rememberSaveable(call.rowId) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val labels = needLabels(settings)

    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
            label = { Text(stringResource(labels.budget)) })
        OutlinedTextField(configuration, { configuration = it.take(120) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, singleLine = true,
            label = { Text(stringResource(labels.configurationHint)) })
        Text(stringResource(if (stage == "visit_booked" && settings?.agency != true) R.string.enterprise_site_visit_time else R.string.enterprise_follow_up),
            style = MaterialTheme.typography.labelLarge)
        FollowUpChooser(enabled = true, allowClear = followUpSet, selected = followUpAt) { at ->
            followUpSet = at != null
            followUpAt = at
        }
        OutlinedTextField(note, { note = it.take(2000) }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
            label = { Text(stringResource(R.string.enterprise_note)) })
        Button(
            onClick = {
                busy = true
                scope.launch {
                    try {
                        Enterprise.answerSheet(context, call, AfterCallAnswer(
                            sendToCrm = null, answered = answered, stage = stage,
                            lostReason = lostReason.trim().takeIf { stage == "lost" && it.isNotEmpty() },
                            budget = budget.trim().takeIf(String::isNotEmpty),
                            configuration = configuration.trim().takeIf(String::isNotEmpty),
                            followUpSet = followUpSet, followUpAt = followUpAt, note = note
                        ))
                        onSaved()
                    } finally {
                        busy = false
                    }
                }
            },
            enabled = !busy && (stage != "lost" || lostReason.isNotBlank()),
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        ) { Text(stringResource(R.string.enterprise_save)) }
    }
}
