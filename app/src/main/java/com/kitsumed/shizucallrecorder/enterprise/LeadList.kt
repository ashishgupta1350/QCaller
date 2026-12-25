package com.kitsumed.shizucallrecorder.enterprise

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.EditCalendar
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.Facebook
import androidx.compose.material.icons.outlined.PhoneDisabled
import androidx.compose.material.icons.outlined.Whatsapp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.phone.PhoneTone
import com.kitsumed.shizucallrecorder.phone.displayPhoneNumber
import com.kitsumed.shizucallrecorder.phone.phoneRegion
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.delay

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

internal enum class LeadSort(val label: Int) {
    Newest(R.string.enterprise_sort_newest),
    NotContacted(R.string.enterprise_sort_not_contacted),
    LongestWait(R.string.enterprise_sort_longest_wait),
    Name(R.string.enterprise_sort_name)
}

/** Whose follow-ups to show: everyone's, or only of people called lately. */
internal enum class CalledWithin(val label: Int) {
    All(R.string.enterprise_called_all),
    Today(R.string.enterprise_called_today),
    Yesterday(R.string.enterprise_called_yesterday),
    Week(R.string.enterprise_called_week)
}

/** When someone is to be called back, the most pressing first. */
internal enum class FollowUpGroup(val label: Int) {
    Overdue(R.string.enterprise_due_overdue),
    Today(R.string.enterprise_due_today),
    Later(R.string.enterprise_due_later),
    NoDate(R.string.enterprise_due_none)
}

/** The rules behind the lead cards, apart from the screens so they can be tested. */
internal object LeadList {
    /** The last call, or the last time its WhatsApp chat was opened from here. Null when never contacted. */
    fun contactedAt(lead: CrmLead): Long? = listOfNotNull(lead.lastCallAt, lead.lastWhatsAppAt).maxOrNull()

    fun sorted(leads: List<CrmLead>, sort: LeadSort): List<CrmLead> = when (sort) {
        LeadSort.Newest -> leads.sortedByDescending { it.createdAt ?: 0 }
        LeadSort.NotContacted -> sorted(leads.filter { contactedAt(it) == null && isOpen(it) }, LeadSort.Newest)
        LeadSort.LongestWait -> leads.filter(::isOpen).sortedBy { contactedAt(it) ?: it.createdAt ?: Long.MAX_VALUE }
        LeadSort.Name -> leads.sortedBy { it.name.lowercase() }
    }

    /**
     * Open leads that were called, or have a follow-up set, in the order to call them back: by follow-up time,
     * then the ones without a time, the latest call first. Groups without leads are left out. Days start at midnight on this phone.
     */
    fun followUps(leads: List<CrmLead>, within: CalledWithin, now: Long, zone: ZoneId = ZoneId.systemDefault()): Map<FollowUpGroup, List<CrmLead>> {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        fun start(daysAgo: Long) = today.minusDays(daysAgo).atStartOfDay(zone).toInstant().toEpochMilli()
        val called = when (within) {
            CalledWithin.All -> null
            CalledWithin.Today -> start(0) until Long.MAX_VALUE
            CalledWithin.Yesterday -> start(1) until start(0)
            CalledWithin.Week -> start(6) until Long.MAX_VALUE
        }
        val tomorrow = start(-1)
        return leads.filter { lead ->
            isOpen(lead) && if (called == null) lead.lastCallAt != null || lead.nextCallAt != null else lead.lastCallAt?.let { it in called } == true
        }.sortedWith(compareBy<CrmLead> { it.nextCallAt ?: Long.MAX_VALUE }.thenByDescending { it.lastCallAt }).groupBy { lead ->
            val at = lead.nextCallAt
            when {
                at == null -> FollowUpGroup.NoDate
                at < now -> FollowUpGroup.Overdue
                at < tomorrow -> FollowUpGroup.Today
                else -> FollowUpGroup.Later
            }
        }
    }

    /** Leads with [query] in the name or project, or at least four of its digits in the number. */
    fun matching(leads: List<CrmLead>, query: String): List<CrmLead> {
        if (query.isEmpty()) return leads
        val digits = query.filter(Char::isDigit)
        return leads.filter { lead ->
            lead.name.contains(query, ignoreCase = true) || lead.projectName?.contains(query, ignoreCase = true) == true ||
                (digits.length >= 4 && lead.phone?.contains(digits) == true)
        }
    }

    fun latest(leads: List<CrmLead>): List<CrmLead> = sorted(leads.filter { it.createdAt != null }, LeadSort.Newest).take(5)

    /** Green within the hour, blue within a day, plum after that. */
    fun tone(createdAt: Long?, now: Long): PhoneTone = when {
        createdAt == null || now - createdAt >= DAY -> PhoneTone.Plum
        now - createdAt >= HOUR -> PhoneTone.Blue
        else -> PhoneTone.Jade
    }

