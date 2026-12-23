package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R

internal enum class CallerRisk(@param:StringRes val heading: Int, val flagged: Boolean) {
    Normal(R.string.caller_incoming, false),
    Blocked(R.string.caller_blocked, true),
    Marked(R.string.caller_marked_spam, true),
    Listed(R.string.caller_possible_spam, true),
    VerificationFailed(R.string.caller_unverified, true)
}

internal data class CallerIdentity(
    val name: String?,
    val number: String?,
    val risk: CallerRisk,
    val description: String? = null,
    /** A CRM lead's masked number, shown instead of [number] (QCaller Enterprise). */
    val maskedNumber: String? = null
) {
    fun shownNumber(context: Context): String? = maskedNumber ?: number?.let { displayPhoneNumber(it, phoneRegion(context)) }
}

internal val answerCallColor = Color.rgb(20, 108, 65)
internal val declineCallColor = Color.rgb(179, 38, 30)

internal object CallerIdBanner {
    private const val CHANNEL = "caller_id"
    private const val NOTIFICATION_ID = 2740
    private val main = Handler(Looper.getMainLooper())
    private var hideCurrent: (() -> Unit)? = null
    private var recentCaller: Pair<CallerIdentity, Long>? = null

    fun rememberCaller(caller: CallerIdentity) {
        recentCaller = caller to SystemClock.elapsedRealtime()
    }

    fun show(context: Context, caller: CallerIdentity): Boolean {
        val app = context.applicationContext
        hideCurrent?.invoke()
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications?.cancel(NOTIFICATION_ID)

        if (canShowOverlay(app) && overlay(app, caller) != null) return true
        if (notifications != null) notify(app, notifications, caller)
        return false
    }

    fun showControls(context: Context, call: PhoneCall, open: () -> Unit, action: (CallAction) -> Unit): (() -> Unit)? {
        val app = context.applicationContext
        if (!canShowOverlay(app)) return null
        val screened = recentCaller?.takeIf { (identity, observed) ->
            call.number != null && identity.number == call.number && SystemClock.elapsedRealtime() - observed < 30_000
        }?.first
        val caller = CallerIdentity(call.name ?: screened?.name, call.number, screened?.risk ?: CallerRisk.Normal, screened?.description,
            call.maskedNumber ?: screened?.maskedNumber)
        hideCurrent?.invoke()
        return overlay(app, caller, CallButtons(open, action))
    }

    private fun canShowOverlay(context: Context) =
        BuildConfig.LOCAL_CALL_CAPTURE && Settings.canDrawOverlays(context) &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true

    private data class CallButtons(val open: () -> Unit, val action: (CallAction) -> Unit)

