package com.kitsumed.shizucallrecorder.enterprise

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsumed.shizucallrecorder.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Checked for contrast and colour blindness on light and dark cards. */
private val chartBlue = Color(0xFF378ADD)
private val chartOrange = Color(0xFFD85A30)

/** The CRM home screen's numbers. */
internal data class LeadStats(
    val newToday: Int,
    val open: Int,
    val notCalled: Int,
    val firstCallMinutes: Double?,
    val arrivals: List<Arrival>,
    val pipeline: Map<String, Int>,
    val calls: List<CallDay>
) {
    data class Arrival(val at: Long, val source: String, val ad: String?)
    data class CallDay(val day: Long, val made: Int, val connected: Int)
    data class Slot(val start: Long, val count: Int)

    /** Leads per clock hour, the last [hours] of them, ending with the current one. */
    fun byHour(source: String?, now: Long, zone: ZoneId, hours: Int = 24): List<Slot> {
        val last = Instant.ofEpochMilli(now).atZone(zone).truncatedTo(ChronoUnit.HOURS)
        return slots(source, (hours - 1L downTo -1L).map { last.minusHours(it).toInstant().toEpochMilli() })
    }

    /** Leads per calendar day, the last [days] of them, ending today. */
    fun byDay(source: String?, now: Long, zone: ZoneId, days: Int = 14): List<Slot> {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return slots(source, (days - 1L downTo -1L).map { today.minusDays(it).atStartOfDay(zone).toInstant().toEpochMilli() })
    }

    private fun slots(source: String?, edges: List<Long>) = edges.zipWithNext { from, until ->
        Slot(from, arrivals.count { it.at in from until until && (source == null || it.source == source) })
    }

    fun sources(): List<Pair<String, Int>> = ranked(arrivals.map(Arrival::source))

    /** Leads per ad, by the ad's own name. The key is null for leads without one. */
    fun ads(source: String?): List<Pair<String?, Int>> =
        ranked(arrivals.filter { source == null || it.source == source }.map { it.ad?.substringAfterLast(" / ") }).take(6)

    private fun <T> ranked(values: List<T>) = values.groupingBy { it }.eachCount().toList().sortedByDescending { it.second }

    companion object {
        private val platform = Regex("^Meta ad \\((.+)\\)$")

        /** "Meta ad (Instagram)" is shown as "Instagram". */
        fun sourceName(source: String) = platform.matchEntire(source)?.groupValues?.get(1) ?: source

        fun parse(json: JSONObject): LeadStats {
            val charts = json.getJSONObject("charts")
            return LeadStats(
                newToday = json.optInt("new_leads"),
                open = charts.optInt("open"),
                notCalled = charts.optInt("not_called"),
                firstCallMinutes = if (charts.isNull("first_call_minutes")) null else charts.optDouble("first_call_minutes"),
                arrivals = charts.optJSONArray("arrivals").objects().map {
                    Arrival(it.optLong("at"), sourceName(it.optString("source")), it.text("ad"))
                },
                pipeline = json.optJSONArray("pipeline").objects().associate { it.optString("stage") to it.optInt("n") },
                calls = charts.optJSONArray("calls").objects().map { CallDay(it.optLong("day"), it.optInt("made"), it.optInt("connected")) }
            )
        }
    }
}

