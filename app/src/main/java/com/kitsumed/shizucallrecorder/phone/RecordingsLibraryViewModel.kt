package com.kitsumed.shizucallrecorder.phone

import android.app.Application
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.AtomicFile
import android.util.LruCache
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.system.storage.RecordingChange
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal data class RecordingsLibrary(
    val files: List<SavedRecording> = emptyList(),
    val loading: Boolean = true,
    val folderUnavailable: Boolean = false
)

class RecordingsLibraryViewModel(application: Application) : AndroidViewModel(application) {
    private sealed interface Request {
        data class Refresh(val force: Boolean) : Request
        data class FileChanged(val change: RecordingChange) : Request
    }

    private val preferences = AppPreferences(application)
    private val index = RecordingsIndex(application)
    private val requests = Channel<Request>(Channel.UNLIMITED)
    private val state = MutableStateFlow(RecordingsLibrary())
    internal val library = state.asStateFlow()

    // Only the request consumer mutates the index snapshots.
    private val snapshots = linkedMapOf<Uri?, List<SavedRecording>>()
    private val checkedAt = mutableMapOf<Uri?, Long>()
    private val unavailable = mutableSetOf<Uri>()
    private var sources = emptyList<Uri?>()
    private val durationCache = LruCache<SavedRecording, Long>(512)
    private val durationDispatcher = Dispatchers.IO.limitedParallelism(2)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            for (request in requests) {
                when (request) {
                    is Request.Refresh -> refreshSources(application, request.force)
                    is Request.FileChanged -> updateRecording(application, request.change)
                }
            }
        }
        viewModelScope.launch {
            RecordingStorage.changes.collect { requests.send(Request.FileChanged(it)) }
        }
    }

    internal fun refresh(force: Boolean = false) {
        requests.trySend(Request.Refresh(force))
    }

    internal suspend fun duration(recording: SavedRecording): Long? {
        durationCache.get(recording)?.let { return it.takeIf { millis -> millis > 0 } }
        return withContext(durationDispatcher) {
            val millis = durationCache.get(recording) ?: runCatching {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(getApplication<Application>(), recording.uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                }
            }.getOrNull().let { it ?: 0L }.also { durationCache.put(recording, it) }
            millis.takeIf { it > 0 }
        }
    }

    private fun refreshSources(context: Context, force: Boolean) {
        val selected = listOf(null, preferences.getRecordingFolderUri(), preferences.getPhoneRecordingFolderUri()).distinct()
        if (selected != sources) {
            val removed = sources - selected.toSet()
            removed.forEach { source ->
                snapshots.remove(source)
                checkedAt.remove(source)
                source?.let(unavailable::remove)
                index.remove(source)
            }
            val grants = runCatching {
                context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }
            }.getOrDefault(emptyList())
            (selected - sources.toSet()).forEach { source ->
                if (source == null || source in grants) {
                    index.read(source)?.let { snapshots[source] = it }
                }
            }
            sources = selected
            publish(loading = snapshots.isEmpty())
        }
        for (source in sources) {
            val last = checkedAt[source]
            if (!force && last != null && SystemClock.elapsedRealtime() - last < REFRESH_INTERVAL_MS) continue
            val result = runCatching {
                if (source == null) RecordingStorage.listLocal(context) else RecordingStorage.listFolder(context, source)
            }
            checkedAt[source] = SystemClock.elapsedRealtime()
            result.onSuccess { rows ->
                val recovered = source != null && unavailable.remove(source)
                if (snapshots[source] != rows) {
                    snapshots[source] = rows
                    publishWhileScanning()
                    index.write(source, rows)
                } else if (recovered) {
                    publishWhileScanning()
                }
            }.onFailure { error ->
                if (source != null) {
                    unavailable.add(source)
                    if (error is SecurityException) {
                        snapshots.remove(source)
                        index.remove(source)
                    }
                    publishWhileScanning()
                }
            }
        }
        if (state.value.loading) publish()
    }

    private fun updateRecording(context: Context, change: RecordingChange) {
        val identity = RecordingStorage.identity(change.uri)
        val isLocal = change.uri.authority == "${context.packageName}.recordings"
        val treeId = if (isLocal) null else runCatching { DocumentsContract.getTreeDocumentId(change.uri) }.getOrNull()
        val recording = if (change.deleted) null else runCatching {
            RecordingStorage.readRecording(context, change.uri)
        }.getOrNull() ?: return

        var changed = false
        for (source in sources) {
            val rows = snapshots[source] ?: continue
            val matches = if (source == null) {
                isLocal
            } else {
                treeId != null && source.authority == change.uri.authority &&
                    runCatching { DocumentsContract.getTreeDocumentId(source) }.getOrNull() == treeId
            }
            val existing = rows.indexOfFirst { RecordingStorage.identity(it.uri) == identity }
            if (existing < 0 && (change.deleted || !matches)) continue
            val updated = rows.toMutableList()
            if (existing >= 0) updated.removeAt(existing)
            if (recording != null) updated.add(recording)
            if (updated != rows) {
                snapshots[source] = updated
                changed = true
                index.write(source, updated)
            }
        }
        if (changed) publish()
    }

    private fun publishWhileScanning() = publish(loading = sources.any { it !in checkedAt })

    private fun publish(loading: Boolean = false) {
        val files = sources.asSequence().flatMap { snapshots[it].orEmpty() }
            .distinctBy { RecordingStorage.identity(it.uri) }
            .sortedWith(compareByDescending<SavedRecording> { it.modified }.thenByDescending { it.name })
            .toList()
        state.value = RecordingsLibrary(files, loading, unavailable.isNotEmpty())
    }

    private companion object {
        const val REFRESH_INTERVAL_MS = 30_000L
    }
}

private class RecordingsIndex(context: Context) {
    private val directory = File(context.noBackupFilesDir, "recording-index")

    fun read(source: Uri?): List<SavedRecording>? = runCatching {
        val file = fileFor(source)
        if (!file.baseFile.isFile) return null
        val rows = JSONArray(file.readFully().toString(Charsets.UTF_8))
        List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            SavedRecording(Uri.parse(row.getString(0)), row.getString(1), row.getLong(2), row.getString(3))
        }
    }.getOrNull()

    fun write(source: Uri?, rows: List<SavedRecording>) {
        runCatching {
            val entries = JSONArray()
            rows.forEach { entries.put(JSONArray().put(it.uri.toString()).put(it.name).put(it.modified).put(it.mimeType)) }
            val file = fileFor(source)
            val output = file.startWrite()
            try {
                output.write(entries.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        }
    }

    fun remove(source: Uri?) = fileFor(source).delete()

    private fun fileFor(source: Uri?): AtomicFile {
        val name = if (source == null) "local" else MessageDigest.getInstance("SHA-256")
            .digest(source.toString().toByteArray()).joinToString("") { "%02x".format(it) }
        return AtomicFile(File(directory, "$name.json"))
    }
}
