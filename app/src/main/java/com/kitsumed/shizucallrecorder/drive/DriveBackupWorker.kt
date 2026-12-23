package com.kitsumed.shizucallrecorder.drive

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.telecom.TelecomManager
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.tasks.Tasks
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.utils.AppLogger
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class DriveBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = DriveBackupStore.get(applicationContext)
        val destination = store.destination() ?: return@withContext Result.success()
        val preferences = AppPreferences(applicationContext)
        val resolver = applicationContext.contentResolver
        val client = Identity.getAuthorizationClient(applicationContext)
        var api: DriveApi? = null
        var token: String? = null
        try {
            while (store.destination() == destination) {
                ensureActive()
                val pending = store.next(destination) ?: break
                if (pending.sourceFolder != null && pending.sourceFolder != preferences.getPhoneRecordingFolderUri()?.toString()) {
                    store.dropPending(pending.rowId)
                    continue
                }
                val recording = try {
                    val name = resolver.query(pending.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    val mime = name?.let { RecordingStorage.audioMime(it, resolver.getType(pending.uri)) }
                    if (name == null || mime == null) null else {
                        resolver.openInputStream(pending.uri)?.use { source ->
                            val sha256 = MessageDigest.getInstance("SHA-256")
                            val buffer = ByteArray(64 * 1024)
                            var length = 0L
                            while (true) {
                                ensureActive()
                                val bytes = source.read(buffer)
                                if (bytes < 0) break
                                sha256.update(buffer, 0, bytes)
                                length += bytes
                            }
                            val checksum = sha256.digest().joinToString("") { "%02x".format(it) }
                            if (length > 0) BackupFile(name, mime, length, checksum) else null
                        }
                    }
                } catch (_: FileNotFoundException) {
                    null
                } catch (missing: IllegalArgumentException) {
                    if (!isGone(pending, preferences)) throw missing
                    null
                }
                if (recording == null) {
                    store.unavailable(pending.rowId)
                    continue
                }
                if (api == null) {
                    val auth = Tasks.await(client.authorize(driveAuthorization(destination.account)), 35, TimeUnit.SECONDS)
                    token = auth.accessToken
                    if (auth.hasResolution() || token.isNullOrBlank()) {
                        store.setError(destination, applicationContext.getString(R.string.drive_reconnect_error))
                        return@withContext Result.success()
                    }
                    api = DriveApi(token)
                }
                val drive = checkNotNull(api)
                val sameContent = drive.containsRecording(destination.id, recording.name, recording.checksum, recording.length)
                if (!sameContent) {
                    val id = pending.remoteId ?: drive.generateFileId().also { store.saveRemoteId(pending.rowId, it) }
                    ensureActive()
                    if (store.destination() != destination) return@withContext Result.success()
                    if (pending.sourceFolder != null && pending.sourceFolder != preferences.getPhoneRecordingFolderUri()?.toString()) {
                        store.dropPending(pending.rowId)
                        continue
                    }
                    val source = try {
                        resolver.openInputStream(pending.uri)
                    } catch (_: FileNotFoundException) {
                        null
                    } catch (missing: IllegalArgumentException) {
                        if (!isGone(pending, preferences)) throw missing
                        null
                    }
                    if (source == null) {
                        store.unavailable(pending.rowId)
                        continue
                    }
                    source.use {
                        drive.upload(id, destination.id, recording.name, recording.mime, recording.length, recording.checksum, it)
                    }
                }
                store.uploaded(pending.rowId, alreadyBackedUp = sameContent)
                DriveBackup.removeTestRecording(applicationContext, pending.uri)
            }
            if (store.destination() == destination) store.setError(destination, null)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            if (store.destination() != destination) return@withContext Result.success()
            val message = when (error) {
                is DriveApi.HttpError -> when {
                    error.reason == "storageQuotaExceeded" -> R.string.drive_quota_error
                    error.status == 401 -> {
                        token?.let { client.clearToken(ClearTokenRequest.builder().setToken(it).build()) }
                        R.string.drive_retry_error
                    }
                    error.status == 404 ||
                        (error.status == 403 && error.reason !in setOf("rateLimitExceeded", "userRateLimitExceeded")) ->
                        R.string.drive_reconnect_error
                    else -> R.string.drive_retry_error
                }
                is SecurityException -> R.string.drive_storage_error
                else -> R.string.drive_retry_error
            }
            store.setError(destination, applicationContext.getString(message))
            if (message == R.string.drive_retry_error || message == R.string.drive_quota_error) Result.retry()
            else Result.success()
        }
    }

    /** Android reports a deleted or renamed file in a linked folder as an illegal argument, but also a folder it can't read. */
    private fun isGone(pending: DriveBackupStore.Pending, preferences: AppPreferences): Boolean {
        val folder = pending.sourceFolder?.toUri() ?: preferences.getRecordingFolderUri() ?: return true
        return runCatching { RecordingStorage.listFolder(applicationContext, folder) }.isSuccess
    }

    private data class BackupFile(val name: String, val mime: String, val length: Long, val checksum: String)
}

internal object DriveBackup {
    private const val UPLOAD_WORK = "qcaller-drive-upload"
    private const val RECOVERY_WORK = "qcaller-drive-discover"
    private const val LINKED_RECORDING_WORK = "qcaller-drive-after-call"
    private const val TEST_DIRECTORY = "drive-diagnostics"
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun restore(context: Context) {
        val manager = WorkManager.getInstance(context)
        // Older installs target a different folder and use a separate work chain.
        listOf("call-archive-drive-upload", "call-archive-drive-recovery", "call-archive-drive-after-call")
            .forEach { manager.cancelUniqueWork(it) }
    }

