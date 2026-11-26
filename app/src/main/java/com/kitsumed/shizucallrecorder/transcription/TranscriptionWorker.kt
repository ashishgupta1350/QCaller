package com.kitsumed.shizucallrecorder.transcription

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.kitsumed.shizucallrecorder.MainActivity
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val ACTION_OPEN_TRANSCRIPT = "com.callarchive.phone.OPEN_TRANSCRIPT"
internal const val EXTRA_TRANSCRIPT_ID = "transcript_id"

class TranscriptionWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val uri = inputData.getString("uri") ?: return@withContext Result.failure()
        val name = inputData.getString("name") ?: return@withContext Result.failure()
        val recording = SavedRecording(Uri.parse(uri), name, inputData.getLong("modified", 0),
            inputData.getString("mime").orEmpty())
        val language = SummaryLanguage.entries.firstOrNull { it.name == inputData.getString("language") }
            ?: SummaryLanguage.English
        val store = TranscriptStore(applicationContext)
        val transcriber = CallTranscriber(applicationContext)
        val summarizer = CallSummarizer()
        val allowGroqSummary = inputData.getBoolean("summaryGroq", false)
        val keys = try {
            TranscriptionKeyStore(applicationContext).read()
        } catch (_: Exception) {
            return@withContext Result.failure(workDataOf(ERROR to TranscriptionError.Storage.name))
        }
        val gemini = keys.gemini.takeIf { inputData.getBoolean("gemini", false) }.orEmpty()
        val audioKeys = TranscriptionKeys(gemini, keys.groq.takeIf { inputData.getBoolean("groq", false) })
        val summaryKeys = TranscriptionKeys(gemini, keys.groq.takeIf { allowGroqSummary })
        startForegroundProgress()
        try {
            val text = storage { store.read(recording) } ?: transcriber.transcribe(recording, audioKeys) { part, total, stage ->
                setProgress(workDataOf(PART to part, TOTAL to total, STAGE to stage.name))
            }.also {
                ensureActive()
                storage { store.save(recording, it) }
            }
            store.clearParts(recording)
            setProgress(workDataOf(READY to true, LANGUAGE to language.name))
            showTranscriptReady(applicationContext, recording)
            val summaryError = try {
                if (storage { store.readSummary(recording, language) }.isNullOrBlank()) {
                    val summary = summarizer.summarize(text, language, summaryKeys)
                    ensureActive()
                    storage { store.saveSummary(recording, language, summary) }
                }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: TranscriptionException) {
                error.error
            } catch (_: Exception) {
                TranscriptionError.Provider
            }
            Result.success(workDataOf(SUMMARY_ERROR to summaryError?.name, LANGUAGE to language.name))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: TranscriptionException) {
            if (error.error in setOf(TranscriptionError.Network, TranscriptionError.Timeout) && runAttemptCount < 2) Result.retry()
            else Result.failure(workDataOf(ERROR to error.error.name))
        } catch (_: Exception) {
            Result.failure(workDataOf(ERROR to TranscriptionError.Provider.name))
        }
    }

    private suspend fun startForegroundProgress() {
        val context = applicationContext
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(WORK_CHANNEL, context.getString(R.string.transcript_work_channel),
                NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(context, WORK_CHANNEL)
            .setSmallIcon(R.drawable.ic_qcaller_transcript)
            .setContentTitle(context.getString(R.string.transcript_work_running))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, context.getString(android.R.string.cancel),
                WorkManager.getInstance(context).createCancelPendingIntent(id))
            .build()
        try {
            setForeground(ForegroundInfo(id.hashCode() and Int.MAX_VALUE, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
        } catch (_: IllegalStateException) {
            // A queued job may start when Android disallows foreground services.
            Log.w(TRANSCRIPTION_LOG, "Foreground progress is unavailable for this run")
        }
    }

    private fun <T> storage(block: () -> T): T = try {
        block()
    } catch (_: java.io.IOException) {
        throw TranscriptionException(TranscriptionError.Storage)
    }

    internal companion object {
        private const val WORK_CHANNEL = "transcription_progress"
        const val PART = "part"
        const val TOTAL = "total"
        const val STAGE = "stage"
        const val READY = "ready"
        const val LANGUAGE = "language"
        const val ERROR = "error"
        const val SUMMARY_ERROR = "summaryError"

        fun workName(recording: SavedRecording) = "transcription.${TranscriptStore.id(recording)}"

        fun request(recording: SavedRecording, language: SummaryLanguage, gemini: Boolean, groq: Boolean) =
            OneTimeWorkRequestBuilder<TranscriptionWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(
                    "uri" to recording.uri.toString(), "name" to recording.name, "modified" to recording.modified,
                    "mime" to recording.mimeType, "language" to language.name, "gemini" to gemini, "groq" to groq,
                    "summaryGroq" to groq
                ))
                .build()
    }
}

private const val TRANSCRIPT_CHANNEL = "transcript_ready"

@SuppressLint("MissingPermission")
private fun showTranscriptReady(context: Context, recording: SavedRecording) {
    val manager = NotificationManagerCompat.from(context)
    if (!manager.areNotificationsEnabled()) return
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(TRANSCRIPT_CHANNEL, context.getString(R.string.transcript_notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT)
    )
    val id = TranscriptStore.id(recording)
    val intent = Intent(context, MainActivity::class.java)
        .setAction(ACTION_OPEN_TRANSCRIPT)
        .setData(Uri.Builder().scheme("qcaller").authority("transcript").appendPath(id).build())
        .putExtra(EXTRA_TRANSCRIPT_ID, id)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val open = PendingIntent.getActivity(context, 0, intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val title = context.getString(R.string.transcript_notification_ready)
    val public = NotificationCompat.Builder(context, TRANSCRIPT_CHANNEL)
        .setSmallIcon(R.drawable.ic_qcaller_transcript)
        .setContentTitle(title)
        .setContentIntent(open)
        .build()
    val notification = NotificationCompat.Builder(context, TRANSCRIPT_CHANNEL)
        .setSmallIcon(R.drawable.ic_qcaller_transcript)
        .setContentTitle(title)
        .setContentText(recording.name.substringBeforeLast('.'))
        .setContentIntent(open)
        .addAction(R.drawable.ic_qcaller_transcript, context.getString(R.string.transcript_notification_open), open)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setCategory(NotificationCompat.CATEGORY_STATUS)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(public)
        .build()
    try {
        manager.notify(id, 0, notification)
    } catch (_: SecurityException) {
        // Notification access may have changed while the transcript was being saved.
    }
}
