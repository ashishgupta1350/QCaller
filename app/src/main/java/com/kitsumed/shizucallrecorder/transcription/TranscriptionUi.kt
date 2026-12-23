package com.kitsumed.shizucallrecorder.transcription

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.PersistableBundle
import androidx.core.net.toUri
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GeminiKeySettings() {
    val context = LocalContext.current
    val keys = remember(context) { TranscriptionKeyStore(context) }
    val preferences = remember(context) { AppPreferences(context) }
    val scope = rememberCoroutineScope()
    var geminiInput by remember { mutableStateOf("") }
    var groqInput by remember { mutableStateOf("") }
    var configured by remember { mutableStateOf<VisibleKeys?>(null) }
    var status by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    var spokenLanguage by remember { mutableStateOf(preferences.summarizeInSpokenLanguage()) }

    LaunchedEffect(keys) {
        withContext(Dispatchers.IO) { runCatching { keys.readVisibleKeys() } }
            .onSuccess { configured = it }
            .onFailure { status = R.string.transcription_key_write_error }
    }

    fun updateKeys(action: () -> Int, clearInput: () -> Unit = {}) {
        saving = true
        scope.launch {
            val update = withContext(Dispatchers.IO) { runCatching { action() to keys.readVisibleKeys() } }
            update.onSuccess { (message, saved) ->
                configured = saved
                status = message
                clearInput()
            }.onFailure { status = R.string.transcription_key_write_error }
            saving = false
        }
    }

    fun saveKey(input: String, save: (String) -> Int, clear: () -> Unit) {
        val key = input.trim()
        if (key.isBlank() || !key.all { it in '!'..'~' }) {
            status = R.string.transcription_key_format
        } else {
            updateKeys({ save(key) }, clear)
        }
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.transcription_gemini_keys), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.transcription_settings_help), style = MaterialTheme.typography.bodyMedium)
        status?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        configured?.gemini.orEmpty().forEachIndexed { index, key ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.transcription_gemini_key_label, index + 1, key.suffix), Modifier.weight(1f))
                TextButton(enabled = !saving, onClick = {
                    updateKeys(action = {
                        keys.removeGemini(key.id)
                        R.string.transcription_key_removed
                    })
                }) { Text(stringResource(R.string.transcription_key_remove)) }
            }
        }
        KeyInput(geminiInput, { geminiInput = it; status = null }, R.string.transcription_key_field, !saving)
        Button(
            onClick = {
                saveKey(geminiInput, {
                    if (keys.addGemini(it)) R.string.transcription_key_saved else R.string.transcription_key_duplicate
                }) { geminiInput = "" }
            },
            enabled = !saving && geminiInput.isNotBlank()
        ) { Text(stringResource(R.string.transcription_gemini_add)) }
        TextButton(onClick = {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, "https://aistudio.google.com/apikey".toUri()))
            }
        }) { Text(stringResource(R.string.transcription_key_get)) }

        HorizontalDivider()
        Text(stringResource(R.string.transcription_groq_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.transcription_groq_help), style = MaterialTheme.typography.bodyMedium)
        configured?.groq?.let { saved ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.transcription_groq_key_label, saved.suffix), Modifier.weight(1f))
                TextButton(enabled = !saving, onClick = {
                    updateKeys(action = {
                        keys.setGroq(null)
                        R.string.transcription_key_removed
                    })
                }) { Text(stringResource(R.string.transcription_key_remove)) }
            }
        }
        KeyInput(groqInput, { groqInput = it; status = null }, R.string.transcription_groq_key_field, !saving)
        Button(onClick = {
            saveKey(groqInput, {
                keys.setGroq(it)
                R.string.transcription_groq_key_saved
            }) { groqInput = "" }
        }, enabled = !saving && groqInput.isNotBlank()) {
            Text(stringResource(if (configured?.groq == null) R.string.transcription_groq_add
                else R.string.transcription_groq_replace))
        }
        TextButton(onClick = {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://console.groq.com/keys".toUri())) }
        }) { Text(stringResource(R.string.transcription_groq_key_get)) }

        HorizontalDivider()
        Text(stringResource(R.string.transcription_summary_language), style = MaterialTheme.typography.titleMedium)
        Column(Modifier.selectableGroup()) {
            listOf(
                false to R.string.transcription_summary_english,
                true to R.string.transcription_summary_spoken
            ).forEach { (spoken, label) ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                        selected = spokenLanguage == spoken,
                        role = Role.RadioButton,
                        onClick = {
                            preferences.setSummarizeInSpokenLanguage(spoken)
                            spokenLanguage = spoken
                        }
                    ).padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = spokenLanguage == spoken, onClick = null)
                    Text(stringResource(label))
                }
            }
        }
    }
}