    fun recordingSaved(context: Context, uri: Uri) {
        runCatching {
            val store = DriveBackupStore.get(context)
            val destination = store.destination() ?: return
            if (store.enqueue(uri, destination)) requestSync(context, append = true)
        }.onFailure { AppLogger.w("Could not queue the recorded call for Drive backup", it) }
    }

    fun requestSync(context: Context, append: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<DriveBackupWorker>().setConstraints(online).build()
        val manager = WorkManager.getInstance(context)
        val policy = when {
            !append -> ExistingWorkPolicy.KEEP
            // Appending behind a run that waits to retry would wait with it (up to hours), so only a live run is appended to.
            manager.getWorkInfosForUniqueWork(UPLOAD_WORK).get().any { it.state == WorkInfo.State.RUNNING } ->
                ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }
        manager.enqueueUniqueWork(UPLOAD_WORK, policy, request)
    }

    fun connect(context: Context, destination: DriveDestination) {
        val store = DriveBackupStore.get(context)
        val previous = store.destination()
        if (previous != null && (previous.account != destination.account || previous.id != destination.id)) disconnect(context)
        store.connect(destination)
        val periodic = PeriodicWorkRequestBuilder<DriveBackupRecovery>(15, TimeUnit.MINUTES)
            .setConstraints(online)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(RECOVERY_WORK, ExistingPeriodicWorkPolicy.KEEP, periodic)
        requestSync(context, append = true)
    }

    fun disconnect(context: Context) {
        DriveBackupStore.get(context).disconnect()
        val manager = WorkManager.getInstance(context)
        listOf(UPLOAD_WORK, RECOVERY_WORK, LINKED_RECORDING_WORK).forEach { manager.cancelUniqueWork(it) }
    }

    fun scanAfterCall(context: Context) {
        if (AppPreferences(context).getPhoneRecordingFolderUri() == null) return
        runCatching {
            if (DriveBackupStore.get(context).destination() == null) return
            val request = OneTimeWorkRequestBuilder<DriveBackupRecovery>()
                .setInitialDelay(3, TimeUnit.MINUTES)
                .setConstraints(online)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(LINKED_RECORDING_WORK, ExistingWorkPolicy.KEEP, request)
        }.onFailure { AppLogger.w("Could not schedule a scan of the phone recording folder", it) }
    }

    fun queueTestRecording(context: Context) {
        val store = DriveBackupStore.get(context)
        val destination = checkNotNull(store.destination())
        val parent = File(context.filesDir, "$TEST_DIRECTORY/${UUID.randomUUID()}")
        if (!parent.mkdirs()) throw IOException("Could not create a test recording")
        val file = File(parent, "QCaller backup test.wav")
        try {
            file.writeBytes(testWav())
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.recordings", file)
            check(store.enqueue(uri, destination))
        } catch (error: Exception) {
            file.delete()
            parent.delete()
            throw error
        }
        requestSync(context, append = true)
    }

    fun removeTestRecording(context: Context, uri: Uri) {
        if (uri.authority != "${context.packageName}.recordings" || uri.pathSegments.firstOrNull() != TEST_DIRECTORY) return
        runCatching {
            context.contentResolver.delete(uri, null, null)
            val id = uri.pathSegments[1]
            if (UUID.fromString(id).toString() == id) File(context.filesDir, "$TEST_DIRECTORY/$id").delete()
        }.onFailure { AppLogger.w("Could not clean up a Drive test file") }
    }

    private fun testWav(): ByteArray {
        val sampleRate = 16_000
        val frames = sampleRate
        val dataSize = frames * 2
        val wav = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVEfmt ".toByteArray())
        wav.putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        wav.put("data".toByteArray()).putInt(dataSize)
        for (frame in 0 until frames) {
            wav.putShort((sin(2 * Math.PI * 440 * frame / sampleRate) * 2500).toInt().toShort())
        }
        return wav.array()
    }
}

class DriveBackupRecovery(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = DriveBackupStore.get(applicationContext)
        val destination = store.destination() ?: return@withContext Result.success()
        val preferences = AppPreferences(applicationContext)
        val folder = preferences.getPhoneRecordingFolderUri()
        val inCall = try {
            applicationContext.getSystemService(TelecomManager::class.java).isInCall
        } catch (_: SecurityException) {
            false
        }
        if (folder != null && !inCall) {
            val after = maxOf(destination.connectedAt, preferences.getPhoneRecordingsLinkedAt())
            val before = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(2)
            try {
                for (recording in RecordingStorage.listFolder(applicationContext, folder)) {
                    ensureActive()
                    if (folder != preferences.getPhoneRecordingFolderUri()) break
                    if (recording.modified in after..before) {
                        store.enqueue(recording.uri, destination, folder, recording.modified)
                    }
                }
                if (store.next(destination) == null) store.setError(destination, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AppLogger.w("Could not scan the linked phone recording folder for Drive backup")
                store.setError(destination, applicationContext.getString(R.string.drive_storage_error))
            }
        }
        if (store.next(destination) != null) DriveBackup.requestSync(applicationContext)
        Result.success()
    }
}
