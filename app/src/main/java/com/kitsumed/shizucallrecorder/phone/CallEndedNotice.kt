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
import android.text.format.DateUtils
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.kitsumed.shizucallrecorder.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class EndedCall(val caller: String, val durationSeconds: Long) {
    val durationText: String get() = DateUtils.formatElapsedTime(durationSeconds)
}

internal object CallEndedNotice {
    data class Notice(val call: EndedCall, val until: Long)

    const val DISMISS = "com.callarchive.phone.DISMISS_CALL_ENDED"
    private const val DURATION = 10_000L
    private const val CHANNEL = "call_ended"
    private const val NOTIFICATION_ID = 2742
    private val main = Handler(Looper.getMainLooper())
    private val notice = MutableStateFlow<Notice?>(null)
    val visibleNotice = notice.asStateFlow()
    private var mainVisible = false
    private var expiry: Runnable? = null
    private var showOutsideApp: Runnable? = null
    private var detachOverlay: (() -> Unit)? = null

    fun show(context: Context, call: EndedCall) {
        val app = context.applicationContext
        dismiss(app)
        val until = SystemClock.elapsedRealtime() + DURATION
        notice.value = Notice(call, until)
        expiry = Runnable { dismiss(app, until) }.also { main.postDelayed(it, DURATION) }
        showOutside(app)
    }

    fun setMainVisible(context: Context, visible: Boolean) {
        mainVisible = visible
        val app = context.applicationContext
        val until = notice.value?.until ?: return
        if (until <= SystemClock.elapsedRealtime()) dismiss(app, until)
        else if (visible) hideOutside(app) else showOutside(app)
    }

    fun dismiss(context: Context, expected: Long? = notice.value?.until) {
        if (expected == null || notice.value?.until != expected) return
        notice.value = null
        expiry?.let(main::removeCallbacks)
        expiry = null
        hideOutside(context)
    }

    private fun showOutside(app: Context) {
        val current = notice.value ?: return
        if (mainVisible) return
        showOutsideApp?.let(main::removeCallbacks)
        // Give the main screen time to resume as the full-screen call activity closes.
        showOutsideApp = Runnable {
            if (mainVisible || notice.value != current) return@Runnable
            val remaining = current.until - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                dismiss(app, current.until)
                return@Runnable
            }
            detachOverlay?.invoke()
            detachOverlay = CallerIdBanner.showEnded(app, current.call) { dismiss(app, current.until) }
            if (detachOverlay == null) notify(app, current, remaining)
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
    private fun notify(context: Context, notice: Notice, remaining: Long) {
        if (Build.VERSION.SDK_INT >= 33 && !context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val title = context.getString(R.string.call_ended)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
        })
        val close = PendingIntent.getBroadcast(context, 0, Intent(context, CallControlReceiver::class.java)
            .setAction(DISMISS).setData("qcaller://call-ended/${notice.until}".toUri()), PendingIntent.FLAG_IMMUTABLE)
        val public = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_qcaller_call).setContentTitle(title).build()
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_qcaller_call).setContentTitle(title)
            .setContentText(context.getString(R.string.call_ended_detail, notice.call.caller, notice.call.durationText))
            .setPublicVersion(public)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
            .addAction(0, context.getString(R.string.general_close), close)
            .setDeleteIntent(close).setTimeoutAfter(remaining).build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }
}
