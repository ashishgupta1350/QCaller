package com.kitsumed.shizucallrecorder.phone

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.ui.screens.RecordingSwitch
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SpamProtectionPanel(screeningEnabled: Boolean) {
    val context = LocalContext.current
    val options = remember(context) { PhoneOptions(context) }
    val store = remember(context) { SpamReputation.get(context) }
    var enabled by remember { mutableStateOf(options.callerIdEnabled) }
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var showSources by rememberSaveable { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { overlayAllowed = Settings.canDrawOverlays(context) }
    val info by produceState<SpamListInfo?>(null, store) {
        store.revisions.collect {
            value = withContext(Dispatchers.IO) { runCatching { store.info() }.getOrNull() }
        }
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        Column {
            RecordingSwitch(R.string.caller_id, enabled) {
                enabled = it
                options.callerIdEnabled = it
            }
            if (enabled) {
                Text(stringResource(when {
                    !screeningEnabled -> R.string.caller_enable_screening
                    BuildConfig.LOCAL_CALL_CAPTURE -> R.string.caller_banner_description
                    else -> R.string.caller_standard_screening
                }),
                    Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (BuildConfig.LOCAL_CALL_CAPTURE && screeningEnabled && !overlayAllowed) TextButton(onClick = {
                    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.fromParts("package", context.packageName, null))
                    if (!context.openIntent(intent)) context.openIntent(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                }, modifier = Modifier.padding(start = 4.dp)) {
                    Text(stringResource(R.string.edge_allow_overlay))
                }
            }
            TextButton(onClick = { showSources = true }, modifier = Modifier.padding(start = 4.dp)) {
                Text(stringResource(R.string.spam_source_title))
            }
            if (info?.count?.let { it > 0 } != true) {
                Text(stringResource(R.string.spam_source_empty),
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (showSources) SpamSourceDialog(store, info, onClose = { showSources = false })
}

@Composable
private fun SpamSourceDialog(store: SpamReputation, info: SpamListInfo?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(SpamFeed.url(context)) }
    var configured by remember { mutableStateOf(SpamFeed.url(context)) }
    var importing by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    val manager = remember(context) { WorkManager.getInstance(context.applicationContext) }
    val refreshProgress by remember(manager) { manager.getWorkInfosForUniqueWorkFlow(SpamFeed.REFRESH_WORK) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val refresh = refreshProgress.firstOrNull()?.state
    val importList = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        feedback = null
        scope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching {
                    val entries = context.contentResolver.openInputStream(uri)?.use(::readSpamList)
                        ?: error("Unreadable file")
                    store.replaceList(entries)
                }.isSuccess
            }
            importing = false
            feedback = if (success) R.string.spam_source_imported else R.string.spam_source_import_error
        }
    }
    val lastLoaded = info?.takeIf { it.count > 0 }
    AlertDialog(
        onDismissRequest = { if (!importing) onClose() },
        title = { Text(stringResource(R.string.spam_source_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.spam_source_instructions))
                if (lastLoaded != null) {
                    val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(Date(lastLoaded.updated))
                    Text(stringResource(R.string.spam_source_status, lastLoaded.count, date),
                        color = MaterialTheme.colorScheme.primary)
                } else Text(stringResource(R.string.spam_source_empty))
                TextButton(enabled = !importing, onClick = {
                    importList.launch(arrayOf("text/*", "application/csv", "application/octet-stream"))
                }) { Text(stringResource(R.string.spam_source_import)) }
                if (lastLoaded != null) TextButton(enabled = !importing, onClick = {
                    importing = true
                    scope.launch {
                        val success = withContext(Dispatchers.IO) {
                            runCatching { store.replaceList(emptyMap()) }.isSuccess
                        }
                        importing = false
                        feedback = if (success) R.string.spam_source_cleared else R.string.spam_source_import_error
                    }
                }) { Text(stringResource(R.string.spam_source_clear)) }
                OutlinedTextField(address, {
                    address = it
                    invalid = false
                }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.spam_source_url)) },
                    singleLine = true, isError = invalid)
                TextButton(enabled = address.isNotBlank() && !importing, onClick = {
                    val value = address.trim()
                    if (!SpamFeed.validUrl(value)) {
                        invalid = true
                    } else {
                        SpamFeed.configure(context, value)
                        configured = value
                        feedback = null
                    }
                }) { Text(stringResource(R.string.spam_source_sync)) }
                if (configured.isNotBlank()) TextButton(onClick = {
                    SpamFeed.configure(context, "")
                    configured = ""
                    address = ""
                }) { Text(stringResource(R.string.spam_source_stop_sync)) }
                if (invalid) Text(stringResource(R.string.spam_source_url_error), color = MaterialTheme.colorScheme.error)
                feedback?.let { Text(stringResource(it)) }
                if (configured.isNotBlank() && refresh == WorkInfo.State.FAILED) {
                    Text(stringResource(R.string.spam_source_download_error), color = MaterialTheme.colorScheme.error)
                }
                if (configured.isNotBlank() && (refresh == WorkInfo.State.RUNNING || refresh == WorkInfo.State.ENQUEUED)) {
                    Text(stringResource(R.string.spam_source_pending))
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !importing, onClick = onClose) { Text(stringResource(R.string.general_close)) }
        }
    )
}
