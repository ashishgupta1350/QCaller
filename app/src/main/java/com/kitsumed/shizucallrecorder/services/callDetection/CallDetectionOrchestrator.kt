/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.callDetection

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.utils.AppLogger

/**
 * Orchestrates the enabling and disabling of call detection components based on user preferences and device capabilities.
 * @param context The application context used to access package manager and preferences.
 */
class CallDetectionOrchestrator(private val context: Context) {

    private val appContext = context.applicationContext
    private val packageManager = appContext.packageManager
    private val prefs = AppPreferences(appContext)

    /**
     * Synchronizes manifest components with the preferred user settings and hardware API restrictions.
     */
    fun syncComponents() {
        if (!BuildConfig.LOCAL_CALL_CAPTURE) {
            val phoneState = CallDetectionMode.PhoneState
            if (prefs.getCallDetectionMode() != phoneState) prefs.setCallDetectionMode(phoneState)
            setComponentState(phoneState.componentClassName, true)
            return
        }
        var activeMode = prefs.getCallDetectionMode()
        // InCallService detection needs the MANAGE_ONGOING_CALLS app-op, which only Shizuku/ADB can grant.
        // Without it Telecom never binds that service and calls go unnoticed, so fall back to PhoneState
        // (ordinary READ_PHONE_STATE + READ_CALL_LOG permissions) whenever that one is usable.
        if (activeMode != CallDetectionMode.PhoneState &&
            !activeMode.requiredPermissions.all { it.isGranted(appContext) } &&
            CallDetectionMode.PhoneState.requiredPermissions.all { it.isGranted(appContext) }
        ) {
            AppLogger.w("${activeMode.name} detection is missing its permission; switching to PhoneState detection.")
            prefs.setCallDetectionMode(CallDetectionMode.PhoneState)
            activeMode = CallDetectionMode.PhoneState
        }
        AppLogger.i( "Synchronizing components. Active mode chosen: ${activeMode.name}")

        CallDetectionMode.entries.forEach { mode ->
            val shouldEnable = (mode == activeMode)
            setComponentState(mode.componentClassName, shouldEnable)
        }
    }

    /**
     * Enables or disables a specific component based on the provided class name and desired state.
     * @param className The fully qualified class name of the component to be toggled.
     * @param enable True to enable the component, false to disable it.
     */
    private fun setComponentState(className: String, enable: Boolean) {
        val componentName = ComponentName(appContext.packageName, className)
        val targetState = if (enable) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }

        try {
            // DONT_KILL_APP ensures changing modes doesn't abruptly crash the user session.
            packageManager.setComponentEnabledSetting(
                componentName,
                targetState,
                PackageManager.DONT_KILL_APP
            )
            AppLogger.d( "Component state updated: ${className.substringAfterLast('.')} -> Enabled=$enable")
        } catch (e: Exception) {
            AppLogger.e( "Failed to toggle component setting for $className", e)
        }
    }
}