    private fun overlay(context: Context, caller: CallerIdentity, buttons: CallButtons? = null): (() -> Unit)? {
        val palette = if (buttons == null) palette(caller.risk) else if (caller.risk.flagged) {
            Palette(Color.rgb(60, 34, 45), Color.rgb(255, 242, 245), Color.rgb(255, 174, 188))
        } else {
            Palette(Color.rgb(29, 44, 64), Color.rgb(243, 246, 252), Color.rgb(174, 206, 241))
        }
        val canOpen = buttons != null ||
            (caller.risk != CallerRisk.Blocked && context.hasPermission(Manifest.permission.READ_PHONE_STATE))
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(dp(context, 18), dp(context, 12), dp(context, 18), dp(context, 12))
            background = GradientDrawable().apply {
                setColor(palette.background)
                cornerRadius = dp(context, if (buttons == null) 18 else 22).toFloat()
                if (buttons == null) setStroke(dp(context, 2), palette.accent)
            }
            elevation = dp(context, 6).toFloat()

            addView(label(context, context.getString(caller.risk.heading), 13f, palette.accent, bold = true))
            val displayNumber = caller.shownNumber(context)?.let { "\u2066$it\u2069" }
            addView(label(context, caller.name ?: displayNumber ?: context.getString(R.string.sms_unknown_sender),
                20f, palette.foreground, bold = true))
            val subtitle = listOfNotNull(if (caller.name != null) displayNumber else null, caller.description)
                .joinToString(" · ")
            if (subtitle.isNotBlank()) addView(label(context, subtitle, 14f, palette.foreground, bold = false))
            if (canOpen) {
                setOnClickListener {
                    hideCurrent?.invoke()
                    if (buttons != null) buttons.open() else showActiveCall(context)
                }
            }
            if (buttons != null) addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(context, 12), 0, 0)
                addView(actionButton(context, R.string.call_decline, declineCallColor) { buttons.action(CallAction.Decline) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(context, 8) })
                addView(actionButton(context, R.string.call_answer, answerCallColor) { buttons.action(CallAction.Answer) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val detach = attachOverlay(context, body, "${context.getString(R.string.app_name)} caller ID", canOpen) ?: return null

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
        var visible = true
        val dismiss: () -> Unit = {
            if (visible) {
                visible = false
                main.removeCallbacks(remove)
                main.removeCallbacks(monitorRinging)
                detach()
                hideCurrent = null
            }
        }
        hideCurrent = dismiss
        if (buttons == null) {
            main.postDelayed(remove, if (caller.risk == CallerRisk.Blocked) 4_000 else 25_000)
            if (caller.risk != CallerRisk.Blocked) main.postDelayed(monitorRinging, 1200)
        }
        return dismiss
    }

    fun showEnded(context: Context, call: EndedCall, close: () -> Unit): (() -> Unit)? {
        if (!canShowOverlay(context)) return null
        val ink = Color.rgb(31, 40, 36)
        val title = context.getString(R.string.call_ended)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 16), 0, dp(context, 5), 0)
            background = GradientDrawable().apply {
                setColor(Color.rgb(236, 242, 238))
                cornerRadius = dp(context, 18).toFloat()
            }
            elevation = dp(context, 6).toFloat()
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(context, 7), dp(context, 8), dp(context, 7))
                addView(label(context, title, 15f, ink, bold = true))
                addView(label(context, call.caller, 13f, ink, bold = false))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(label(context, call.durationText, 14f, ink, bold = true))
            addView(ImageButton(context).apply {
                setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
                setColorFilter(ink)
                background = null
                contentDescription = context.getString(R.string.call_dismiss_ended)
                setOnClickListener { close() }
            }, LinearLayout.LayoutParams(dp(context, 48), dp(context, 48)))
        }
        return attachOverlay(context, body, title, touchable = true)
    }

    private fun attachOverlay(context: Context, body: View, windowTitle: String, touchable: Boolean): (() -> Unit)? {
        val window = context.getSystemService(WindowManager::class.java) ?: return null
        val root = LinearLayout(context).apply {
            setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(context, 12)
            if (!touchable) alpha = 0.78f
            title = windowTitle
        }
        if (runCatching { window.addView(root, layout) }.isFailure) return null
        return { runCatching { window.removeViewImmediate(root) } }
    }

    private fun actionButton(context: Context, @StringRes title: Int, color: Int, action: () -> Unit) = Button(context).apply {
        setText(title)
        isAllCaps = false
        textSize = 15f
        setTextColor(Color.WHITE)
        minHeight = dp(context, 48)
        val pill = GradientDrawable().apply { setColor(color); cornerRadius = dp(context, 17).toFloat() }
        backgroundTintList = null
        background = RippleDrawable(ColorStateList.valueOf(0x33ffffff), pill, null)
        setOnClickListener { action() }
    }

    private fun notify(context: Context, manager: NotificationManager, caller: CallerIdentity) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.caller_id), NotificationManager.IMPORTANCE_HIGH).apply {
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            setSound(null, null)
        })
        val launch = if (caller.risk != CallerRisk.Blocked && context.hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            PendingIntent.getActivity(context, 7740, Intent(context, OpenActiveCallActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        } else null
        val heading = context.getString(caller.risk.heading)
        val detail = listOfNotNull(caller.name, caller.shownNumber(context),
            caller.description).joinToString(" · ")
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

class OpenActiveCallActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showActiveCall(this)
        finish()
    }
}

private fun showActiveCall(context: Context) {
    if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
    try {
        context.getSystemService(TelecomManager::class.java)?.showInCallScreen(false)
    } catch (_: SecurityException) {
        // Access can be revoked between rendering the banner and tapping it.
    }
}
