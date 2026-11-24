package com.kitsumed.shizucallrecorder.updates

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.MainActivity
import com.kitsumed.shizucallrecorder.R
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val ACTION_OPEN_UPDATES = "com.callarchive.phone.OPEN_UPDATES"
private const val RELEASES = "https://github.com/ashishgupta1350/QCaller/releases"
private const val API = "https://api.github.com/repos/ashishgupta1350/QCaller/releases/latest"
private const val ASSET = "QCaller.apk"
private const val CHANNEL = "app_updates"
private const val UPDATE_NOTIFICATION = 3
private const val HOUR = 3_600_000L
private const val MAX_APK_BYTES = 300L * 1024 * 1024

internal data class QCallerRelease(val version: String, val url: String, val sha256: String?)

internal object AppUpdates {
    private val lock = Mutex()
    private val tagPattern = Regex("v([0-9]{1,8}(?:\\.[0-9]{1,8}){2,3})")
    private val assetHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

    private fun preferences(context: Context) = context.getSharedPreferences("qcaller_updates", Context.MODE_PRIVATE)

    fun schedule(context: Context) {
        val work = WorkManager.getInstance(context)
        val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        work.enqueueUniquePeriodicWork("qcaller-release-feed", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<AppUpdateWorker>(1, TimeUnit.HOURS).setConstraints(online).build())
        val since = System.currentTimeMillis() - preferences(context).getLong("checked_at", 0)
        if (since !in 0 until HOUR) {
            work.enqueueUniqueWork("qcaller-release-on-open", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<AppUpdateWorker>().setConstraints(online).build())
        }
    }

    fun saved(context: Context): QCallerRelease? {
        val prefs = preferences(context)
        return release(prefs.getString("tag", null), prefs.getString("asset", null), prefs.getString("sha256", null))
    }

    suspend fun check(context: Context, force: Boolean = false): QCallerRelease? = withContext(Dispatchers.IO) {
        lock.withLock {
            val prefs = preferences(context)
            val now = System.currentTimeMillis()
            if (force || now - prefs.getLong("checked_at", 0) !in 0 until HOUR) {
                val http = connection(API).apply {
                    setRequestProperty("Accept", "application/vnd.github+json")
                    prefs.getString("etag", null)?.let { setRequestProperty("If-None-Match", it) }
                }
                try {
                    val status = http.responseCode
                    when (status) {
                        304 -> prefs.edit().putLong("checked_at", now).apply()
                        404 -> rememberRelease(context, now, null, null)
                        403, 429 -> rememberRelease(context, now, fromReleasePage(), null)
                        200 -> {
                            val result = JSONObject(http.inputStream.bufferedReader().use { it.readText() })
                            val assets = result.optJSONArray("assets")
                            val apk = (0 until (assets?.length() ?: 0)).asSequence().mapNotNull { assets?.optJSONObject(it) }
                                .firstOrNull { it.optString("name") == ASSET && it.optString("state") == "uploaded" }
                            val update = if (result.optBoolean("draft") || result.optBoolean("prerelease")) null
                                else release(result.optString("tag_name"), apk?.optString("browser_download_url"),
                                    apk?.optString("digest")?.removePrefix("sha256:"))
                            rememberRelease(context, now, update, http.getHeaderField("ETag"))
                        }
                        else -> throw IOException("Release feed returned HTTP $status")
                    }
                } finally { http.disconnect() }
            }
            val update = saved(context)
            if (update != null && update.version != prefs.getString("notified", null) && notify(context, update)) {
                prefs.edit().putString("notified", update.version).apply()
            }
            update
        }
    }

    private fun rememberRelease(context: Context, now: Long, update: QCallerRelease?, etag: String?) {
        preferences(context).edit().putLong("checked_at", now).putString("etag", etag)
            .putString("tag", update?.let { "v${it.version}" }).putString("asset", update?.url)
            .putString("sha256", update?.sha256).apply()
        if (update == null) context.getSystemService(NotificationManager::class.java).cancel(UPDATE_NOTIFICATION)
    }

    private fun fromReleasePage(): QCallerRelease? {
        val http = connection("$RELEASES/latest")
        val location = try { http.responseCode; http.getHeaderField("Location") } finally { http.disconnect() }
        val tag = location?.takeIf { it.startsWith("$RELEASES/tag/") }?.removePrefix("$RELEASES/tag/")
            ?: throw IOException("Release feed is temporarily unavailable")
        return release(tag, "$RELEASES/download/$tag/$ASSET", null)
    }

