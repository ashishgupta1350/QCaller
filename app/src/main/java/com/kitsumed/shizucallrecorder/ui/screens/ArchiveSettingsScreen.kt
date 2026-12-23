package com.kitsumed.shizucallrecorder.ui.screens

import androidx.annotation.StringRes
import com.kitsumed.shizucallrecorder.updates.UpdatePanel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.drive.DriveBackupPanel
import com.kitsumed.shizucallrecorder.enterprise.CompanySettings
import com.kitsumed.shizucallrecorder.onboarding.OnboardingStatus
import com.kitsumed.shizucallrecorder.phone.RecordingsScreen
import com.kitsumed.shizucallrecorder.phone.SpamScreen
import com.kitsumed.shizucallrecorder.system.PersistentFolderPickerContract
import com.kitsumed.shizucallrecorder.system.openGithub
import com.kitsumed.shizucallrecorder.system.storage.SafHelper
import com.kitsumed.shizucallrecorder.system.takePersistableFolderPermission
import com.kitsumed.shizucallrecorder.transcription.GeminiKeySettings

@Composable
internal fun ArchiveSettingsScreen(
    preferences: AppPreferences,
    recordingStatus: OnboardingStatus.Status,
    page: ArchiveSettingsPage,
    transcriptId: String?,
    onTranscriptOpened: () -> Unit,
    onNavigate: (ArchiveSettingsPage) -> Unit,
    onSetup: () -> Unit,
    onChange: () -> Unit,
    pairLink: String? = null
) {
    when (page) {
        ArchiveSettingsPage.Company -> CompanySettings(pairLink)
        ArchiveSettingsPage.Overview -> SettingsOverview(onNavigate, onSetup)
        ArchiveSettingsPage.Recordings -> RecordingsScreen(transcriptId, onTranscriptOpened) { onNavigate(ArchiveSettingsPage.Gemini) }
        ArchiveSettingsPage.Recording -> RecordingSettings(preferences, recordingStatus, onSetup,
            onRecordings = { onNavigate(ArchiveSettingsPage.Recordings) }, onChange = onChange)
        ArchiveSettingsPage.Drive -> DriveBackupPanel()
        ArchiveSettingsPage.Gemini -> GeminiKeySettings()
        ArchiveSettingsPage.Spam -> SpamScreen()
        ArchiveSettingsPage.SpeedDial -> SpeedDialSettings()
        ArchiveSettingsPage.AnswerEnd -> AnswerEndSettings()
        ArchiveSettingsPage.Carrier -> CarrierSettings()
        ArchiveSettingsPage.Lighting -> LightingSettings()
        ArchiveSettingsPage.More -> MorePhoneSettings(preferences, onChange)
        ArchiveSettingsPage.About -> ArchiveAbout()
    }
}

internal enum class ArchiveSettingsPage(@param:StringRes val title: Int) {
    Overview(R.string.general_settings),
    Company(R.string.enterprise_company_title),
    SpeedDial(R.string.settings_speed_dial),
    AnswerEnd(R.string.settings_answer_end),
    Recordings(R.string.tab_recordings),
    Recording(R.string.setup_recorder_title),
    Drive(R.string.drive_title),
    Gemini(R.string.transcription_settings_title),
    Spam(R.string.spam_title),
    Carrier(R.string.settings_carrier),
    Lighting(R.string.settings_edge_lighting),
    More(R.string.settings_more),
    About(R.string.settings_section_about)
}

@Composable
private fun RecordingSettings(
    preferences: AppPreferences,
    status: OnboardingStatus.Status,
    onSetup: () -> Unit,
    onRecordings: () -> Unit,
    onChange: () -> Unit
) {
    if (!BuildConfig.LOCAL_CALL_CAPTURE) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.settings_standard_recording_body),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onRecordings) {
                Text(stringResource(R.string.settings_open_phone_recordings))
            }
        }
        return
    }
    val context = LocalContext.current
    var incoming by remember { mutableStateOf(preferences.isAutoRecordIncomingEnabled()) }
    var outgoing by remember { mutableStateOf(preferences.isAutoRecordOutgoingEnabled()) }
    var folder by remember { mutableStateOf(preferences.getRecordingFolderUri()) }
    var folderError by remember { mutableStateOf(false) }
    val folderPicker = rememberLauncherForActivityResult(PersistentFolderPickerContract()) { selected ->
        if (selected != null) folderError = runCatching {
            context.takePersistableFolderPermission(selected)
            preferences.setRecordingFolderUri(selected)
            folder = selected
            onChange()
        }.isFailure
    }
    val listColors = ListItemDefaults.colors(containerColor = Color.Transparent)
    val ready = status.isComplete()

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
                Column {
                    ListItem(
                        colors = listColors,
                        headlineContent = { Text(stringResource(R.string.setup_recorder_title), style = MaterialTheme.typography.titleLarge) },
                        supportingContent = {
                            Text(stringResource(when {
                                ready -> R.string.settings_recording_follow_preferences
                                !status.recorderReady -> R.string.settings_recording_audio_restricted
                                else -> R.string.settings_recording_unavailable
                            }))
                        }
                    )
                    if (!ready) {
                        run {
                            TextButton(onClick = onSetup, modifier = Modifier.padding(start = 8.dp)) {
                                Text(stringResource(R.string.settings_finish_recording_setup))
                            }
                        }
                        TextButton(onClick = onRecordings, modifier = Modifier.padding(start = 8.dp)) {
                            Text(stringResource(R.string.settings_open_phone_recordings))
                        }
                    }
                    if (ready) {
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        RecordingSwitch(R.string.settings_auto_record_incoming, incoming) {
                            incoming = it
                            preferences.setAutoRecordIncomingEnabled(it)
                            onChange()
                        }
                        RecordingSwitch(R.string.settings_auto_record_outgoing, outgoing) {
                            outgoing = it
                            preferences.setAutoRecordOutgoingEnabled(it)
                            onChange()
                        }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    ListItem(
                        colors = listColors,
                        headlineContent = { Text(stringResource(R.string.setup_folder_title)) },
                        supportingContent = {
                            val name = remember(folder) { runCatching { SafHelper.getFolderDisplayNameOrNull(context, folder) }.getOrNull() }
                            Text(name ?: stringResource(R.string.archive_default_folder))
                            if (folderError) Text(stringResource(R.string.archive_read_folder), color = MaterialTheme.colorScheme.error)
                        }
                    )
                    TextButton(onClick = {
                        folderError = runCatching { folderPicker.launch(folder) }.isFailure
                    }, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp)) {
                        Text(stringResource(R.string.setup_choose_local))
                    }
                    if (folder != null) TextButton(onClick = {
                        preferences.setRecordingFolderUri(null)
                        folder = null
                        folderError = false
                        onChange()
                    }, modifier = Modifier.padding(start = 8.dp)) {
                        Text(stringResource(R.string.archive_use_default_folder))
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecordingSwitch(label: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(stringResource(label)) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange) }
    )
}

@Composable
private fun ArchiveAbout() {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.app_name) + " " + BuildConfig.VERSION_NAME,
            style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.archive_fork), color = MaterialTheme.colorScheme.onSurfaceVariant)
        UpdatePanel()
        TextButton(onClick = { context.openGithub() }) { Text(stringResource(R.string.archive_upstream)) }
    }
}
