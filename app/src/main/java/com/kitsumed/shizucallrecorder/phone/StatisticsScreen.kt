package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.os.Build
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Category
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.enterprise.LeadStatistics
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Currency
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun MessagesHome() {
    var categories by rememberSaveable { mutableStateOf(false) }
    var thread by rememberSaveable { mutableStateOf<Long?>(null) }
    val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val id = thread
    if (id != null) {
        SmsScreen(id, onBack = { thread = null })
        return
    }
    Column(Modifier.fillMaxSize()) {
        SecondaryTabRow(selectedTabIndex = if (categories) 1 else 0) {
            Tab(!categories, { categories = false }, text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Outlined.Inbox, null, Modifier.size(18.dp), tint = PhoneTone.Blue.ink)
                    Text(stringResource(R.string.messages_inbox_tab), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            })
            Tab(categories, { categories = true }, text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Outlined.Category, null, Modifier.size(18.dp), tint = PhoneTone.Plum.ink)
                    Text(stringResource(R.string.messages_categories_tab), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            })
        }
        pages.SaveableStateProvider(if (categories) "categories" else "inbox") {
            if (categories) {
                StatisticsScreen(messagesOnly = true, openThread = { thread = it })
                return@SaveableStateProvider
            }
            val (canReceive, requestSms) = rememberPermission(Manifest.permission.RECEIVE_SMS)
            val (canNotify, requestNotifications) = rememberPermission(Manifest.permission.POST_NOTIFICATIONS)
            if (BuildConfig.LOCAL_CALL_CAPTURE && (!canReceive || (Build.VERSION.SDK_INT >= 33 && !canNotify))) {
                TextButton(modifier = Modifier.padding(start = 12.dp), onClick = {
                    if (!canReceive) requestSms() else requestNotifications()
                }) { Text(stringResource(R.string.otp_enable)) }
            }
            SmsScreen(openThread = { thread = it })
        }
    }
}

private enum class StatisticsPage { Overview, Daily, Monthly }
private enum class ExpenseFilter(@param:StringRes val label: Int, val widthWeight: Float = 1f) {
    All(R.string.statistics_all_transactions, 1.22f), Spend(R.string.statistics_spent, 1.14f), Received(R.string.statistics_received, 0.88f),
    Large(R.string.statistics_large_payments), Review(R.string.statistics_payment_review);

    fun matches(row: AnalyzedSms) = when (this) {
        All -> row.paise > 0
        Spend -> row.bucket == MessageBucket.Spend
        Received -> row.bucket == MessageBucket.Received
        Large -> row.paise >= LARGE_PAYMENT_PAISE
        Review -> row.bucket == MessageBucket.Review
    }
}

