package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Telephony
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.ui.theme.ShizuCallRecorderTheme
import kotlinx.coroutines.delay

private const val CHANNEL = "otp_alerts"
private const val CODE = "code"
private const val EXPIRY = "expiry"
private const val COPY = "copy"
private const val MAX_AGE = 5 * 60_000L

class OtpSmsReceiver : BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (Build.VERSION.SDK_INT >= 33 && !context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull().orEmpty()
        val first = parts.firstOrNull() ?: return
        val body = parts.joinToString("") { it.displayMessageBody.orEmpty() }
        val code = MessageClassifier.otp(body) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.otp_channel),
            NotificationManager.IMPORTANCE_HIGH).apply {
            lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
        })
        // Keep the code out of the notification identifier and URI.
        val id = ("${first.originatingAddress.orEmpty()}-${first.timestampMillis}").hashCode()
        val expiry = SystemClock.elapsedRealtime() + MAX_AGE
        fun open(copy: Boolean) = PendingIntent.getActivity(context, 0, Intent(context, OtpActivity::class.java)
            .setData("qcaller://otp/$id/$copy".toUri())
            .putExtra(CODE, code).putExtra(EXPIRY, expiry).putExtra(COPY, copy)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val title = context.getString(R.string.otp_received)
        val public = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_qcaller_transcript)
            .setContentTitle(title).build()
        val copy = NotificationCompat.Action.Builder(0, context.getString(R.string.otp_copy), open(true))
            .setAuthenticationRequired(true).build()
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_qcaller_transcript)
            .setContentTitle(title).setContentText(code)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
            .setContentIntent(open(false)).addAction(copy)
            .setAllowSystemGeneratedContextualActions(false)
            .setLocalOnly(true).setOnlyAlertOnce(true).setAutoCancel(true).setTimeoutAfter(MAX_AGE)
            .build()
        runCatching { manager.notify(CHANNEL, id, notification) }
    }
}

class OtpActivity : AppCompatActivity() {
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val code = activeCode()
        setContent {
            ShizuCallRecorderTheme(darkTheme = true, dynamicColor = false) {
                LaunchedEffect(code) {
                    if (code != null) {
                        delay((intent.getLongExtra(EXPIRY, 0) - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                        finish()
                    }
                }
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Surface(Modifier.widthIn(max = 360.dp).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = MaterialTheme.shapes.extraLarge) {
                            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(stringResource(R.string.otp_received), style = MaterialTheme.typography.titleLarge)
                                if (code == null) Text(stringResource(R.string.otp_expired))
                                else Text(code, style = MaterialTheme.typography.headlineLarge)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                                    if (code != null) TextButton(onClick = ::finish) { Text(stringResource(android.R.string.cancel)) }
                                    Button(onClick = { if (code == null) finish() else copyAndClose() }) {
                                        Text(stringResource(if (code == null) android.R.string.ok else R.string.otp_copy))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isFinishing && intent.getBooleanExtra(COPY, false)) copyAndClose()
    }

    private fun activeCode(): String? = intent.getStringExtra(CODE)?.takeIf {
        keyguard?.isDeviceLocked != true && SystemClock.elapsedRealtime() < intent.getLongExtra(EXPIRY, 0)
    }

    private fun copyAndClose() {
        val code = activeCode()
        if (code != null) {
            val clip = ClipData.newPlainText(getString(R.string.otp_channel), code)
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.otp_copied, Toast.LENGTH_SHORT).show()
            intent.data?.pathSegments?.firstOrNull()?.toIntOrNull()?.let {
                getSystemService(NotificationManager::class.java)?.cancel(CHANNEL, it)
            }
        } else Toast.makeText(this, R.string.otp_expired, Toast.LENGTH_SHORT).show()
        finishAndRemoveTask()
    }
}
