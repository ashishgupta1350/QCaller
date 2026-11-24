package com.kitsumed.shizucallrecorder.drive

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.util.Base64
import androidx.core.net.toUri
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal class DriveBackupStore private constructor(context: Context) :
    SQLiteOpenHelper(context, "drive_backup.db", null, 2) {

    data class Pending(val rowId: Long, val uri: Uri, val remoteId: String?, val sourceFolder: String?)
    data class Status(
        val folder: DriveDestination?,
        val pending: Int = 0,
        val uploaded: Int = 0,
        val unavailable: Int = 0,
        val duplicates: Int = 0,
        val error: String? = null
    )

    val revisions = MutableStateFlow(0)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE destination (id INTEGER PRIMARY KEY, account TEXT NOT NULL, folder TEXT NOT NULL, name TEXT NOT NULL, connected_at INTEGER NOT NULL)")
        db.execSQL("""
            CREATE TABLE uploads (
                id INTEGER PRIMARY KEY, account TEXT NOT NULL, folder TEXT NOT NULL, uri TEXT NOT NULL,
                mime TEXT NOT NULL, remote_id TEXT, state INTEGER NOT NULL DEFAULT 0, source_key TEXT, source_folder TEXT
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX upload_queue ON uploads (account, folder, state, id)")
        createSourceIndex(db)
        db.execSQL("CREATE TABLE errors (account TEXT NOT NULL, folder TEXT NOT NULL, message TEXT NOT NULL, PRIMARY KEY (account, folder))")
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        if (from < 2) {
            db.execSQL("ALTER TABLE destination ADD COLUMN connected_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE uploads ADD COLUMN source_key TEXT")
            db.execSQL("ALTER TABLE uploads ADD COLUMN source_folder TEXT")
            createSourceIndex(db)
        }
    }

    private fun createSourceIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE UNIQUE INDEX upload_source ON uploads (account, folder, source_key)")
    }

    fun destination(): DriveDestination? = readableDatabase.rawQuery(
        "SELECT account, folder, name, connected_at FROM destination WHERE id = 1",
        null
    ).use { if (it.moveToFirst()) DriveDestination(it.getString(0), it.getString(1), it.getString(2), it.getLong(3)) else null }

    fun connect(folder: DriveDestination) {
        val previous = destination()
        val connectedAt = if (previous != null && previous.account == folder.account && previous.id == folder.id) {
            previous.connectedAt
        } else System.currentTimeMillis()
        writableDatabase.replaceOrThrow("destination", null, ContentValues().apply {
            put("id", 1)
            put("account", folder.account)
            put("folder", folder.id)
            put("name", folder.name)
            put("connected_at", connectedAt)
        })
        setError(folder, null)
    }

    fun disconnect() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM uploads WHERE state = 0 AND EXISTS (SELECT 1 FROM destination WHERE destination.account = uploads.account AND destination.folder = uploads.folder)")
            db.delete("destination", "id = 1", null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        changed()
    }

    fun enqueue(uri: Uri, expected: DriveDestination, phoneFolder: Uri? = null, modified: Long = 0): Boolean {
        val db = writableDatabase
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${RecordingStorage.identity(uri)}\n$modified".toByteArray(Charsets.UTF_8))
        val sourceKey = Base64.encodeToString(digest, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
        // Capture the active account and folder in the same statement as the insert.
        val id = db.compileStatement("""
            INSERT OR IGNORE INTO uploads (account, folder, uri, mime, source_key, source_folder)
            SELECT account, folder, ?, '', ?, ? FROM destination
            WHERE id = 1 AND account = ? AND folder = ? AND connected_at = ?
        """.trimIndent()).use {
            it.bindString(1, uri.toString())
            it.bindString(2, sourceKey)
            if (phoneFolder == null) it.bindNull(3) else it.bindString(3, phoneFolder.toString())
            it.bindString(4, expected.account)
            it.bindString(5, expected.id)
            it.bindLong(6, expected.connectedAt)
            it.executeInsert()
        }
        if (id > 0) changed()
        return id > 0
    }

    fun next(folder: DriveDestination): Pending? = readableDatabase.rawQuery(
        "SELECT id, uri, remote_id, source_folder FROM uploads WHERE account = ? AND folder = ? AND state = 0 ORDER BY id LIMIT 1",
        folder.key()
    ).use {
        if (it.moveToFirst()) Pending(it.getLong(0), it.getString(1).toUri(), it.getString(2), it.getString(3)) else null
    }

    fun dropPending(rowId: Long) {
        writableDatabase.delete("uploads", "id = ? AND state = 0", arrayOf(rowId.toString()))
        changed()
    }

    fun saveRemoteId(rowId: Long, remoteId: String) = update(rowId, ContentValues().apply { put("remote_id", remoteId) })
    fun uploaded(rowId: Long, alreadyBackedUp: Boolean) = update(rowId, ContentValues().apply {
        put("state", if (alreadyBackedUp) 3 else 1)
        put("uri", "")
        putNull("remote_id")
        putNull("source_folder")
    })
    fun unavailable(rowId: Long) = update(rowId, ContentValues().apply {
        put("state", 2)
        put("uri", "")
        putNull("remote_id")
    })

    fun setError(folder: DriveDestination, message: String?) {
        if (message == null) {
            writableDatabase.delete("errors", "account = ? AND folder = ?", folder.key())
        } else {
            writableDatabase.replaceOrThrow("errors", null, ContentValues().apply {
                put("account", folder.account)
                put("folder", folder.id)
                put("message", message)
            })
        }
        changed()
    }

    fun status(): Status {
        val folder = destination() ?: return Status(null)
        val counts = IntArray(4)
        readableDatabase.rawQuery(
            "SELECT state, COUNT(*) FROM uploads WHERE account = ? AND folder = ? GROUP BY state", folder.key()
        ).use { cursor -> while (cursor.moveToNext()) counts[cursor.getInt(0)] = cursor.getInt(1) }
        val error = readableDatabase.rawQuery(
            "SELECT message FROM errors WHERE account = ? AND folder = ?", folder.key()
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        return Status(folder, counts[0], counts[1], counts[2], counts[3], error)
    }

    private fun update(rowId: Long, values: ContentValues) {
        writableDatabase.update("uploads", values, "id = ?", arrayOf(rowId.toString()))
        changed()
    }

    private fun changed() = revisions.update { it + 1 }
    private fun DriveDestination.key() = arrayOf(account, id)

    companion object {
        private var instance: DriveBackupStore? = null

        @Synchronized
        fun get(context: Context): DriveBackupStore =
            instance ?: DriveBackupStore(context.applicationContext).also { instance = it }
    }
}
