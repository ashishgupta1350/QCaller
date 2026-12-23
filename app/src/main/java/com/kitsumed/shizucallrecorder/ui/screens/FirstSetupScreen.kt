package com.kitsumed.shizucallrecorder.ui.screens

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.integrations.shizuku.ShizukuConnectionManager
import com.kitsumed.shizucallrecorder.onboarding.OnboardingStatus
import com.kitsumed.shizucallrecorder.phone.createOngoingCallsChannel
import com.kitsumed.shizucallrecorder.phone.ongoingCallsChannel
import com.kitsumed.shizucallrecorder.services.callDetection.CallDetectionMode
import com.kitsumed.shizucallrecorder.services.callDetection.CallDetectionOrchestrator
import com.kitsumed.shizucallrecorder.system.PersistentFolderPickerContract
import com.kitsumed.shizucallrecorder.system.openAppSettings
import com.kitsumed.shizucallrecorder.system.permissions.AppPermission
import com.kitsumed.shizucallrecorder.system.takePersistableFolderPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

private enum class SetupStep {
    Intro, DefaultPhone, Permissions, CallerBanner, CallNotifications, Screening, Shizuku, Battery, Folder, Detection, Finish
}

@SuppressLint("BatteryLife")
@Composable
internal fun FirstSetupScreen(
    preferences: AppPreferences,
    status: OnboardingStatus.Status,
    onRefresh: () -> Unit,
    recordingOnly: Boolean = false,
    onFinish: () -> Unit
) {
    val context = LocalContext.current
    var step by rememberSaveable { mutableStateOf(if (recordingOnly) SetupStep.Permissions else SetupStep.Intro) }
    var launched by rememberSaveable { mutableStateOf<SetupStep?>(null) }
    var shizukuDenied by rememberSaveable { mutableStateOf(false) }
    var folderRejected by rememberSaveable { mutableStateOf(false) }
    var detectionFailed by rememberSaveable { mutableStateOf(false) }
    val hasRecorder = BuildConfig.LOCAL_CALL_CAPTURE && ShizukuConnectionManager.isAvailable()
    val afterPermissions = if (BuildConfig.LOCAL_CALL_CAPTURE) SetupStep.CallerBanner else SetupStep.CallNotifications
    val afterScreening = if (BuildConfig.LOCAL_CALL_CAPTURE) SetupStep.Shizuku else SetupStep.Finish
    val reviewCallNotifications = Build.MANUFACTURER.equals("oneplus", ignoreCase = true) ||
        Build.MANUFACTURER.equals("oppo", ignoreCase = true)

    fun advance(next: SetupStep) {
        onRefresh()
        step = next
        launched = null
    }

    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        advance(afterPermissions)
    }
    val dialer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        advance(SetupStep.Permissions)
    }
    val callerSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onRefresh()
        if (Settings.canDrawOverlays(context)) advance(SetupStep.CallNotifications)
    }
    val notificationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onRefresh()
    }
    val screening = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        advance(afterScreening)
    }
    val recordingSwitch = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onRefresh()
    }
    val battery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        advance(SetupStep.Folder)
    }
    val folder = rememberLauncherForActivityResult(PersistentFolderPickerContract()) { uri ->
        folderRejected = uri == null || runCatching {
            context.takePersistableFolderPermission(uri)
            preferences.setRecordingFolderUri(uri)
        }.isFailure
        if (folderRejected) launched = null else advance(SetupStep.Detection)
    }

    if (BuildConfig.LOCAL_CALL_CAPTURE) DisposableEffect(Unit) {
        val changed = Shizuku.OnBinderReceivedListener { onRefresh() }
        val disconnected = Shizuku.OnBinderDeadListener { onRefresh() }
        val permission = Shizuku.OnRequestPermissionResultListener { _, result ->
            shizukuDenied = result != PackageManager.PERMISSION_GRANTED
            onRefresh()
        }
        Shizuku.addBinderReceivedListenerSticky(changed)
        Shizuku.addBinderDeadListener(disconnected)
        Shizuku.addRequestPermissionResultListener(permission)
        onDispose {
            Shizuku.removeBinderReceivedListener(changed)
            Shizuku.removeBinderDeadListener(disconnected)
            Shizuku.removeRequestPermissionResultListener(permission)
        }
    }

    LaunchedEffect(step, status.shizukuRunning, status.shizukuPermissionGranted, status.audioCaptureAvailable, status.recordingSwitchEnabled) {
        if (!BuildConfig.LOCAL_CALL_CAPTURE && step in setOf(
                SetupStep.CallerBanner, SetupStep.Shizuku, SetupStep.Battery, SetupStep.Folder, SetupStep.Detection
            )
        ) {
            advance(SetupStep.Finish)
            return@LaunchedEffect
        }
        if (step == SetupStep.Shizuku && status.shizukuRunning && status.shizukuPermissionGranted) {
            if (status.audioCaptureAvailable || status.microphoneGranted) {
                advance(SetupStep.Battery)
            } else advance(SetupStep.Finish)
            return@LaunchedEffect
        }
        if (launched == step) return@LaunchedEffect
        when (step) {
            SetupStep.DefaultPhone -> {
                val roles = context.getSystemService(RoleManager::class.java)
                if (roles == null || !roles.isRoleAvailable(RoleManager.ROLE_DIALER) ||
                    roles.isRoleHeld(RoleManager.ROLE_DIALER)) advance(SetupStep.Permissions)
                else {
                    launched = step
                    if (runCatching { dialer.launch(roles.createRequestRoleIntent(RoleManager.ROLE_DIALER)) }.isFailure) {
                        advance(SetupStep.Permissions)
                    }
                }
            }
            SetupStep.Permissions -> {
                val permissions = buildList {
                    add(Manifest.permission.CALL_PHONE)
                    add(Manifest.permission.READ_CONTACTS)
                    add(Manifest.permission.WRITE_CONTACTS)
                    add(Manifest.permission.READ_CALL_LOG)
                    add(Manifest.permission.WRITE_CALL_LOG)
                    add(Manifest.permission.READ_PHONE_STATE)
                    if (BuildConfig.LOCAL_CALL_CAPTURE) {
                        add(Manifest.permission.READ_SMS)
                        add(Manifest.permission.RECEIVE_SMS)
                        add(Manifest.permission.RECORD_AUDIO)
                    }
                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                if (permissions.isEmpty()) advance(afterPermissions) else {
                    launched = step
                    runtime.launch(permissions.toTypedArray())
                }
            }
            SetupStep.CallerBanner -> if (Settings.canDrawOverlays(context)) advance(SetupStep.CallNotifications)
            SetupStep.CallNotifications -> if (!reviewCallNotifications || !status.notificationsGranted) advance(SetupStep.Screening)
            SetupStep.Screening -> {
                val roles = context.getSystemService(RoleManager::class.java)
                if (roles == null || !roles.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) ||
                    roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) advance(afterScreening)
                else {
                    launched = step
                    if (runCatching { screening.launch(roles.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)) }.isFailure) {
                        advance(afterScreening)
                    }
                }
            }
            SetupStep.Battery -> if (status.batteryExempted) advance(SetupStep.Folder) else {
                launched = step
                if (runCatching {
                    battery.launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.fromParts("package", context.packageName, null)))
                }.isFailure) advance(SetupStep.Folder)
            }
            SetupStep.Folder -> if (status.storageSelected) advance(SetupStep.Detection) else if (!folderRejected) {
                launched = step
                if (runCatching { folder.launch(null) }.isFailure) {
                    launched = null
                    folderRejected = true
                }
            }
            // The built-in recorder needs the microphone plus QCaller's accessibility switch (the UI below
            // guides the user there). Shizuku is asked for only as a fallback when it is already running
            // on the phone and the microphone was refused.
            SetupStep.Shizuku -> if (status.microphoneGranted) {
                if (status.recordingSwitchEnabled) advance(SetupStep.Battery)
            } else if (!hasRecorder) advance(SetupStep.Battery) else if (!shizukuDenied) {
                launched = step
                shizukuDenied = runCatching { ShizukuConnectionManager.requestPermission() }.isFailure
            }
            SetupStep.Detection -> {
                launched = step
                val missing = status.callDetectionMode.requiredPermissions - status.callDetectionModeGrantedPermissions
                val elevated = missing.filterIsInstance<AppPermission.Elevated>()
                if (missing.isNotEmpty()) {
                    detectionFailed = missing.size != elevated.size ||
                        !withContext(Dispatchers.IO) { elevated.all { it.grant(context.applicationContext) } }
                }
                if (detectionFailed && status.callDetectionMode != CallDetectionMode.PhoneState &&
                    CallDetectionMode.PhoneState.requiredPermissions.all { it.isGranted(context) }) {
                    preferences.setCallDetectionMode(CallDetectionMode.PhoneState)
                    CallDetectionOrchestrator(context).syncComponents()
                    detectionFailed = false
                }
                advance(SetupStep.Finish)
            }
            SetupStep.Intro, SetupStep.Finish -> Unit
        }
    }

    val recordingReady = status.isComplete() && !detectionFailed &&
        (preferences.isAutoRecordIncomingEnabled() || preferences.isAutoRecordOutgoingEnabled())
    val pendingTitle = when (step) {
        SetupStep.DefaultPhone -> R.string.settings_default_phone
        SetupStep.Permissions -> R.string.setup_access_title
        SetupStep.CallerBanner -> R.string.setup_caller_banner_title
        SetupStep.CallNotifications -> R.string.call_channel_ongoing
        SetupStep.Screening -> R.string.setup_screening_title
        SetupStep.Battery -> R.string.setup_battery_title
        SetupStep.Folder -> R.string.setup_folder_title
        SetupStep.Shizuku, SetupStep.Detection -> R.string.setup_recorder_title
        SetupStep.Finish -> if (recordingReady) R.string.setup_ready_title else R.string.setup_finish_title
        SetupStep.Intro -> R.string.setup_welcome
    }

    Surface(color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            Modifier.fillMaxSize().safeDrawingPadding(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 22.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            item {
                SetupHero(stringResource(pendingTitle), when (step) {
                    SetupStep.Intro -> Icons.Outlined.Call
                    SetupStep.Folder -> Icons.Outlined.FolderOpen
                    SetupStep.Shizuku, SetupStep.Detection -> Icons.Outlined.GraphicEq
                    SetupStep.Finish -> Icons.Outlined.CheckCircle
                    else -> Icons.Outlined.Shield
                })
            }
            item {
                when (step) {
                    SetupStep.Intro -> {
                        SetupLine(Icons.Outlined.Call, R.string.setup_phone_title, R.string.setup_phone_body)
                        if (BuildConfig.LOCAL_CALL_CAPTURE) {
                            SetupLine(Icons.Outlined.Sms, R.string.sms_title, R.string.setup_sms_body)
                            SetupLine(Icons.Outlined.GraphicEq, R.string.setup_recorder_title, R.string.setup_recording_body)
                        }
                        SetupLine(Icons.Outlined.Shield, R.string.setup_screening_title, R.string.setup_screening_body)
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.setup_consent), style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = {
                            preferences.setDisclaimerAccepted(true)
                            advance(SetupStep.DefaultPhone)
                        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_get_started)) }
                    }
                    SetupStep.DefaultPhone, SetupStep.Permissions, SetupStep.Screening, SetupStep.Battery -> {
                        Text(stringResource(when (step) {
                            SetupStep.DefaultPhone -> R.string.settings_default_phone_prompt
                            SetupStep.Screening -> R.string.setup_screening_body
                            SetupStep.Battery -> R.string.setup_battery_body
                            else -> if (BuildConfig.LOCAL_CALL_CAPTURE) R.string.setup_access_body else R.string.setup_standard_access_body
                        }))
                    }
                    SetupStep.CallerBanner -> {
                        Text(stringResource(R.string.setup_caller_banner_body))
                        Button(onClick = {
                            runCatching {
                                callerSettings.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.fromParts("package", context.packageName, null)))
                            }
                        }) { Text(stringResource(R.string.setup_caller_banner_allow)) }
                        if (Build.VERSION.SDK_INT >= 34 &&
                            context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == false) {
                            TextButton(onClick = {
                                runCatching {
                                    callerSettings.launch(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                        Uri.fromParts("package", context.packageName, null)))
                                }
                            }) { Text(stringResource(R.string.setup_full_screen_alerts)) }
                        }
                        TextButton(onClick = { advance(SetupStep.CallNotifications) }) {
                            Text(stringResource(R.string.setup_continue))
                        }
                    }
                    SetupStep.CallNotifications -> {
                        Text(stringResource(R.string.setup_call_notifications_body))
                        Button(onClick = {
                            runCatching {
                                context.createOngoingCallsChannel()
                                notificationSettings.launch(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    .putExtra(Settings.EXTRA_CHANNEL_ID, ongoingCallsChannel))
                            }
                        }) { Text(stringResource(R.string.setup_review_call_notifications)) }
                        TextButton(onClick = { advance(SetupStep.Screening) }) { Text(stringResource(R.string.setup_continue)) }
                    }
                    SetupStep.Folder -> {
                        Text(stringResource(R.string.setup_folder_body))
                        if (folderRejected) Button(onClick = {
                            folderRejected = false
                            launched = SetupStep.Folder
                            if (runCatching { folder.launch(null) }.isFailure) folderRejected = true
                        }) { Text(stringResource(R.string.setup_choose_local)) }
                        if (folderRejected) TextButton(onClick = { advance(SetupStep.Finish) }) {
                            Text(stringResource(R.string.setup_skip))
                        }
                    }
                    SetupStep.Shizuku -> if (status.microphoneGranted) {
                        Text(stringResource(R.string.setup_accessibility_body))
                        Button(onClick = {
                            runCatching { recordingSwitch.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        }) { Text(stringResource(R.string.setup_accessibility_open)) }
                        TextButton(onClick = { runCatching { recordingSwitch.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null))) } }) {
                            Text(stringResource(R.string.setup_accessibility_app_info))
                        }
                        TextButton(onClick = { advance(SetupStep.Battery) }) { Text(stringResource(R.string.setup_skip)) }
                    } else {
                        Text(stringResource(R.string.setup_recording_access))
                        if (shizukuDenied) TextButton(onClick = {
                            shizukuDenied = false
                            shizukuDenied = runCatching { ShizukuConnectionManager.requestPermission() }.isFailure
                        }) { Text(stringResource(R.string.setup_try_again)) }
                        TextButton(onClick = { advance(SetupStep.Finish) }) { Text(stringResource(R.string.setup_skip)) }
                    }
                    SetupStep.Detection -> Text(stringResource(R.string.setup_checking_recording))
                    SetupStep.Finish -> {
                        Text(stringResource(when {
                            !BuildConfig.LOCAL_CALL_CAPTURE -> R.string.setup_standard_finish_body
                            recordingReady -> R.string.setup_ready_body
                            else -> R.string.setup_finish_body
                        }))
                        Spacer(Modifier.height(14.dp))
                        Button(onClick = {
                            preferences.finishFirstSetup()
                            onFinish()
                        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_open_app)) }
                        TextButton(onClick = { context.openAppSettings() }) { Text(stringResource(R.string.setup_system_settings)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupHero(title: String, icon: ImageVector) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.inversePrimary)
            Text(title, style = MaterialTheme.typography.displaySmall)
        }
    }
}

@Composable
private fun SetupLine(icon: ImageVector, label: Int, summary: Int) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Column {
            Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(summary), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