/** Lead charts at the top of Statistics. Shows nothing while the phone isn't paired with a CRM. */
@Composable
internal fun LeadStatistics() {
    val context = LocalContext.current
    val account = remember(context) { EnterpriseSession.get(context).account }.collectAsStateWithLifecycle().value ?: return
    var stats by remember(account.server, account.userName) { mutableStateOf<LeadStats?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh += 1 }
    LaunchedEffect(account.server, account.userName, refresh) {
        try {
            stats = (EnterpriseApi.paired(context) ?: throw EnterpriseApi.Unpaired()).leadStats()
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = enterpriseErrorText(context, failure)
        }
    }
    val now = rememberMinute()
    val zone = remember(now) { ZoneId.systemDefault() }
    var source by rememberSaveable { mutableStateOf<String?>(null) }
    var daily by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.enterprise_stats_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val data = stats
        if (data == null) {
            if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        val yesterday = remember(data, now) { data.byDay(null, now, zone, 2).first().count }
        val today = data.calls.lastOrNull()
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile(R.string.enterprise_stats_new_today, "${data.newToday}", stringResource(R.string.enterprise_stats_yesterday, yesterday), Modifier.weight(1f))
            Tile(R.string.enterprise_stats_not_called, "${data.notCalled}", stringResource(R.string.enterprise_stats_of_open, data.open), Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile(R.string.enterprise_stats_calls_today, "${today?.made ?: 0}",
                stringResource(R.string.enterprise_stats_connected, today?.connected ?: 0), Modifier.weight(1f))
            Tile(R.string.enterprise_stats_first_call, data.firstCallMinutes?.let(::shortDuration) ?: "–",
                stringResource(if (data.firstCallMinutes == null) R.string.enterprise_stats_no_calls else R.string.enterprise_stats_typical), Modifier.weight(1f))
        }
        val shownSource = source?.takeIf { chosen -> data.arrivals.any { it.source == chosen } }
        LeadCard(stringResource(R.string.enterprise_stats_arrivals)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(!daily, { daily = false }, { Text(stringResource(R.string.enterprise_stats_hours)) })
                ChoiceChip(daily, { daily = true }, { Text(stringResource(R.string.enterprise_stats_days)) })
            }
            val slots = remember(data, shownSource, daily, now) {
                if (daily) data.byDay(shownSource, now, zone) else data.byHour(shownSource, now, zone)
            }
            val hour = remember(context) {
                DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h a", Locale.getDefault())
            }
            val day = remember { DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()) }
            fun label(at: Long) = Instant.ofEpochMilli(at).atZone(zone).format(if (daily) day else hour)
            val spoken = slots.map { pluralStringResource(R.plurals.enterprise_stats_leads, it.count, label(it.start), it.count) }
            BarPlot(slots.map { listOf(it.count) }, listOf(chartBlue), slots.map { label(it.start) }, spoken, if (daily) 4 else 6)
        }
        LeadCard(stringResource(R.string.enterprise_stats_sources)) {
            data.sources().forEach { (name, count) ->
                RankBar(name, count, data.arrivals.size, selected = shownSource == name, dimmed = shownSource != null && shownSource != name) {
                    source = if (shownSource == name) null else name
                }
            }
            Caption(R.string.enterprise_stats_last_days)
        }
        LeadCard(stringResource(R.string.enterprise_stats_ads)) {
            val ads = data.ads(shownSource)
            val none = stringResource(R.string.enterprise_stats_no_ad)
            ads.forEach { (name, count) -> RankBar(name ?: none, count, ads.sumOf { it.second }) }
            Caption(R.string.enterprise_stats_last_days)
        }
        LeadCard(stringResource(R.string.enterprise_stats_pipeline)) {
            val total = data.pipeline.values.sum()
            val stages = account.settings?.stages?.map { it.id to it.label } ?: data.pipeline.keys.map { it to it }
            stages.forEach { (id, label) -> RankBar(label, data.pipeline[id] ?: 0, total) }
        }
        LeadCard(stringResource(R.string.enterprise_stats_calls)) {
            if (data.calls.all { it.made == 0 }) Text(stringResource(R.string.enterprise_stats_no_calls_yet), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Key(chartBlue, R.string.enterprise_stats_made)
                    Key(chartOrange, R.string.enterprise_stats_connected_label)
                }
                val weekday = remember { DateTimeFormatter.ofPattern("EEE", Locale.getDefault()) }
                val labels = data.calls.map { Instant.ofEpochMilli(it.day).atZone(zone).format(weekday) }
                BarPlot(data.calls.map { listOf(it.made, it.connected) }, listOf(chartBlue, chartOrange), labels,
                    data.calls.mapIndexed { i, it -> stringResource(R.string.enterprise_stats_calls_detail, labels[i], it.made, it.connected) }, 1)
            }
        }
        HorizontalDivider()
    }
}

/** "8m", "3h" or "2d", from minutes. */
internal fun shortDuration(minutes: Double): String = when {
    minutes < 60 -> "${minutes.roundToLong().coerceAtLeast(1)}m"
    minutes < 48 * 60 -> "${(minutes / 60).roundToLong()}h"
    else -> "${(minutes / 1440).roundToLong()}d"
}

@Composable
private fun Tile(label: Int, value: String, detail: String, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Caption(text: Int) =
    Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Key(color: Color, label: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(Modifier.size(10.dp), shape = CircleShape, color = color) {}
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * Vertical bars from zero. A tap, or a finger drawn across, picks the nearest group and says its numbers below;
 * until then the highest group is described.
 */
@Composable
private fun BarPlot(groups: List<List<Int>>, colors: List<Color>, labels: List<String>, details: List<String>, labelEvery: Int) {
    val max = groups.maxOf { it.max() }.coerceAtLeast(1)
    var picked by remember(groups) { mutableStateOf<Int?>(null) }
    val described = picked ?: groups.indices.maxBy { groups[it].first() }
    Column(Modifier.clearAndSetSemantics { contentDescription = details.filterIndexed { i, _ -> groups[i].any { it > 0 } }.joinToString() },
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().height(140.dp).pointerInput(groups) {
            detectTapGestures { picked = (it.x / size.width * groups.size).toInt().coerceIn(groups.indices) }
        }.pointerInput(groups) {
            detectHorizontalDragGestures { change, _ -> picked = (change.position.x / size.width * groups.size).toInt().coerceIn(groups.indices) }
        }, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            groups.forEachIndexed { index, values ->
                Row(Modifier.weight(1f).fillMaxHeight(), verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
                    values.forEachIndexed { series, value ->
                        Box(Modifier.weight(1f, fill = false).widthIn(max = 24.dp).fillMaxWidth().fillMaxHeight(value / max.toFloat())
                            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))) {
                            if (value > 0) Surface(Modifier.fillMaxWidth().fillMaxHeight(),
                                color = colors[series].copy(alpha = if (picked == null || picked == index) 1f else 0.45f)) {}
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth()) {
            labels.chunked(labelEvery).forEach { part ->
                Text(part.first(), Modifier.weight(part.size.toFloat()), style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    textAlign = if (labelEvery == 1) TextAlign.Center else TextAlign.Start, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(details[described], style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

/** A name, its count and a thin bar for its share of [total]. */
@Composable
private fun RankBar(name: String, count: Int, total: Int, selected: Boolean = false, dimmed: Boolean = false, onClick: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
        .then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick).semantics { this.selected = selected }.heightIn(min = 48.dp))
        .padding(vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else null)
            Text("$count", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant)) {
            if (count > 0 && total > 0) Box(Modifier.fillMaxWidth(count / total.toFloat()).fillMaxHeight().clip(CircleShape)
                .background(chartBlue.copy(alpha = if (dimmed) 0.35f else 1f)))
        }
    }
}
