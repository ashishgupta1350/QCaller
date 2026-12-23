package com.kitsumed.shizucallrecorder.transcription

import android.app.Application
import android.util.LruCache
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.enterprise.Enterprise
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class TranscriptDialogState(val recording: SavedRecording, val phase: TranscriptPhase,
    val showTranscript: Boolean = false)

internal sealed interface TranscriptPhase {
    data object Loading : TranscriptPhase
    data object NeedsKey : TranscriptPhase
    data object SentToCrm : TranscriptPhase
    data class Confirm(val gemini: Boolean, val groq: Boolean) : TranscriptPhase
    data class Working(
        val part: Int = 0,
        val total: Int = 0,
        val stage: TranscriptionStage = TranscriptionStage.Gemini,
        val queued: Boolean = false
    ) : TranscriptPhase
    data class Ready(val text: String, val summary: SummaryPhase) : TranscriptPhase
    data class Failed(val error: TranscriptionError) : TranscriptPhase
}

internal sealed interface SummaryPhase {
    data object Missing : SummaryPhase
    data object Working : SummaryPhase
    data class Ready(val text: String, val refreshError: TranscriptionError? = null) : SummaryPhase
    data class Failed(val error: TranscriptionError) : SummaryPhase
    data class ConfirmGroq(val gemini: Boolean, val previous: SummaryPhase) : SummaryPhase
}

class RecordingTranscriptsViewModel(application: Application) : AndroidViewModel(application) {
    private data class SummaryRequest(val recording: SavedRecording, val language: SummaryLanguage)

    private val preferences = AppPreferences(application)
    private val keys = TranscriptionKeyStore(application)
    private val transcriptionConsent = application.getSharedPreferences("transcription_consent", 0)
    private val transcripts = TranscriptStore(application)
    private val summarizer = CallSummarizer()
    private val work = WorkManager.getInstance(application)
    private val selection = MutableStateFlow<TranscriptDialogState?>(null)
    private val summariesInProgress = mutableSetOf<SummaryRequest>()
    private val recentSummaries = LruCache<SummaryRequest, SummaryPhase>(32)
    private var job: Job? = null
    internal val dialog = selection.asStateFlow()

    internal fun open(recording: SavedRecording, showTranscript: Boolean = false, retry: Boolean = false) {
        watch(recording, showTranscript, ignoreFinished = retry)
    }

    internal fun close() {
        job?.cancel()
        selection.value = null
    }

    internal fun start() {
        val current = selection.value ?: return
        val consent = current.phase as? TranscriptPhase.Confirm ?: return
        transcriptionConsent.edit().apply {
            if (consent.gemini) putBoolean("gemini", true)
            if (consent.groq) {
                putBoolean("groq", true)
                putBoolean(GROQ_SUMMARY_CONSENT, true)
            }
        }.apply()
        selection.value = current.copy(phase = TranscriptPhase.Working())
        val request = TranscriptionWorker.request(current.recording, summaryLanguage(), consent.gemini, consent.groq)
        val enqueue = work.enqueueUniqueWork(TranscriptionWorker.workName(current.recording), ExistingWorkPolicy.KEEP, request)
        watch(current.recording, current.showTranscript, enqueue = enqueue)
    }

