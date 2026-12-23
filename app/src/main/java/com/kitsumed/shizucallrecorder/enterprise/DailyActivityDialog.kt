package com.kitsumed.shizucallrecorder.enterprise

import android.app.DatePickerDialog
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kitsumed.shizucallrecorder.R
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal data class DailyCall(
    val id: String, val lead: String?, val direction: String, val startedAt: Long, val duration: Long, val answered: Boolean
)

internal data class DailyActivity(
    val calls: Int, val incoming: Int, val outgoing: Int, val connected: Int, val talkSeconds: Long, val visits: Int,
    val details: List<DailyCall>, val review: String?
) {
    companion object {
        fun parse(data: JSONObject): DailyActivity {
            val stats = data.getJSONObject("stats")
            val calls = data.getJSONArray("calls")
            return DailyActivity(
                stats.optInt("calls"), stats.optInt("incoming"), stats.optInt("outgoing"), stats.optInt("connected"),
                stats.optLong("talk_sec"), stats.optInt("visits_booked"),
                List(calls.length()) { index ->
                    val call = calls.getJSONObject(index)
                    DailyCall(call.getString("id"), call.optString("lead_name").takeUnless { call.isNull("lead_name") || it.isBlank() },
                        call.optString("direction"), call.optLong("started_at"), call.optLong("duration_sec"), call.optInt("answered") != 0)
                },
                data.optJSONObject("review")?.optString("headline")?.takeIf(String::isNotBlank),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DailyActivityDialog(viewModel: EnterpriseViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    val today = LocalDate.now(ZoneId.of("Asia/Kolkata"))
    var day by rememberSaveable { mutableStateOf(today.toString()) }
    var refresh by remember { mutableIntStateOf(0) }
    var activity by remember(day) { mutableStateOf<DailyActivity?>(null) }
    var error by remember(day) { mutableStateOf<String?>(null) }
    LaunchedEffect(day, refresh) {
        error = null
        try { activity = viewModel.dailyActivity(day) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = enterpriseErrorText(context, failure) }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 600.dp).fillMaxWidth().fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.enterprise_daily_activity), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, stringResource(R.string.general_close)) }
                }
                LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        val date = LocalDate.parse(day)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = {
                                DatePickerDialog(context, { _, year, month, dayOfMonth ->
                                    day = LocalDate.of(year, month + 1, dayOfMonth).toString()
                                }, date.year, date.monthValue - 1, date.dayOfMonth).apply {
                                    datePicker.maxDate = System.currentTimeMillis()
                                }.show()
                            }) { Text(date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))) }
                            TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.enterprise_activity_refresh)) }
                        }
                    }
                    val report = activity
                    if (error != null) item { Text(error.orEmpty(), color = MaterialTheme.colorScheme.error) }
                    if (report == null) {
                        if (error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    } else {
                        item {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                ActivityNumber(R.string.enterprise_activity_total, report.calls.toString())
                                ActivityNumber(R.string.enterprise_activity_outgoing, report.outgoing.toString())
                                ActivityNumber(R.string.enterprise_activity_incoming, report.incoming.toString())
                                ActivityNumber(R.string.enterprise_activity_connected, report.connected.toString())
                                ActivityNumber(R.string.enterprise_activity_talk_time, DateUtils.formatElapsedTime(report.talkSeconds))
                                ActivityNumber(R.string.enterprise_activity_visits, report.visits.toString())
                            }
                        }
                        report.review?.let { headline ->
                            item {
                                Text(stringResource(R.string.enterprise_activity_ai), style = MaterialTheme.typography.titleMedium)
                                Text(headline)
                            }
                        }
                        if (report.details.isEmpty()) item { Text(stringResource(R.string.enterprise_activity_empty)) }
                        if (report.details.size < report.calls) item {
                            Text(stringResource(R.string.enterprise_activity_recent_only, report.details.size))
                        }
                        items(report.details, key = DailyCall::id) { call ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                HorizontalDivider()
                                Text(call.lead ?: stringResource(R.string.enterprise_activity_unknown), style = MaterialTheme.typography.titleSmall)
                                val direction = stringResource(if (call.direction == "in") R.string.phone_incoming else R.string.phone_outgoing)
                                val length = if (call.answered) DateUtils.formatElapsedTime(call.duration)
                                    else stringResource(R.string.enterprise_not_answered)
                                Text(listOf(followUpDateTime(context, call.startedAt), direction, length).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActivityNumber(label: Int, value: String) {
    Column(Modifier.widthIn(min = 84.dp)) {
        Text(value, style = MaterialTheme.typography.titleLarge)
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    }
}