private data class VisibleKeys(val gemini: List<MaskedTranscriptionKey>, val groq: MaskedTranscriptionKey?)

private fun TranscriptionKeyStore.readVisibleKeys(): VisibleKeys = read().let { saved ->
    VisibleKeys(saved.gemini.map(TranscriptionKeyStore::masked), saved.groq?.let(TranscriptionKeyStore::masked))
}

@Composable
private fun KeyInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: Int,
    enabled: Boolean
) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.take(4096)) },
        label = { Text(stringResource(label)) },
        modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        singleLine = true,
        enabled = enabled
    )
}

@Composable
internal fun RecordingTranscriptDialog(
    dialog: TranscriptDialogState,
    viewModel: RecordingTranscriptsViewModel,
    onGeminiSettings: () -> Unit
) {
    val phase = dialog.phase
    if (phase is TranscriptPhase.Ready) {
        CallNotesDialog(dialog.recording.name, phase, dialog.showTranscript, viewModel, onGeminiSettings)
        return
    }
    val busy = phase is TranscriptPhase.Working
    val closeLabel = when {
        busy -> R.string.transcription_keep_working
        phase is TranscriptPhase.Confirm || phase == TranscriptPhase.NeedsKey -> android.R.string.cancel
        else -> android.R.string.ok
    }
    AlertDialog(
        onDismissRequest = viewModel::close,
        title = { Text(stringResource(R.string.transcription_action)) },
        text = {
            Column(
                Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(dialog.recording.name, style = MaterialTheme.typography.titleSmall)
                when (phase) {
                    TranscriptPhase.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    TranscriptPhase.NeedsKey -> Text(stringResource(R.string.transcription_add_key_first))
                    TranscriptPhase.SentToCrm -> Text(stringResource(R.string.transcription_sent_to_crm))
                    is TranscriptPhase.Confirm -> Text(stringResource(when {
                        phase.gemini && phase.groq -> R.string.transcription_send_notice_with_groq
                        phase.groq -> R.string.transcription_send_notice_groq_only
                        else -> R.string.transcription_send_notice
                    }))
                    is TranscriptPhase.Working -> {
                        Text(
                            when {
                                phase.queued -> stringResource(R.string.transcription_queued)
                                phase.part == 0 -> stringResource(R.string.transcription_preparing)
                                phase.stage == TranscriptionStage.Groq -> stringResource(R.string.transcription_groq_part, phase.part, phase.total)
                                phase.total > 1 -> stringResource(R.string.transcription_part, phase.part, phase.total)
                                else -> stringResource(R.string.transcription_transcribing)
                            }
                        )
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    is TranscriptPhase.Ready -> Unit
                    is TranscriptPhase.Failed -> Text(stringResource(phase.error.message))
                }
            }
        },
        dismissButton = { TextButton(onClick = viewModel::close) { Text(stringResource(closeLabel)) } },
        confirmButton = {
            when (phase) {
                is TranscriptPhase.Confirm -> {
                    TextButton(onClick = viewModel::start) { Text(stringResource(R.string.transcription_start)) }
                }
                TranscriptPhase.NeedsKey -> {
                    TextButton(onClick = { viewModel.close(); onGeminiSettings() }) {
                        Text(stringResource(R.string.transcription_settings_title))
                    }
                }
                is TranscriptPhase.Failed -> Row {
                    if (phase.error == TranscriptionError.Key) TextButton(onClick = { viewModel.close(); onGeminiSettings() }) {
                        Text(stringResource(R.string.transcription_settings_title))
                    }
                    TextButton(onClick = { viewModel.open(dialog.recording, retry = true) }) {
                        Text(stringResource(R.string.transcription_try_again))
                    }
                }
                else -> Unit
            }
        }
    )
}

@Composable
private fun CallNotesDialog(
    recordingName: String,
    phase: TranscriptPhase.Ready,
    showTranscript: Boolean,
    viewModel: RecordingTranscriptsViewModel,
    onGeminiSettings: () -> Unit
) {
    val context = LocalContext.current
    var transcriptSelected by rememberSaveable(recordingName, showTranscript) {
        mutableStateOf(showTranscript || phase.summary is SummaryPhase.Working)
    }
    val summary = phase.summary
    val savedSummary = summary as? SummaryPhase.Ready
    val displayedText = if (transcriptSelected) phase.text else savedSummary?.text
    val label = stringResource(if (transcriptSelected) R.string.transcription_tab_transcript else R.string.transcription_tab_summary)
    var copied by remember(transcriptSelected, displayedText) { mutableStateOf(false) }

    Dialog(
        onDismissRequest = viewModel::close,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            Modifier.padding(horizontal = 14.dp).widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(0.86f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(Modifier.padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 4.dp)) {
                Text(stringResource(R.string.transcription_view_notes), style = MaterialTheme.typography.headlineSmall)
                Text(
                    recordingName, Modifier.padding(top = 4.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                PrimaryTabRow(selectedTabIndex = if (transcriptSelected) 1 else 0) {
                    Tab(selected = !transcriptSelected, onClick = { transcriptSelected = false },
                        text = { Text(stringResource(R.string.transcription_tab_summary)) })
                    Tab(selected = transcriptSelected, onClick = { transcriptSelected = true },
                        text = { Text(stringResource(R.string.transcription_tab_transcript)) })
                }
                key(transcriptSelected) {
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!transcriptSelected && savedSummary != null) {
                            savedSummary.refreshError?.let { error ->
                                val message = error.summaryMessage(R.string.transcription_summary_refresh_error)
                                Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                            }
                            if (savedSummary.refreshError.opensKeySettings()) {
                                TextButton(onClick = { viewModel.close(); onGeminiSettings() }) {
                                    Text(stringResource(R.string.transcription_settings_title))
                                }
                            }
                            TextButton(onClick = { viewModel.generateSummary() }) {
                                Text(stringResource(R.string.transcription_summary_regenerate))
                            }
                        }
                        when {
                            displayedText != null -> SelectionContainer {
                                if (transcriptSelected) Text(displayedText, style = MaterialTheme.typography.bodyLarge)
                                else FormattedSummary(displayedText)
                            }
                            summary is SummaryPhase.Working -> {
                                Text(stringResource(R.string.transcription_summary_working))
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            summary is SummaryPhase.Failed -> Text(stringResource(
                                summary.error.summaryMessage(R.string.transcription_summary_error)
                            ))
                            summary is SummaryPhase.ConfirmGroq -> Text(stringResource(
                                if (summary.gemini) R.string.transcription_summary_consent_groq
                                else R.string.transcription_summary_consent_groq_only
                            ))
                            else -> Text(stringResource(R.string.transcription_summary_send_notice))
                        }
                    }
                }
                HorizontalDivider()
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = viewModel::close) { Text(stringResource(android.R.string.ok)) }
                    when {
                        displayedText != null -> TextButton(onClick = {
                            val clip = ClipData.newPlainText(label, displayedText)
                            clip.description.extras = PersistableBundle().apply {
                                putBoolean("android.content.extra.IS_SENSITIVE", true)
                            }
                            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                            copied = true
                        }) {
                            val action = if (transcriptSelected) R.string.transcription_copy else R.string.transcription_summary_copy
                            Text(stringResource(if (copied) R.string.transcription_copied else action))
                        }
                        summary is SummaryPhase.ConfirmGroq -> {
                            TextButton(onClick = viewModel::cancelSummaryConsent) {
                                Text(stringResource(android.R.string.cancel))
                            }
                            if (summary.gemini) {
                                TextButton(onClick = { viewModel.generateSummary(allowGroq = false) }) {
                                    Text(stringResource(R.string.transcription_summary_gemini_only))
                                }
                            }
                            TextButton(onClick = { viewModel.generateSummary(allowGroq = true) }) {
                                Text(stringResource(R.string.transcription_summary_send))
                            }
                        }
                        summary is SummaryPhase.Missing || summary is SummaryPhase.Failed -> {
                            if (summary is SummaryPhase.Failed && summary.error.opensKeySettings()) TextButton(onClick = {
                                viewModel.close()
                                onGeminiSettings()
                            }) { Text(stringResource(R.string.transcription_settings_title)) }
                            TextButton(onClick = { viewModel.generateSummary() }) {
                                Text(stringResource(if (summary is SummaryPhase.Missing) R.string.transcription_summary_generate
                                    else R.string.transcription_try_again))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun TranscriptionError?.opensKeySettings(): Boolean =
    this == TranscriptionError.Key || this == TranscriptionError.SummaryKey

private fun TranscriptionError.summaryMessage(providerMessage: Int): Int = when (this) {
    TranscriptionError.Provider -> providerMessage
    TranscriptionError.Incomplete -> R.string.transcription_error_summary_incomplete
    TranscriptionError.AudioTooLarge -> R.string.transcription_error_summary_size
    else -> message
}