    private fun watch(
        recording: SavedRecording,
        showTranscript: Boolean,
        ignoreFinished: Boolean = false,
        enqueue: androidx.work.Operation? = null
    ) {
        job?.cancel()
        if (enqueue == null) selection.value = TranscriptDialogState(recording, TranscriptPhase.Loading, showTranscript)
        val summaryRequest = SummaryRequest(recording, summaryLanguage())
        job = viewModelScope.launch {
            try {
                enqueue?.let { withContext(Dispatchers.IO) { it.result.get() } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                selection.value = TranscriptDialogState(recording, TranscriptPhase.Failed(TranscriptionError.Storage))
                return@launch
            }
            work.getWorkInfosForUniqueWorkFlow(TranscriptionWorker.workName(recording)).collect { jobs ->
                val active = jobs.firstOrNull { !it.state.isFinished }
                val finished = jobs.firstOrNull { it.state.isFinished }.takeUnless { ignoreFinished }
                val base = withContext(Dispatchers.IO) { phaseFromDisk(summaryRequest, active, finished) }
                val phase = if (base is TranscriptPhase.Ready) {
                    val summary = when {
                        summaryRequest in summariesInProgress -> SummaryPhase.Working
                        base.summary is SummaryPhase.Working -> base.summary
                        else -> recentSummaries.get(summaryRequest) ?: base.summary
                    }
                    base.copy(summary = summary)
                } else base
                selection.value = TranscriptDialogState(recording, phase, showTranscript)
                // A transcription cancelled from its notification must not start again by itself.
                val cancelled = finished?.state == WorkInfo.State.CANCELLED
                if (!showTranscript && !ignoreFinished && !cancelled && enqueue == null && phase is TranscriptPhase.Confirm &&
                    (!phase.gemini || transcriptionConsent.getBoolean("gemini", false)) &&
                    (!phase.groq || (transcriptionConsent.getBoolean("groq", false) &&
                        transcriptionConsent.getBoolean(GROQ_SUMMARY_CONSENT, false)))
                ) start()
            }
        }
    }

    private fun phaseFromDisk(request: SummaryRequest, active: WorkInfo?, finished: WorkInfo?): TranscriptPhase {
        return try {
            val saved = transcripts.read(request.recording)
            if (!saved.isNullOrBlank()) {
                val summary = loadSummary(request)
                val progressLanguage = active?.progress?.getString(TranscriptionWorker.LANGUAGE)
                val summaryError = finished?.outputData?.takeIf {
                    it.getString(TranscriptionWorker.LANGUAGE) == request.language.name
                }?.getString(TranscriptionWorker.SUMMARY_ERROR).toTranscriptionError()
                val displayedSummary = when {
                    summary is SummaryPhase.Ready -> summary
                    active != null && (progressLanguage == null || progressLanguage == request.language.name) -> SummaryPhase.Working
                    summaryError != null -> SummaryPhase.Failed(summaryError)
                    else -> summary
                }
                TranscriptPhase.Ready(saved, displayedSummary)
            } else if (active != null) {
                TranscriptPhase.Working(
                    active.progress.getInt(TranscriptionWorker.PART, 0),
                    active.progress.getInt(TranscriptionWorker.TOTAL, 0),
                    if (active.progress.getString(TranscriptionWorker.STAGE) == TranscriptionStage.Groq.name)
                        TranscriptionStage.Groq else TranscriptionStage.Gemini,
                    queued = active.state == WorkInfo.State.ENQUEUED
                )
            } else if (finished?.state == WorkInfo.State.FAILED) {
                TranscriptPhase.Failed(finished.outputData.getString(TranscriptionWorker.ERROR).toTranscriptionError()
                    ?: TranscriptionError.Provider)
            } else if (Enterprise.isSentToCrm(getApplication<Application>(), request.recording.uri)) {
                // QCaller Enterprise transcribes calls sent to the CRM on the server.
                TranscriptPhase.SentToCrm
            } else {
                val configured = keys.read()
                val gemini = configured.gemini.isNotEmpty()
                val groq = configured.groq != null
                if (gemini || groq) TranscriptPhase.Confirm(gemini, groq) else TranscriptPhase.NeedsKey
            }
        } catch (_: Exception) {
            TranscriptPhase.Failed(TranscriptionError.Storage)
        }
    }

    private fun String?.toTranscriptionError() = TranscriptionError.entries.firstOrNull { it.name == this }

    internal fun generateSummary(allowGroq: Boolean? = null) {
        val current = selection.value ?: return
        val ready = current.phase as? TranscriptPhase.Ready ?: return
        if (ready.summary is SummaryPhase.Working || (allowGroq != null && ready.summary !is SummaryPhase.ConfirmGroq)) return
        val previous = (ready.summary as? SummaryPhase.ConfirmGroq)?.previous ?: ready.summary
        val request = SummaryRequest(current.recording, summaryLanguage())
        viewModelScope.launch {
            val configured = try {
                readKeys()
            } catch (error: TranscriptionException) {
                if (selection.value == current) {
                    val failure = (previous as? SummaryPhase.Ready)?.copy(refreshError = error.error)
                        ?: SummaryPhase.Failed(error.error)
                    selection.value = current.copy(phase = ready.copy(summary = failure))
                }
                return@launch
            }
            if (selection.value != current) return@launch
            if (allowGroq == true) transcriptionConsent.edit().putBoolean(GROQ_SUMMARY_CONSENT, true).apply()
            if (allowGroq == null && configured.groq != null &&
                !transcriptionConsent.getBoolean(GROQ_SUMMARY_CONSENT, false)) {
                selection.value = current.copy(phase = ready.copy(summary = SummaryPhase.ConfirmGroq(
                    configured.gemini.isNotEmpty(), previous
                )))
            } else {
                val authorized = if (allowGroq == false) configured.copy(groq = null) else configured
                launchSummary(request, ready.text, authorized, previous = previous as? SummaryPhase.Ready)
            }
        }
    }

    internal fun cancelSummaryConsent() {
        val current = selection.value ?: return
        val ready = current.phase as? TranscriptPhase.Ready ?: return
        val consent = ready.summary as? SummaryPhase.ConfirmGroq ?: return
        selection.value = current.copy(phase = ready.copy(summary = consent.previous))
    }

    private fun summaryLanguage(): SummaryLanguage =
        if (preferences.summarizeInSpokenLanguage()) SummaryLanguage.Spoken else SummaryLanguage.English

    private fun loadSummary(request: SummaryRequest): SummaryPhase = try {
        val saved = transcripts.readSummary(request.recording, request.language)
        if (saved.isNullOrBlank()) SummaryPhase.Missing else SummaryPhase.Ready(saved)
    } catch (_: Exception) {
        SummaryPhase.Failed(TranscriptionError.Storage)
    }

    private suspend fun readKeys(): TranscriptionKeys = withContext(Dispatchers.IO) {
        try {
            keys.read()
        } catch (_: Exception) {
            throw TranscriptionException(TranscriptionError.Storage)
        }
    }

    // The summary has already been authorized. Keep it running if the user dismisses the dialog.
    private fun launchSummary(
        request: SummaryRequest,
        text: String,
        authorizedKeys: TranscriptionKeys,
        previous: SummaryPhase.Ready? = null
    ) {
        if (!summariesInProgress.add(request)) return
        selection.value = selection.value?.copy(phase = TranscriptPhase.Ready(text, SummaryPhase.Working))
        viewModelScope.launch {
            try {
                val result = createSummary(request, text, authorizedKeys)
                val summary = if (result is SummaryPhase.Failed && previous != null) {
                    previous.copy(refreshError = result.error)
                } else result
                recentSummaries.put(request, summary)
                val current = selection.value
                if (current?.recording == request.recording && current.phase is TranscriptPhase.Ready &&
                    current.phase.summary == SummaryPhase.Working && summaryLanguage() == request.language) {
                    selection.value = current.copy(phase = TranscriptPhase.Ready(text, summary))
                }
            } finally {
                summariesInProgress.remove(request)
            }
        }
    }

    private suspend fun createSummary(
        request: SummaryRequest,
        text: String,
        authorizedKeys: TranscriptionKeys
    ): SummaryPhase {
        return try {
            val summaryText = summarizer.summarize(text, request.language, authorizedKeys)
            withContext(Dispatchers.IO) {
                ensureActive()
                try {
                    transcripts.saveSummary(request.recording, request.language, summaryText)
                } catch (_: Exception) {
                    throw TranscriptionException(TranscriptionError.Storage)
                }
            }
            SummaryPhase.Ready(summaryText)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expected: TranscriptionException) {
            SummaryPhase.Failed(expected.error)
        } catch (_: Exception) {
            SummaryPhase.Failed(TranscriptionError.Provider)
        }
    }
}

private const val GROQ_SUMMARY_CONSENT = "groq_summary"
