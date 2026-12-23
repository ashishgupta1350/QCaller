package com.kitsumed.shizucallrecorder.phone

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import com.kitsumed.shizucallrecorder.transcription.RecordingTranscriptDialog
import com.kitsumed.shizucallrecorder.transcription.RecordingTranscriptsViewModel
import com.kitsumed.shizucallrecorder.transcription.TranscriptStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val suggestedPhoneFolder = DocumentsContract.buildDocumentUri(
    "com.android.externalstorage.documents", "primary:Music/Recordings/Call Recordings"
)

@Composable
private fun RecordingDetail(icon: ImageVector, label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(14.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun RecordingsScreen(transcriptId: String?, onTranscriptOpened: () -> Unit, onGeminiSettings: () -> Unit) {
    val context = LocalContext.current
    val preferences = remember(context) { AppPreferences(context) }
    val transcriptStore = remember(context) { TranscriptStore(context) }
    val transcripts = viewModel<RecordingTranscriptsViewModel>()
    val transcriptDialog by transcripts.dialog.collectAsStateWithLifecycle()
    val recordings = viewModel<RecordingsLibraryViewModel>()
    val library by recordings.library.collectAsStateWithLifecycle()
    LaunchedEffect(transcriptId, library.files) {
        if (transcriptId == null) return@LaunchedEffect
        val match = withContext(Dispatchers.Default) {
            library.files.firstOrNull { TranscriptStore.id(it) == transcriptId }
        }
        if (match != null) {
            transcripts.open(match, showTranscript = true)
            onTranscriptOpened()
        }
    }
    val folder = preferences.getRecordingFolderUri()
    var phoneFolder by remember { mutableStateOf(preferences.getPhoneRecordingFolderUri()) }
    var linkError by remember { mutableStateOf(false) }
    var showActions by remember { mutableStateOf(false) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { selected ->
        if (selected != null) linkError = runCatching {
            context.contentResolver.takePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            preferences.setPhoneRecordingFolderUri(selected)
            phoneFolder = selected
            recordings.refresh(force = true) // Linking the same folder again must also re-read it.
        }.isFailure
    }
    fun pickPhoneFolder() {
        linkError = runCatching { folderPicker.launch(phoneFolder ?: suggestedPhoneFolder) }.isFailure
    }
    LaunchedEffect(folder, phoneFolder) { recordings.refresh() }
    var search by rememberSaveable { mutableStateOf("") }
    val query = search.trim()
    val matches by produceState(emptyList<SavedRecording>(), library.files, query) {
        if (query.isEmpty()) return@produceState
        value = withContext(Dispatchers.Default) {
            val number = query.filter(Char::isDigit).takeIf {
                it.isNotEmpty() && query.all { char -> char.isDigit() || char.isWhitespace() || char in "+-()." }
            }
            library.files.filter { recording ->
                recording.name.contains(query, ignoreCase = true) ||
                    (number != null && recording.name.filter(Char::isDigit).contains(number))
            }
        }
    }
    val displayed = if (query.isEmpty()) library.files else matches
    var playing by remember { mutableStateOf<Uri?>(null) }
    var error by remember { mutableStateOf(false) }
    var shareError by remember { mutableStateOf(false) }
    val playback = remember { RecordingPlayback() }
    DisposableEffect(playback) { onDispose { playback.stop() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { playback.stop(); playing = null }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { recordings.refresh() }

    LazyColumn(Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.archive_on_device), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge)
                    Box {
                        IconButton(onClick = { showActions = true }) {
                            Icon(Icons.Outlined.MoreVert, stringResource(R.string.archive_more_actions))
                        }
                        DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.archive_refresh)) },
                                onClick = { showActions = false; recordings.refresh(force = true) }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(if (phoneFolder == null) R.string.archive_link_phone_folder
                                    else R.string.archive_change_phone_folder)) },
                                onClick = { showActions = false; pickPhoneFolder() }
                            )
                            if (phoneFolder != null) DropdownMenuItem(
                                text = { Text(stringResource(R.string.archive_unlink_phone_folder)) },
                                onClick = {
                                    showActions = false
                                    preferences.setPhoneRecordingFolderUri(null)
                                    phoneFolder = null
                                    linkError = false
                                }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.archive_search)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    trailingIcon = {
                        if (search.isNotEmpty()) IconButton(onClick = { search = "" }) {
                            Icon(Icons.Outlined.Close, stringResource(R.string.archive_clear_search))
                        }
                    },
                    singleLine = true
                )
                if (library.loading && library.files.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!library.loading && library.files.isEmpty()) {
                    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.archive_empty), style = MaterialTheme.typography.titleMedium)
                            if (phoneFolder == null) {
                                Text(stringResource(R.string.archive_link_phone_hint))
                            }
                            if (phoneFolder == null || library.folderUnavailable) {
                                Button(onClick = ::pickPhoneFolder) {
                                    Text(stringResource(if (phoneFolder == null) R.string.archive_link_phone_folder
                                        else R.string.archive_change_phone_folder))
                                }
                            }
                        }
                    }
                }
                if (query.isNotEmpty() && library.files.isNotEmpty() && displayed.isEmpty()) {
                    Text(stringResource(R.string.archive_no_matches))
                }
                if (linkError || library.folderUnavailable) Text(stringResource(R.string.archive_folder_unavailable))
                if (error) Text(stringResource(R.string.archive_play_error), color = MaterialTheme.colorScheme.error)
                if (shareError) Text(stringResource(R.string.archive_share_error), color = MaterialTheme.colorScheme.error)
            }
        }
        items(displayed, key = { it.uri.toString() }) { item ->
            val duration by produceState<Long?>(null, item) {
                value = recordings.duration(item)
            }
            val elapsed = duration?.let { DateUtils.formatElapsedTime(it / 1000) }
            val timestamp = item.modified.takeIf { it > 0 }?.let {
                DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or
                    DateUtils.FORMAT_NUMERIC_DATE or DateUtils.FORMAT_SHOW_TIME)
            }
            val active = playing == item.uri
            var showRecordingActions by remember { mutableStateOf(false) }
            var transcriptSaved by remember { mutableStateOf(false) }
            fun togglePlayback() {
                playback.stop()
                playing = null
                error = false
                if (!active) {
                    playing = item.uri
                    playback.play(context, item.uri) { failed ->
                        error = failed
                        playing = null
                    }
                }
            }
            Surface(
                onClick = ::togglePlayback,
                shape = MaterialTheme.shapes.large,
                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
            ) {
                ListItem(
                    colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(Icons.Outlined.GraphicEq, null, tint = MaterialTheme.colorScheme.primary) },
                    headlineContent = { Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = if (timestamp != null || elapsed != null) ({
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            timestamp?.let {
                                RecordingDetail(Icons.Outlined.Event, stringResource(R.string.archive_recording_date), it)
                            }
                            elapsed?.let {
                                RecordingDetail(Icons.Outlined.Timer, stringResource(R.string.archive_recording_duration), it)
                            }
                        }
                    }) else null,
                    trailingContent = {
                        Row {
                            IconButton(onClick = ::togglePlayback) {
                                Icon(if (active) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    stringResource(if (active) R.string.archive_stop else R.string.archive_play))
                            }
                            Box {
                                IconButton(onClick = {
                                    transcriptSaved = transcriptStore.exists(item)
                                    showRecordingActions = true
                                }) {
                                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.transcription_recording_options, item.name))
                                }
                                DropdownMenu(
                                    expanded = showRecordingActions,
                                    onDismissRequest = { showRecordingActions = false }
                                ) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(stringResource(if (transcriptSaved) R.string.transcription_view_notes else R.string.transcription_action))
                                        },
                                        onClick = {
                                            showRecordingActions = false
                                            transcripts.open(item)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.archive_share_recording)) },
                                        onClick = {
                                            showRecordingActions = false
                                            shareError = !shareRecording(context, item)
                                        }
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }
    }
    transcriptDialog?.let { RecordingTranscriptDialog(it, transcripts, onGeminiSettings) }
}

private fun shareRecording(context: Context, recording: SavedRecording): Boolean {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = recording.mimeType
        putExtra(Intent.EXTRA_STREAM, recording.uri)
        clipData = ClipData.newRawUri(recording.name, recording.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return try {
        context.startActivity(Intent.createChooser(intent, null))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

private class RecordingPlayback {
    private var player: MediaPlayer? = null

    fun play(context: Context, uri: Uri, onEnd: (Boolean) -> Unit) {
        try {
            val media = MediaPlayer()
            player = media
            media.setOnPreparedListener { if (player === it) it.start() }
            media.setOnCompletionListener { if (player === it) { stop(); onEnd(false) } }
            media.setOnErrorListener { failed, _, _ ->
                if (player === failed) { stop(); onEnd(true) }
                true
            }
            media.setDataSource(context, uri)
            media.prepareAsync()
        } catch (_: Exception) {
            stop()
            onEnd(true)
        }
    }

    fun stop() {
        player?.release()
        player = null
    }
}
