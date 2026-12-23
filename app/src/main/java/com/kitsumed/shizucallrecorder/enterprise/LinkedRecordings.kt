package com.kitsumed.shizucallrecorder.enterprise

import android.content.Context
import android.media.MediaMetadataRetriever
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import com.kitsumed.shizucallrecorder.utils.AppLogger
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.CancellationException

/** An audio file from the phone recorder's folder. [modified] is when the recorder finished it. */
internal data class RecordedFile(val name: String, val modified: Long, val durationMillis: Long)

/** Decides which phone-recorder file belongs to a call. A wrong match would send a private call to the CRM, so doubt means no match. */
internal object RecordingMatch {
    private val slack = TimeUnit.SECONDS.toMillis(10)
    private val latest = TimeUnit.MINUTES.toMillis(5)
    /** The OnePlus recorder names files "<name or number>-<yyMMddHHmm>". */
    private val timestamp = Regex("[-_ ]+[0-9]{6,14}$")

    /** True when a file finished at [modified] could be this call's, before its length is known. */
    fun couldBe(call: QueuedCall, modified: Long): Boolean = modified in call.startedAt..call.endedAt + latest

    fun <T> best(call: QueuedCall, files: List<Pair<T, RecordedFile>>): T? {
        val fitting = files.filter { (_, file) -> fits(call, file) }
        val named = fitting.filter { (_, file) -> evidence(call, file.name) == true }
        if (named.isNotEmpty()) return named.minBy { (_, file) -> abs(file.modified - call.endedAt) }.first
        // Without the caller in the name, only a single file as long as the call itself is certain enough.
        return fitting.filter { (_, file) ->
            evidence(call, file.name) == null && abs(file.durationMillis - call.durationSec * 1000) <= maxOf(slack / 2, call.durationSec * 100)
        }.singleOrNull()?.first
    }

    /** The audio must lie inside the call: this keeps out the calls just before and after it. */
    private fun fits(call: QueuedCall, file: RecordedFile): Boolean {
        val began = file.modified - file.durationMillis
        return file.durationMillis > 0 && couldBe(call, file.modified) &&
            file.durationMillis <= call.durationSec * 1000 + slack &&
            began in call.startedAt - slack..call.endedAt
    }

    /** True: the name says this caller. False: it says another number. Null: it doesn't say. */
    private fun evidence(call: QueuedCall, fileName: String): Boolean? {
        val caller = fileName.substringBeforeLast('.').replace(timestamp, "").trim()
        EnterpriseRules.normalizePhone(caller.takeIf { text -> text.none(Char::isLetter) })?.let {
            return EnterpriseRules.numberKey(it) == call.key
        }
        return if (call.contactName != null && caller.equals(call.contactName.trim(), ignoreCase = true)) true else null
    }
}

/** Finds call recordings made by the phone's own recorder (the folder linked in Recordings). */
internal object LinkedRecordings {
    fun isLinked(context: Context): Boolean = AppPreferences(context).getPhoneRecordingFolderUri() != null

    /** Identity and URI of [call]'s recording, or null when it isn't there (yet). Files in [used] belong to other calls. */
    fun find(context: Context, call: QueuedCall, used: Set<String>): Pair<String, String>? {
        val folder = AppPreferences(context).getPhoneRecordingFolderUri() ?: return null
        val files = try {
            RecordingStorage.listFolder(context, folder)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.w("Could not read the linked phone recording folder", error)
            return null
        }
        val candidates = files.filter { RecordingMatch.couldBe(call, it.modified) && RecordingStorage.identity(it.uri) !in used }
        val match = RecordingMatch.best(call, candidates.map { it to RecordedFile(it.name, it.modified, duration(context, it)) }) ?: return null
        return RecordingStorage.identity(match.uri) to match.uri.toString()
    }

    /** 0 while the recorder is still writing the file. */
    private fun duration(context: Context, recording: SavedRecording): Long = runCatching {
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(context, recording.uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        }
    }.getOrNull() ?: 0L
}