@Composable
internal fun StatisticsScreen(messagesOnly: Boolean = false, openThread: ((Long) -> Unit)? = null) {
    val context = LocalContext.current
    val repository = remember(context) { StatisticsRepository(context.applicationContext) }
    val smsPermission = if (BuildConfig.LOCAL_CALL_CAPTURE || BuildConfig.PERSONAL) rememberPermission(Manifest.permission.READ_SMS) else null
    val sms = smsPermission?.first == true
    val (calls, requestCalls) = rememberPermission(Manifest.permission.READ_CALL_LOG)
    var today by remember { mutableStateOf(LocalDate.now()) }
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { today = LocalDate.now(); zone = ZoneId.systemDefault() }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            today = LocalDate.now()
            zone = ZoneId.systemDefault()
        }
    }
    var page by rememberSaveable { mutableStateOf(StatisticsPage.Overview) }
    var selectedDay by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedMonth by rememberSaveable { mutableStateOf<String?>(null) }
    var returnToMonth by rememberSaveable { mutableStateOf(false) }
    var bucket by rememberSaveable { mutableStateOf<MessageBucket?>(null) }
    var filter by rememberSaveable { mutableStateOf(ExpenseFilter.All) }
    var showMoneyHelp by rememberSaveable { mutableStateOf(false) }
    val expense = !messagesOnly && page != StatisticsPage.Overview
    val month = selectedMonth?.let(YearMonth::parse) ?: YearMonth.from(today)
    val date = selectedDay?.let(LocalDate::parse)?.coerceAtMost(today) ?: today
    val period = if (!messagesOnly && page == StatisticsPage.Monthly) StatisticsPeriod(month.atDay(1), true) else StatisticsPeriod(date)
    val access = StatisticsAccess(sms, calls && !period.monthly)
    var report by remember(period, access, zone) { mutableStateOf<StatisticsReport?>(null) }
    var failed by remember(period, access, zone) { mutableStateOf(false) }
    var working by remember(period, access, zone) { mutableStateOf(access.messages || access.calls) }
    var refresh by remember(period, access, zone) { mutableIntStateOf(0) }
    LaunchedEffect(period, access, zone, refresh) {
        if (!access.messages && !access.calls) return@LaunchedEffect
        working = true
        failed = false
        try {
            report = repository.report(period, access, refresh > 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            working = false
        }
    }

    fun back() {
        if (messagesOnly) bucket = null
        else {
            page = if (returnToMonth && page == StatisticsPage.Daily) StatisticsPage.Monthly else StatisticsPage.Overview
            returnToMonth = false
            if (page == StatisticsPage.Overview) selectedDay = null
            filter = ExpenseFilter.All
        }
    }
    BackHandler(expense || (messagesOnly && bucket != null), onBack = ::back)
    if (showMoneyHelp) AlertDialog(
        onDismissRequest = { showMoneyHelp = false },
        title = { Text(stringResource(R.string.statistics_money_help)) },
        text = { Text(stringResource(R.string.statistics_money_note)) },
        confirmButton = {
            TextButton(onClick = { showMoneyHelp = false }) { Text(stringResource(android.R.string.ok)) }
        }
    )
    val snapshot = report
    val analyzed = snapshot?.messages.orEmpty()
    val chosenBucket = bucket
    val showingMessages = messagesOnly && chosenBucket != null || page == StatisticsPage.Daily && !messagesOnly
    val matching = remember(analyzed, chosenBucket, filter, showingMessages) {
        when {
            !showingMessages -> emptyList()
            messagesOnly -> analyzed.filter { it.bucket == chosenBucket }
            else -> analyzed.filter(filter::matches)
        }
    }
    var limit by remember(matching) { mutableIntStateOf(30) }
    var expanded by remember(matching) { mutableStateOf<Long?>(null) }
    val visible = remember(matching, limit) { matching.take(limit) }
    val texts by produceState<Map<Long, SmsMessage>?>(null, visible) {
        value = if (visible.isEmpty()) emptyMap() else try {
            loadStatisticsMessages(context, visible.map(AnalyzedSms::id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
    }
    val group = remember(analyzed, zone, period.monthly) {
        if (period.monthly) analyzed.groupBy { Instant.ofEpochMilli(it.date).atZone(zone).toLocalDate() } else emptyMap()
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!messagesOnly && !expense) item(key = "leads") { LeadStatistics() }
        item {
            if (expense || chosenBucket != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.archive_back)) }
                    Text(stringResource(chosenBucket?.let(::bucketLabel) ?: R.string.statistics_expense_tracker),
                        style = MaterialTheme.typography.titleLarge)
                }
            }
            if (expense) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(page == StatisticsPage.Daily, {
                    page = StatisticsPage.Daily
                    selectedDay = null
                    returnToMonth = false
                }, { Text(stringResource(R.string.statistics_daily)) })
                FilterChip(page == StatisticsPage.Monthly, {
                    page = StatisticsPage.Monthly
                    if (selectedDay != null) selectedMonth = YearMonth.from(date).toString()
                }, { Text(stringResource(R.string.statistics_monthly)) })
            }
            val formatter = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
            val monthFormatter = remember { DateTimeFormatter.ofPattern("LLLL yyyy") }
            val label = if (period.monthly) month.format(monthFormatter)
                else if (date == today) stringResource(R.string.statistics_today, date.format(formatter)) else date.format(formatter)
            val mayAdvance = if (period.monthly) month < YearMonth.from(today) else date < today
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    if (period.monthly) selectedMonth = month.minusMonths(1).toString() else selectedDay = date.minusDays(1).toString()
                }) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, stringResource(R.string.statistics_previous_period)) }
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                IconButton(enabled = mayAdvance, onClick = {
                    if (period.monthly) selectedMonth = month.plusMonths(1).toString() else selectedDay = date.plusDays(1).toString()
                }) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, stringResource(R.string.statistics_next_period)) }
                IconButton(enabled = !working && (access.messages || access.calls), onClick = { refresh++ }) {
                    Icon(Icons.Outlined.Refresh, stringResource(R.string.statistics_refresh))
                }
            }
            if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failed || (access.messages && snapshot != null && snapshot.messages == null)) {
                Text(stringResource(R.string.statistics_failed), color = MaterialTheme.colorScheme.error)
            }
            snapshot?.let {
                Text(stringResource(R.string.statistics_updated, DateUtils.formatDateTime(context, it.updatedAt,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)), style = MaterialTheme.typography.labelMedium)
            }
        }
        if (!sms && smsPermission != null) item {
            StatisticsPermission(R.string.statistics_sms_needed, R.string.sms_allow, smsPermission.second)
        }
        if (!messagesOnly && snapshot?.messages != null && sms) item {
            val totals = remember(analyzed) { MoneyTotals.from(analyzed) }
            ReportPanel {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.statistics_money_title), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = { showMoneyHelp = true }) {
                        Icon(Icons.AutoMirrored.Outlined.HelpOutline, stringResource(R.string.statistics_money_help))
                    }
                }
                Metric(R.string.statistics_spent, formatRupees(totals.spent))
                Metric(R.string.statistics_received, formatRupees(totals.received))
                Metric(R.string.statistics_net_debit, formatRupees(totals.netDebit), emphasized = true)
                if (!expense) Button(onClick = {
                    page = StatisticsPage.Daily
                    filter = ExpenseFilter.All
                    returnToMonth = false
                }) {
                    Icon(Icons.AutoMirrored.Outlined.ReceiptLong, null)
                    Text(stringResource(R.string.statistics_expense_tracker), Modifier.padding(start = 8.dp))
                }
            }
        }
        if (period.monthly && sms && snapshot?.messages != null) {
            if (group.isEmpty()) item { Text(stringResource(R.string.statistics_no_transactions)) }
            items(group.keys.toList(), key = { it.toEpochDay() }) { day ->
                val totals = remember(group, day) { MoneyTotals.from(group[day].orEmpty()) }
                Surface(onClick = {
                    selectedDay = day.toString(); returnToMonth = true; page = StatisticsPage.Daily; filter = ExpenseFilter.All
                }, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                    ListItem(headlineContent = { Text(day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))) },
                        supportingContent = { Text(stringResource(R.string.statistics_month_day,
                            formatRupees(totals.spent), formatRupees(totals.received))) },
                        trailingContent = { Text(formatRupees(totals.netDebit)) })
                }
            }
        }
        if (showingMessages && snapshot?.messages != null && sms) {
            if (!messagesOnly) item {
                Column {
                    ExpenseFilter.entries.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { type ->
                                ExpenseFilterChip(type, filter == type, Modifier.weight(type.widthWeight)) { filter = type }
                            }
                        }
                    }
                }
            }
            if (matching.isEmpty()) item { Text(stringResource(R.string.statistics_no_matching_messages)) }
            else {
                val loaded = texts
                if (loaded == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (loaded.isEmpty()) item { Text(stringResource(R.string.statistics_details_unavailable)) }
                else items(visible, key = AnalyzedSms::id) { row ->
                    loaded[row.id]?.let { message ->
                        StatisticsMessage(row, message, expanded == row.id) {
                            if (openThread != null) openThread(message.threadId)
                            else expanded = if (expanded == row.id) null else row.id
                        }
                    }
                }
                if (visible.size < matching.size) item {
                    TextButton(onClick = { limit += 30 }) { Text(stringResource(R.string.statistics_load_more)) }
                }
            }
        }
        if (messagesOnly && chosenBucket == null && snapshot?.messages != null && sms) {
            val counts = analyzed.groupingBy(AnalyzedSms::bucket).eachCount()
            items(MessageBucket.entries, key = { it.name }) { category ->
                Surface(onClick = { bucket = category }, color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.large) {
                    ListItem(headlineContent = { Text(stringResource(bucketLabel(category))) },
                        trailingContent = { Text((counts[category] ?: 0).toString()) })
                }
            }
        }
        if (!messagesOnly && !expense) {
            if (!calls) item { StatisticsPermission(R.string.statistics_calls_needed, R.string.statistics_allow_calls, requestCalls) }
            else if (snapshot != null && snapshot.calls == null) item {
                Text(stringResource(R.string.statistics_calls_unavailable), color = MaterialTheme.colorScheme.error)
            }
            snapshot?.calls?.let { callsReport -> item { CallMetrics(callsReport) } }
        }
    }
}

