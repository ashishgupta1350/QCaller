package com.kitsumed.shizucallrecorder.system.storage

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.kitsumed.shizucallrecorder.drive.DriveBackup
import com.kitsumed.shizucallrecorder.utils.AppLogger
import java.io.File
import java.io.IOException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class RecordingFileProvider : FileProvider()

internal data class SavedRecording(val uri: Uri, val name: String, val modified: Long, val mimeType: String)
internal data class RecordingChange(val uri: Uri, val deleted: Boolean)

internal object RecordingStorage {
    private val changesFlow = MutableSharedFlow<RecordingChange>(extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes = changesFlow.asSharedFlow()

    fun recordingFinished(context: Context, uri: Uri) {
        changesFlow.tryEmit(RecordingChange(uri, deleted = false))
        DriveBackup.recordingSaved(context, uri)
    }

    fun localDirectory(context: Context): File = File(context.filesDir, "recordings")

    fun prepare(context: Context): Boolean {
        val folder = localDirectory(context)
        if (!folder.isDirectory) folder.mkdirs()
        return folder.isDirectory && folder.canWrite()
    }

    fun uri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.recordings", file)

    fun identity(uri: Uri): String = if (uri.pathSegments.firstOrNull() in listOf("document", "tree")) {
        runCatching { "${uri.authority}/${DocumentsContract.getDocumentId(uri)}" }.getOrDefault(uri.toString())
    } else uri.toString()

    fun create(context: Context, customFolder: Uri?, path: String, mimeType: String): SafHelper.SafResult? {
        if (customFolder != null) {
            runCatching { SafHelper.createAudioFile(context, customFolder, path, mimeType) }
                .onFailure { AppLogger.w("Custom recording folder unavailable. Using app storage.", it) }
                .getOrNull()?.let { return it }
        }
        return runCatching { createLocal(context, path) }
            .onFailure { AppLogger.e("Could not create a local recording file", it) }
            .getOrNull()
    }

    private fun createLocal(context: Context, path: String): SafHelper.SafResult? {
        if (!prepare(context)) return null
        val root = localDirectory(context).canonicalFile
        val requested = File(root, path.trimStart('/')).canonicalFile
        if (!requested.path.startsWith(root.path + File.separator)) return null
        val parent = requested.parentFile ?: return null
        if (!parent.isDirectory && !parent.mkdirs()) return null

        for (copy in 0..100) {
            val file = if (copy == 0) requested else {
                File(parent, "${requested.nameWithoutExtension}_$copy.${requested.extension}")
            }
            if (!file.createNewFile()) continue
            try {
                val uri = uri(context, file)
                val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
                return SafHelper.SafResult(uri, descriptor, file.name)
            } catch (error: Exception) {
                file.delete()
                throw error
            }
        }
        return null
    }

    fun length(context: Context, uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L } ?: 0L
    }.getOrDefault(0L)

    fun delete(context: Context, uri: Uri): Boolean {
        val deleted = if (uri.authority == "${context.packageName}.recordings") {
            context.contentResolver.delete(uri, null, null) > 0
        } else {
            DocumentFile.fromSingleUri(context, uri)?.delete() == true
        }
        if (deleted) changesFlow.tryEmit(RecordingChange(uri, deleted = true))
        return deleted
    }

    fun listLocal(context: Context): List<SavedRecording> = localDirectory(context).walkTopDown()
        .mapNotNull { file -> localRecording(context, file) }.toList()

    fun readRecording(context: Context, uri: Uri): SavedRecording? {
        if (uri.authority == "${context.packageName}.recordings") {
            val path = uri.pathSegments.drop(1).joinToString("/")
            val root = localDirectory(context).canonicalFile
            val file = File(root, path).canonicalFile
            if (!file.toPath().startsWith(root.toPath())) return null
            return localRecording(context, file)
        }
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)
        return context.contentResolver.query(uri, columns, null, null, null)?.use {
            if (!it.moveToFirst() || (!it.isNull(3) && it.getLong(3) <= 0)) return@use null
            val name = it.getString(0) ?: return@use null
            val mime = audioMime(name, it.getString(1)) ?: return@use null
            SavedRecording(uri, name, it.getLong(2), mime)
        }
    }

    private fun localRecording(context: Context, file: File): SavedRecording? {
        if (!file.isFile || file.length() <= 0) return null
        val mime = audioMime(file.name, null) ?: return null
        return SavedRecording(uri(context, file), file.name, file.lastModified(), mime)
    }

    fun listFolder(context: Context, folder: Uri): List<SavedRecording> {
        val pending = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        val files = mutableListOf<SavedRecording>()
        pending.add(DocumentsContract.getTreeDocumentId(folder))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, id)
            val cursor = context.contentResolver.query(children, columns, null, null, null)
                ?: throw IOException("Recording folder unavailable")
            cursor.use {
                while (it.moveToNext()) {
                    val childId = it.getString(0) ?: continue
                    val mime = it.getString(2)
                    if (mime == Document.MIME_TYPE_DIR) {
                        pending.add(childId)
                        continue
                    }
                    val name = it.getString(1) ?: continue
                    val audio = audioMime(name, mime) ?: continue
                    if (!it.isNull(4) && it.getLong(4) <= 0) continue
                    files.add(SavedRecording(
                        DocumentsContract.buildDocumentUriUsingTree(folder, childId), name, it.getLong(3), audio
                    ))
                }
            }
        }
        return files
    }

    fun audioMime(name: String, reported: String?): String? {
        if (reported?.startsWith("audio/") == true) return reported
        return when (val extension = name.substringAfterLast('.', "").lowercase()) {
            "ogg", "opus" -> "audio/ogg"
            "3gp", "amr" -> "audio/3gpp"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.takeIf { it.startsWith("audio/") }
        }
    }
}
