package com.kitsumed.shizucallrecorder.services.recording

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import com.kitsumed.shizucallrecorder.utils.AppLogger

/**
 * Accessibility service that lets the built-in recorder hear the call.
 *
 * During a phone call Android gives silence to every ordinary app that records audio. The one
 * exception (AudioPolicyService, Android 10+) is an app whose accessibility service is enabled,
 * recording with the VOICE_RECOGNITION source. This service does nothing else: it reads no screen
 * content and handles no events. It only has to be enabled for [InAppRecorder] to work during calls.
 */
class CallRecordingAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLogger.i("Call recording accessibility service connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    companion object {
        /** True when the user has turned on QCaller's accessibility service in Android settings. */
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            val self = ComponentName(context, CallRecordingAccessibilityService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == self }
        }
    }
}