@Composable
private fun ExpenseFilterChip(type: ExpenseFilter, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        selected = selected, onClick = onClick, modifier = modifier, shape = MaterialTheme.shapes.small,
        color = if (selected) colors.secondaryContainer else Color.Transparent,
        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        border = if (selected) null else BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Box(Modifier.fillMaxWidth().heightIn(min = 34.dp).padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center) {
            Text(stringResource(type.label), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false,
                overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun StatisticsPermission(@StringRes message: Int, @StringRes action: Int, request: () -> Unit) {
    ReportPanel {
        Text(stringResource(message))
        TextButton(onClick = request) { Text(stringResource(action)) }
    }
}

@Composable
private fun ReportPanel(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun Metric(@StringRes label: Int, value: String, emphasized: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Text(value, modifier = Modifier.weight(1f), textAlign = TextAlign.End,
            fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Medium)
    }
}

@Composable
private fun CallMetrics(calls: DailyCalls) {
    ReportPanel {
        Text(stringResource(R.string.statistics_calls_title), style = MaterialTheme.typography.titleLarge)
        Metric(R.string.statistics_calls_made, calls.outgoing.toString())
        Metric(R.string.statistics_calls_answered, calls.incoming.toString())
        Metric(R.string.statistics_calls_missed, calls.missed.toString())
        Metric(R.string.statistics_call_time, DateUtils.formatElapsedTime(calls.seconds), emphasized = true)
        if (calls.callers.isNotEmpty()) Text(stringResource(R.string.statistics_top_contacts), style = MaterialTheme.typography.titleSmall)
        calls.callers.forEach { person ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(person.identity, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.statistics_caller_time, person.count, DateUtils.formatElapsedTime(person.seconds)))
            }
        }
    }
}

@Composable
private fun StatisticsMessage(row: AnalyzedSms, message: SmsMessage, expanded: Boolean, toggle: () -> Unit) {
    val context = LocalContext.current
    Surface(onClick = toggle, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        ListItem(headlineContent = { Text(message.address.ifBlank { stringResource(R.string.sms_unknown_sender) }) },
            trailingContent = if (row.paise > 0) ({ Text(formatRupees(row.paise), fontWeight = FontWeight.SemiBold) }) else null,
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(message.body, maxLines = if (expanded) Int.MAX_VALUE else 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(DateUtils.formatDateTime(context, row.date, DateUtils.FORMAT_SHOW_TIME),
                        style = MaterialTheme.typography.labelSmall)
                }
            })
    }
}

@StringRes
private fun bucketLabel(bucket: MessageBucket): Int = when (bucket) {
    MessageBucket.Otp -> R.string.statistics_otps
    MessageBucket.Spend -> R.string.statistics_spent
    MessageBucket.Received -> R.string.statistics_received
    MessageBucket.Review -> R.string.statistics_payment_review
    MessageBucket.Government -> R.string.statistics_government
    MessageBucket.Voting -> R.string.statistics_voting
    MessageBucket.Investing -> R.string.statistics_investing
    MessageBucket.MissedCall -> R.string.statistics_missed_alerts
    MessageBucket.Balance -> R.string.statistics_balances
    MessageBucket.Other -> R.string.statistics_other
}

@Composable
private fun formatRupees(paise: Long): String {
    val formatter = remember { NumberFormat.getCurrencyInstance(Locale.forLanguageTag("en-IN")).apply {
        currency = Currency.getInstance("INR")
    } }
    return formatter.format(BigDecimal.valueOf(paise, 2))
}