    private fun release(tag: String?, url: String?, digest: String?): QCallerRelease? {
        val version = tagPattern.matchEntire(tag.orEmpty())?.groupValues?.get(1) ?: return null
        if (url != "$RELEASES/download/$tag/$ASSET" || !isNewer(version)) return null
        return QCallerRelease(version, url, digest?.takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) })
    }

    private fun isNewer(version: String): Boolean {
        val next = version.split('.').map(String::toInt)
        val installed = BuildConfig.VERSION_NAME.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(next.size, installed.size)) {
            val difference = next.getOrElse(i) { 0 }.compareTo(installed.getOrElse(i) { 0 })
            if (difference != 0) return difference > 0
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun notify(context: Context, update: QCallerRelease): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        val channels = context.getSystemService(NotificationManager::class.java)
        channels.createNotificationChannel(NotificationChannel(CHANNEL,
            context.getString(R.string.updates_channel), NotificationManager.IMPORTANCE_DEFAULT))
        if (channels.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) return false
        val intent = Intent(context, MainActivity::class.java).setAction(ACTION_OPEN_UPDATES)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(context.getString(R.string.updates_available, update.version))
            .setContentText(context.getString(R.string.updates_notification_text))
            .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build()
        return try {
            manager.notify(UPDATE_NOTIFICATION, notice)
            true
        } catch (_: SecurityException) { false }
    }

    suspend fun download(context: Context, update: QCallerRelease): Intent = withContext(Dispatchers.IO) {
        require(release("v${update.version}", update.url, update.sha256) == update)
        val folder = File(context.cacheDir, "app-updates").apply { mkdirs() }
        val apk = File.createTempFile("QCaller-${update.version}-", ".apk", folder)
        val http = downloadConnection(update.url)
        try {
            if (http.contentLengthLong > MAX_APK_BYTES) throw IOException("Update is too large")
            val checksum = MessageDigest.getInstance("SHA-256")
            http.inputStream.use { input ->
                apk.outputStream().buffered().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        if (size > MAX_APK_BYTES) throw IOException("Update is too large")
                        out.write(buffer, 0, count)
                        checksum.update(buffer, 0, count)
                    }
                    if (http.contentLengthLong > 0 && size != http.contentLengthLong) throw IOException("Incomplete update")
                }
            }
            if (update.sha256 != null && checksum.digest().joinToString("") { "%02x".format(it) }
                    .equals(update.sha256, ignoreCase = true).not()) throw IOException("Update checksum does not match")
            validateArchive(context, apk, update)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (error: Exception) {
            apk.delete()
            throw error
        } finally { http.disconnect() }
    }

    @Suppress("DEPRECATION")
    private fun validateArchive(context: Context, apk: File, expected: QCallerRelease) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val current = pm.getPackageInfo(context.packageName, flags)
        val incoming = pm.getPackageArchiveInfo(apk.path, flags) ?: throw IOException("Invalid update APK")
        fun signers(info: PackageInfo) = info.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        if (incoming.packageName != current.packageName || incoming.versionName != expected.version ||
            incoming.longVersionCode <= current.longVersionCode || signers(current).isEmpty() || signers(current) != signers(incoming)) {
            throw IOException("Update package or signer did not match QCaller")
        }
    }

    private fun downloadConnection(address: String): HttpURLConnection {
        var next = URI(address)
        repeat(5) {
            if (next.scheme != "https" || next.host !in assetHosts || next.userInfo != null || next.port !in listOf(-1, 443)) {
                throw IOException("Invalid update download URL")
            }
            val http = connection(next.toString())
            try {
                val status = http.responseCode
                if (status == 200) return http
                if (status !in 300..399) throw IOException("Update download returned HTTP $status")
                next = next.resolve(http.getHeaderField("Location") ?: throw IOException("Invalid download redirect"))
            } catch (error: Exception) {
                http.disconnect()
                throw error
            }
            http.disconnect()
        }
        throw IOException("Too many update download redirects")
    }

    private fun connection(address: String) = (URI(address).toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 25_000
        setRequestProperty("User-Agent", "QCaller/${BuildConfig.VERSION_NAME}")
    }
}

class AppUpdateWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        AppUpdates.check(applicationContext)
        Result.success()
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { if (runAttemptCount < 2) Result.retry() else Result.failure() }
}
