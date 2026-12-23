package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.content.Intent
import android.provider.Telephony
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kitsumed.shizucallrecorder.R
import java.text.DateFormat
import java.util.Date

@Composable
internal fun SmsScreen(thread: Long? = null, openThread: (Long) -> Unit = {}, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val history: PhoneHistoryViewModel = viewModel()
    val (allowed, request) = rememberPermission(Manifest.permission.READ_SMS)
    var asked by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var limit by rememberSaveable { mutableIntStateOf(100) }
    val result by history.inbox.collectAsStateWithLifecycle()
    val page = result?.getOrNull()?.takeIf { it.thread == thread && it.search == query.trim() && allowed }
    val rows = remember(page) {
        if (thread == null) page?.messages?.conversationPreviews().orEmpty() else page?.messages.orEmpty()
    }
    var address by remember(thread) { mutableStateOf("") }
    LaunchedEffect(page) { rows.firstOrNull()?.let { address = it.address } }
    LaunchedEffect(allowed, limit, thread, query) { history.observeSms(allowed, limit, thread, query) }
    BackHandler(thread != null, onBack)
    fun composeSms(number: String) {
        if (!context.openCallIntent(Intent.ACTION_SENDTO, "smsto", number)) {
            Toast.makeText(context, R.string.phone_no_sms_app, Toast.LENGTH_SHORT).show()
        }
    }
    if (!allowed) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            FeaturePanel(Icons.Outlined.Sms, R.string.sms_title, R.string.sms_permission) {
                Button(onClick = { asked = true; request() }) { Text(stringResource(R.string.sms_allow)) }
                if (asked) Text(stringResource(R.string.sms_permission_unavailable), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    val intent = Telephony.Sms.getDefaultSmsPackage(context)?.let(context.packageManager::getLaunchIntentForPackage)
                    if (intent == null || !context.openIntent(intent)) composeSms("")
                }) { Text(stringResource(R.string.sms_open_default)) }
            }
        }
        return
    }
    val list = rememberLazyListState()
    KeepNewestInView(list, rows.firstOrNull()?.id)
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        if (thread != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.archive_back)) }
            Text(address.ifBlank { stringResource(R.string.phone_thread) }, Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(onClick = { composeSms(address) }, enabled = address.isNotBlank()) {
                Icon(Icons.Outlined.Sms, stringResource(R.string.sms_reply))
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            PhoneSearch(query, if (thread == null) R.string.phone_search_sms else R.string.phone_search_thread, Modifier.weight(1f)) {
                query = it
                limit = 100
                list.requestScrollToItem(0)
            }
            if (thread == null) IconButton(onClick = { composeSms("") }) {
                Icon(Icons.Outlined.Sms, stringResource(R.string.phone_new_message))
            }
        }
        when {
            result?.isFailure == true -> Text(stringResource(R.string.sms_unavailable))
            page == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            rows.isEmpty() -> Text(stringResource(if (query.isBlank()) R.string.sms_empty else R.string.phone_no_matches))
            else -> LazyColumn(Modifier.weight(1f), state = list, reverseLayout = thread != null,
                verticalArrangement = Arrangement.spacedBy(6.dp, if (thread == null) Alignment.Top else Alignment.Bottom),
                contentPadding = PaddingValues(vertical = 6.dp)) {
                items(rows, key = { if (thread == null) it.threadId else it.id }) { message ->
                    val date = format.format(Date(message.date))
                    if (thread == null) {
                        val label = message.address.ifBlank { stringResource(R.string.sms_unknown_sender) }
                        Surface(onClick = { openThread(message.threadId) }, shape = MaterialTheme.shapes.large) {
                            ListItem(
                                leadingContent = { InitialBadge(label) },
                                headlineContent = { Text(if (message.sent) stringResource(R.string.sms_sent_to, label) else label,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                supportingContent = {
                                    Column {
                                        Text(message.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(date, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                            )
                        }
                    } else {
                        Box(Modifier.fillMaxWidth(), contentAlignment = if (message.sent) Alignment.CenterEnd else Alignment.CenterStart) {
                            Surface(Modifier.widthIn(max = 300.dp).padding(
                                start = if (message.sent) 22.dp else 0.dp, end = if (message.sent) 0.dp else 22.dp),
                                shape = MaterialTheme.shapes.large,
                                color = if (message.sent) PhoneTone.Blue.tint else MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.onSurface) {
                                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                    SelectionContainer { Text(message.body, style = MaterialTheme.typography.bodyMedium) }
                                    Text(date, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
                if (page.hasOlder) item {
                    TextButton(onClick = { limit += 100 }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.sms_load_older))
                    }
                }
            }
        }
    }
}