    /** The largest whole unit since [at]: its text and amount. A null amount means less than a minute. */
    fun age(at: Long, now: Long): Pair<Int, Long?> {
        val passed = now - at
        return when {
            passed < MINUTE -> R.string.enterprise_age_now to null
            passed < HOUR -> R.string.enterprise_age_minutes to passed / MINUTE
            passed < DAY -> R.string.enterprise_age_hours to passed / HOUR
            else -> R.string.enterprise_age_days to passed / DAY
        }
    }

    private fun isOpen(lead: CrmLead) = lead.stage != "booked" && lead.stage != "lost"
}

/** The text put into WhatsApp's message box. It is never sent by QCaller. */
internal object LeadMessage {
    const val NAME = "{name}"
    private const val ENABLED = "enabled"
    private const val TEXT = "text"

    private fun preferences(context: Context) = context.getSharedPreferences("enterprise_whatsapp_message", Context.MODE_PRIVATE)

    fun enabled(context: Context) = preferences(context).getBoolean(ENABLED, true)

    fun setEnabled(context: Context, value: Boolean) = preferences(context).edit { putBoolean(ENABLED, value) }

    fun default(context: Context, account: EnterpriseAccount): String {
        val me = account.userName.trim().substringBefore(' ')
        val company = account.settings?.companyName?.takeIf(String::isNotBlank)
        return if (me.isEmpty() || company == null) context.getString(R.string.enterprise_message_default_plain)
        else context.getString(R.string.enterprise_message_default, me, company)
    }

    fun text(context: Context, account: EnterpriseAccount): String =
        preferences(context).getString(TEXT, null) ?: default(context, account)

    /** Null goes back to the default message. */
    fun setText(context: Context, value: String?) = preferences(context).edit { if (value == null) remove(TEXT) else putString(TEXT, value) }

    fun forLead(context: Context, account: EnterpriseAccount, name: String): String? =
        if (enabled(context)) fill(text(context, account), name).takeIf(String::isNotBlank) else null

    /** Puts the first name into [template]. "Hi {name}," becomes "Hi," when the lead has no real name. */
    fun fill(template: String, name: String): String {
        val first = name.trim().substringBefore(' ')
            .takeIf { it.length > 1 && it.first().isLetter() && it.none { char -> char in "_@#/" } && name.none(Char::isDigit) && !name.startsWith("Unknown", ignoreCase = true) }
        return if (first == null) template.replace(" $NAME", "").replace(NAME, "").trim()
        else template.replace(NAME, first.replaceFirstChar(Char::uppercaseChar)).trim()
    }
}

/** The full number, for everyone (the masked one only if an older CRM sends no number). */
internal fun CrmLead.shownPhone(context: Context): String? =
    phone?.let { displayPhoneNumber(it.removePrefix("+91"), phoneRegion(context)) } ?: phoneMasked

/** The time, updated every minute while the screen is visible, so "2m" doesn't go stale. */
@Composable
internal fun rememberMinute(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                delay(MINUTE)
            }
        }
    }
    return now
}

@Composable
private fun shortAge(at: Long, now: Long): String {
    val (text, amount) = LeadList.age(at, now)
    return if (amount == null) stringResource(text) else stringResource(text, amount)
}

/** "2 minutes ago", for screen readers. */
private fun spokenAge(at: Long, now: Long): String =
    DateUtils.getRelativeTimeSpanString(at, maxOf(at, now), DateUtils.MINUTE_IN_MILLIS).toString()

/**
 * One lead: who it is and when it came in, then the last contact and two large buttons.
 * Only the buttons call or message; a tap anywhere else opens the lead.
 */
@Composable
internal fun LeadRowCard(
    lead: CrmLead,
    now: Long,
    busy: Boolean,
    onCall: () -> Unit,
    onWhatsApp: (() -> Unit)?,
    onOpen: () -> Unit,
    tag: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val tone = LeadList.tone(lead.createdAt, now)
    Surface(onClick = onOpen, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = tone.tint.copy(alpha = 0.32f).compositeOver(colors.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                LeadAvatar(lead.name, tone = tone)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(lead.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    lead.shownPhone(context)?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1)
                    }
                    FormTag(lead.formName)
                }
                lead.createdAt?.let { at ->
                    val spoken = stringResource(R.string.enterprise_came_in, spokenAge(at, now))
                    Surface(shape = CircleShape, color = tone.tint, contentColor = tone.ink) {
                        Text(shortAge(at, now), Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                            .clearAndSetSemantics { contentDescription = spoken }, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        LastContact(lead, now)
                        SourceIcon(lead.source)
                    }
                    tag?.invoke()
                }
                if (onWhatsApp != null) RoundAction(Icons.Outlined.Whatsapp, stringResource(R.string.enterprise_whatsapp_contact, lead.name),
                    busy = false, enabled = !busy, container = PhoneTone.Jade.tint, content = PhoneTone.Jade.ink, onClick = onWhatsApp)
                RoundAction(Icons.Default.Call, stringResource(R.string.phone_call_contact, lead.name),
                    busy = busy, enabled = !busy, container = PhoneTone.Jade.ink, content = PhoneTone.Jade.tint, onClick = onCall)
            }
            footer?.invoke()
        }
    }
}

