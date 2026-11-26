package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.kitsumed.shizucallrecorder.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object CallEndedNotice {
    const val DISMISS = "com.callarchive.phone.DISMISS_CALL_ENDED"
    private const val DURATION = 10_000L
    private const val CHANNEL = "call_ended"
    private const val NOTIFICATION_ID = 2742
    private val main = Handler(Looper.getMainLooper())
    private val deadline = MutableStateFlow<Long?>(null)
    val visibleUntil = deadline.asStateFlow()
    private var mainVisible = false
    private var expiry: Runnable? = null
    private var showOutsideApp: Runnable? = null
    private var detachOverlay: (() -> Unit)? = null

    fun show(context: Context) {
        val app = context.applicationContext
        dismiss(app)
        val until = SystemClock.elapsedRealtime() + DURATION
        deadline.value = until
        expiry = Runnable { dismiss(app, until) }.also { main.postDelayed(it, DURATION) }
        showOutside(app)
    }

    fun setMainVisible(context: Context, visible: Boolean) {
        mainVisible = visible
        val app = context.applicationContext
        val until = deadline.value ?: return
        if (until <= SystemClock.elapsedRealtime()) dismiss(app, until)
        else if (visible) hideOutside(app) else showOutside(app)
    }

    fun dismiss(context: Context, expected: Long? = deadline.value) {
        if (expected == null || deadline.value != expected) return
        deadline.value = null
        expiry?.let(main::removeCallbacks)
        expiry = null
        hideOutside(context)
    }

    private fun showOutside(app: Context) {
        val until = deadline.value ?: return
        if (mainVisible) return
        showOutsideApp?.let(main::removeCallbacks)
        // Give the main screen time to resume as the full-screen call activity closes.
        showOutsideApp = Runnable {
            if (mainVisible || deadline.value != until) return@Runnable
            val remaining = until - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                dismiss(app, until)
                return@Runnable
            }
            detachOverlay?.invoke()
            detachOverlay = CallerIdBanner.showEnded(app) { dismiss(app, until) }
            if (detachOverlay == null) notify(app, until, remaining)
        }.also { main.postDelayed(it, 300) }
    }

    private fun hideOutside(context: Context) {
        showOutsideApp?.let(main::removeCallbacks)
        showOutsideApp = null
        detachOverlay?.invoke()
        detachOverlay = null
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    @SuppressLint("MissingPermission")
    private fun notify(context: Context, until: Long, remaining: Long) {
        if (Build.VERSION.SDK_INT >= 33 && !context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val title = context.getString(R.string.call_ended)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
        })
        val close = PendingIntent.getBroadcast(context, 0, Intent(context, CallControlReceiver::class.java)
            .setAction(DISMISS).setData("qcaller://call-ended/$until".toUri()), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_qcaller_call).setContentTitle(title)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
            .addAction(0, context.getString(android.R.string.cancel), close)
            .setDeleteIntent(close).setTimeoutAfter(remaining).build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }
}
