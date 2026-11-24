package com.kitsumed.shizucallrecorder.transcription

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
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
        val keys = try {
            TranscriptionKeyStore(applicationContext).read().let {
                TranscriptionKeys(it.gemini.takeIf { inputData.getBoolean("gemini", false) }.orEmpty(),
                    it.groq.takeIf { inputData.getBoolean("groq", false) })
            }
        } catch (_: Exception) {
            return@withContext Result.failure(workDataOf(ERROR to TranscriptionError.Storage.name))
        }
        try {
            val text = storage { store.read(recording) } ?: transcriber.transcribe(recording, keys) { part, total, stage ->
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
                    val summary = transcriber.summarize(text, language, keys.gemini)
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
            if (error.error == TranscriptionError.Network && runAttemptCount < 2) Result.retry()
            else Result.failure(workDataOf(ERROR to error.error.name))
        } catch (_: Exception) {
            Result.failure(workDataOf(ERROR to TranscriptionError.Provider.name))
        }
    }

    private fun <T> storage(block: () -> T): T = try {
        block()
    } catch (_: java.io.IOException) {
        throw TranscriptionException(TranscriptionError.Storage)
    }

    internal companion object {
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
                    "mime" to recording.mimeType, "language" to language.name, "gemini" to gemini, "groq" to groq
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