/** A small tag naming the Meta lead form the lead came from, so app and marketing leads are told apart at a glance. */
@Composable
internal fun FormTag(formName: String?) {
    val tag = EnterpriseRules.formTag(formName) ?: return
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Text(tag, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

/** When to call back and why, across the whole card so it's easy to hit. A tap changes the time. */
@Composable
internal fun FollowUpBar(lead: CrmLead, group: FollowUpGroup, time: String?, enabled: Boolean, onClick: () -> Unit) {
    val tone = when (group) {
        FollowUpGroup.Overdue -> PhoneTone.Rose
        FollowUpGroup.Today -> PhoneTone.Clay
        FollowUpGroup.Later -> PhoneTone.Blue
        FollowUpGroup.NoDate -> null
    }
    Surface(onClick, Modifier.fillMaxWidth(), enabled = enabled, shape = MaterialTheme.shapes.large,
        color = tone?.tint ?: MaterialTheme.colorScheme.surfaceVariant, contentColor = tone?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(if (time == null) Icons.Outlined.EditCalendar else Icons.Outlined.Event, null, Modifier.size(20.dp))
            Column {
                Text(time ?: stringResource(R.string.enterprise_set_follow_up), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                if (time != null) lead.nextCallReason?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun RoundAction(icon: ImageVector, description: String, busy: Boolean, enabled: Boolean, container: Color, content: Color, onClick: () -> Unit) {
    FilledIconButton(onClick, Modifier.size(52.dp), enabled = enabled, shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = container, contentColor = content)) {
        if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) else Icon(icon, description, Modifier.size(24.dp))
    }
}

@Composable
private fun LastContact(lead: CrmLead, now: Long) {
    val contacted = LeadList.contactedAt(lead)
    val icon = when (contacted) {
        null -> Icons.Outlined.PhoneDisabled
        lead.lastCallAt -> Icons.Outlined.Call
        else -> Icons.Outlined.Whatsapp
    }
    val ink = if (contacted == null) PhoneTone.Rose.ink else MaterialTheme.colorScheme.onSurfaceVariant
    val spoken = when (contacted) {
        null -> stringResource(R.string.enterprise_never_contacted)
        lead.lastCallAt -> stringResource(R.string.enterprise_last_called, spokenAge(contacted, now))
        else -> stringResource(R.string.enterprise_last_whatsapp, spokenAge(contacted, now))
    }
    Row(Modifier.clearAndSetSemantics { contentDescription = spoken }, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, Modifier.size(18.dp), tint = ink)
        Text(if (contacted == null) stringResource(R.string.enterprise_never) else shortAge(contacted, now),
            style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
    }
}

/** Where the lead came from: an icon for the three apps, words for anything else. */
@Composable
private fun SourceIcon(source: String?) {
    if (source == null) return
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val painter = when {
        source.contains("instagram", ignoreCase = true) -> painterResource(R.drawable.ic_instagram)
        source.contains("facebook", ignoreCase = true) -> rememberVectorPainter(Icons.Outlined.Facebook)
        source.contains("whatsapp", ignoreCase = true) -> rememberVectorPainter(Icons.Outlined.Whatsapp)
        else -> null
    }
    if (painter != null) Icon(painter, source, Modifier.size(18.dp), tint = ink)
    else Text(source, style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** The five newest leads as one slim line. */
@Composable
internal fun LatestLeads(leads: List<CrmLead>, now: Long, onOpen: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        leads.forEach { lead ->
            val tone = LeadList.tone(lead.createdAt, now)
            Surface(onClick = { onOpen(lead.id) }, shape = CircleShape, color = tone.tint, contentColor = tone.ink) {
                Row(Modifier.heightIn(min = 36.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(lead.name.trim().substringBefore(' ').take(14), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    lead.createdAt?.let { Text(shortAge(it, now), style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                }
            }
        }
    }
}

@Composable
internal fun <T> ChoiceChips(options: List<T>, selected: T, label: (T) -> Int, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option -> ChoiceChip(option == selected, { onSelect(option) }, { Text(stringResource(label(option)), maxLines = 1) }) }
    }
}
