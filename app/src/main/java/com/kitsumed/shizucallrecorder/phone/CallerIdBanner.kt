package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import com.kitsumed.shizucallrecorder.MainActivity
import com.kitsumed.shizucallrecorder.R

internal enum class CallerRisk(@param:StringRes val heading: Int, val flagged: Boolean) {
    Normal(R.string.caller_incoming, false),
    Blocked(R.string.caller_blocked, true),
    Marked(R.string.caller_marked_spam, true),
    Listed(R.string.caller_possible_spam, true),
    VerificationFailed(R.string.caller_unverified, true)
}

internal data class CallerIdentity(val name: String?, val number: String?, val risk: CallerRisk, val description: String? = null)

internal object CallerIdBanner {
    private const val CHANNEL = "caller_id"
    private const val NOTIFICATION_ID = 2740
    private val main = Handler(Looper.getMainLooper())
    private var hideCurrent: (() -> Unit)? = null

    fun show(context: Context, caller: CallerIdentity): Boolean {
        val app = context.applicationContext
        hideCurrent?.invoke()
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications?.cancel(NOTIFICATION_ID)

        val locked = app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        if (!locked && Settings.canDrawOverlays(app) && overlay(app, caller)) return true
        if (notifications != null) notify(app, notifications, caller)
        return false
    }

    private fun overlay(context: Context, caller: CallerIdentity): Boolean {
        val window = context.getSystemService(WindowManager::class.java) ?: return false
        val palette = palette(caller.risk)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(dp(context, 18), dp(context, 12), dp(context, 18), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(palette.background)
                cornerRadius = dp(context, 18).toFloat()
                setStroke(dp(context, 2), palette.accent)
            }
            elevation = dp(context, 6).toFloat()

            addView(label(context, context.getString(caller.risk.heading), 13f, palette.accent, bold = true))
            val displayNumber = caller.number?.let { "\u2066$it\u2069" }
            addView(label(context, caller.name ?: displayNumber ?: context.getString(R.string.sms_unknown_sender),
                20f, palette.foreground, bold = true))
            val subtitle = listOfNotNull(if (caller.name != null) displayNumber else null, caller.description)
                .joinToString(" · ")
            if (subtitle.isNotBlank()) addView(label(context, subtitle, 14f, palette.foreground, bold = false))
        }
        val root = LinearLayout(context).apply {
            setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(context, 12)
            alpha = 0.74f
            title = "${context.getString(R.string.app_name)} caller ID"
        }
        if (runCatching { window.addView(root, layout) }.isFailure) return false

        val remove = Runnable { hideCurrent?.invoke() }
        val telephony = context.getSystemService(TelephonyManager::class.java)
        var sawRinging = false
        val monitorRinging = object : Runnable {
            override fun run() {
                if (telephony == null || context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
                @Suppress("DEPRECATION")
                val ringing = runCatching { telephony.callState == TelephonyManager.CALL_STATE_RINGING }.getOrNull() ?: return
                if (sawRinging && !ringing) {
                    hideCurrent?.invoke()
                } else {
                    if (ringing) sawRinging = true
                    main.postDelayed(this, 500)
                }
            }
        }
        hideCurrent = {
            main.removeCallbacks(remove)
            main.removeCallbacks(monitorRinging)
            runCatching { window.removeViewImmediate(root) }
            hideCurrent = null
        }
        main.postDelayed(remove, if (caller.risk == CallerRisk.Blocked) 4_000 else 25_000)
        if (caller.risk != CallerRisk.Blocked) main.postDelayed(monitorRinging, 1200)
        return true
    }

    private fun notify(context: Context, manager: NotificationManager, caller: CallerIdentity) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.caller_id), NotificationManager.IMPORTANCE_HIGH).apply {
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            setSound(null, null)
        })
        val launch = PendingIntent.getActivity(context, 7740, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val heading = context.getString(caller.risk.heading)
        val detail = listOfNotNull(caller.name, caller.number, caller.description).joinToString(" · ")
        val public = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_audio_file)
            .setContentTitle(context.getString(R.string.caller_id)).build()
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_audio_file)
            .setContentTitle(heading)
            .setContentText(detail)
            .setColor(palette(caller.risk).accent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setContentIntent(launch)
            .setAutoCancel(true)
            .setTimeoutAfter(20_000)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun label(context: Context, value: String, size: Float, color: Int, bold: Boolean) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun dp(context: Context, value: Int): Int = (context.resources.displayMetrics.density * value + 0.5f).toInt()

    private data class Palette(val background: Int, val foreground: Int, val accent: Int)

    private fun palette(risk: CallerRisk): Palette = if (risk.flagged) {
        Palette(Color.rgb(255, 223, 229), Color.rgb(91, 15, 31), Color.rgb(159, 29, 56))
    } else {
        Palette(Color.rgb(220, 236, 255), Color.rgb(19, 44, 73), Color.rgb(28, 83, 145))
    }
}
