/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.onboarding

import android.Manifest
import android.content.Context
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.integrations.shizuku.ShizukuConnectionManager
import com.kitsumed.shizucallrecorder.services.callDetection.CallDetectionMode
import com.kitsumed.shizucallrecorder.services.recording.CallRecordingAccessibilityService
import com.kitsumed.shizucallrecorder.system.permissions.AppPermission
import com.kitsumed.shizucallrecorder.system.permissions.PermissionChecks
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.ui.viewmodels.AppNavigationViewModel

/**
 * OnboardingStatus aggregates all permission and setup states needed for the app to operate.
 *
 * Used by [AppNavigationViewModel] to decide which screen to show
 */
object OnboardingStatus {

    /**
     * An object that contains the state of every prerequisite (permissions) the app requires to work.
     *
     * @param disclaimerAccepted        True if the user has accepted the app disclaimer.
     * @param notificationsGranted      True if the app can post notifications.
     * @param contactsGranted           True if READ_CONTACTS is granted.
     * @param batteryExempted           True if the app is on the battery-optimisation whitelist.
     * @param storageSelected           True if a valid SAF recording folder has been chosen.
     * @param shizukuRunning            True if the Shizuku service is currently active or ShizukuAutoManage was enabled in the app settings.
     * @param shizukuPermissionGranted  True if the user has granted Shizuku permission to this app.
     * @param callDetectionMode         The currently selected call detection mode.
     * @param callDetectionModeGrantedPermissions True if the app has all permissions required for the current call detection mode.
     */
    data class Status(
        val disclaimerAccepted: Boolean,
        val notificationsGranted: Boolean,
        val contactsGranted: Boolean,
        val batteryExempted: Boolean,
        val storageSelected: Boolean,
        val shizukuRunning: Boolean,
        val shizukuPermissionGranted: Boolean,
        val callDetectionMode: CallDetectionMode,
        val callDetectionModeGrantedPermissions: Set<AppPermission>,
        val audioCaptureAvailable: Boolean = true,
        val microphoneGranted: Boolean = false,
        val recordingSwitchEnabled: Boolean = false
    ) {
        /**
         * True when either recorder can hear calls: the built-in one (microphone + QCaller's accessibility
         * switch, without which Android records silence during calls) or the Shizuku fallback.
         */
        val recorderReady: Boolean
            get() = (microphoneGranted && recordingSwitchEnabled) ||
                (shizukuRunning && shizukuPermissionGranted && audioCaptureAvailable)

        /**
         * Returns true only when every prerequisite is satisfied, including the disclaimer.
         */
        fun isComplete(): Boolean {
            return disclaimerAccepted && storageSelected && recorderReady &&
                callDetectionModeGrantedPermissions.containsAll(callDetectionMode.requiredPermissions)
        }
    }

    /**
     * Reads the current state of permissions and other requirements and returns a [Status] data class/object.
     *
     * @param context     App context used for permission checks, SAF folder validation and other context based checks.
     * @param preferences The app-wide [AppPreferences] to perform checks based on user app settings.
     * @return A fully populated [Status] reflecting the current device state.
     */
    fun getStatus(context: Context, preferences: AppPreferences): Status {
        val currentCallDetectionMode = preferences.getCallDetectionMode()
        val shizukuAvailable = BuildConfig.LOCAL_CALL_CAPTURE && ShizukuConnectionManager.isAvailable()
        val shizukuAllowed = BuildConfig.LOCAL_CALL_CAPTURE && ShizukuConnectionManager.hasPermission(context)
        val managedRecorderConfigured = BuildConfig.LOCAL_CALL_CAPTURE && preferences.isShizukuAutoManageEnabled() &&
            preferences.getShizukuAuthKey().isNotBlank() &&
            ShizukuConnectionManager.getPackageName(context) != null

        // Make a list of all permissions required by the current call detection mode that have been granted.
        val currentModeDynamicallyGrantedList = currentCallDetectionMode.requiredPermissions.filterTo(mutableSetOf()) {
            it.isGranted(context)
        }

        return Status(
            disclaimerAccepted       = preferences.isDisclaimerAccepted(),
            notificationsGranted     = PermissionChecks.hasNotificationPermission(context),
            contactsGranted          = PermissionChecks.hasContactsPermission(context),
            batteryExempted          = PermissionChecks.hasBatteryExemption(context),
            storageSelected          = RecordingStorage.prepare(context),
            shizukuRunning           = shizukuAvailable || managedRecorderConfigured,
            // We provide the context to use the Android Permission system as a fallback. Since if isShizukuAutoManageEnabled is enabled, we can assume the
            // shizuku server may not be running at the moment.
            shizukuPermissionGranted = shizukuAllowed,
            callDetectionMode = currentCallDetectionMode,
            callDetectionModeGrantedPermissions = currentModeDynamicallyGrantedList,
            audioCaptureAvailable = !shizukuAvailable || !shizukuAllowed ||
                ShizukuConnectionManager.checkServerPermission(Manifest.permission.CAPTURE_AUDIO_OUTPUT),
            microphoneGranted = BuildConfig.LOCAL_CALL_CAPTURE && PermissionChecks.hasMicrophonePermission(context),
            recordingSwitchEnabled = BuildConfig.LOCAL_CALL_CAPTURE && CallRecordingAccessibilityService.isEnabled(context)
        )
    }
}
