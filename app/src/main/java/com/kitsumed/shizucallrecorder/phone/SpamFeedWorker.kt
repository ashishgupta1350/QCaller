package com.kitsumed.shizucallrecorder.phone

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object SpamFeed {
    const val REFRESH_WORK = "call-archive-spam-refresh"
    private const val PERIODIC_WORK = "call-archive-spam-daily"
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun url(context: Context): String =
        context.getSharedPreferences("spam_feed", Context.MODE_PRIVATE).getString("url", "").orEmpty()

    fun validUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.fragment == null && value.length <= 2048
    }.getOrDefault(false)

    fun configure(context: Context, address: String) {
        require(address.isBlank() || validUrl(address))
        context.getSharedPreferences("spam_feed", Context.MODE_PRIVATE).edit().putString("url", address).apply()
        val manager = WorkManager.getInstance(context)
        if (address.isBlank()) {
            manager.cancelUniqueWork(PERIODIC_WORK)
            manager.cancelUniqueWork(REFRESH_WORK)
        } else {
            val request = PeriodicWorkRequestBuilder<SpamFeedWorker>(1, TimeUnit.DAYS)
                .setInitialDelay(1, TimeUnit.DAYS)
                .setConstraints(online)
                .build()
            manager.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
            refresh(context)
        }
    }

    fun refresh(context: Context) {
        val request = OneTimeWorkRequestBuilder<SpamFeedWorker>().setConstraints(online).build()
        WorkManager.getInstance(context).enqueueUniqueWork(REFRESH_WORK, ExistingWorkPolicy.REPLACE, request)
    }
}

class SpamFeedWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val address = SpamFeed.url(applicationContext)
        if (!SpamFeed.validUrl(address)) return@withContext Result.success()
        try {
            val connection = URI(address).toURL().openConnection() as HttpsURLConnection
            val entries = try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 12_000
                connection.readTimeout = 20_000
                connection.setRequestProperty("Accept", "text/csv, text/plain")
                if (connection.responseCode != 200) return@withContext Result.failure()
                connection.inputStream.use(::readSpamList)
            } finally {
                connection.disconnect()
            }
            ensureActive()
            if (address == SpamFeed.url(applicationContext)) SpamReputation.get(applicationContext).replaceList(entries)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.failure()
        }
    }
}
