/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.recording

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.IntentCompat
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.enterprise.Enterprise
import com.kitsumed.shizucallrecorder.IShellService
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.data.call.EnrichedCallData
import com.kitsumed.shizucallrecorder.data.recording.RecordingFailure
import com.kitsumed.shizucallrecorder.data.recording.RecordingPlan
import com.kitsumed.shizucallrecorder.integrations.shizuku.ShizukuConnectionManager
import com.kitsumed.shizucallrecorder.system.permissions.PermissionChecks
import com.kitsumed.shizucallrecorder.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * RecordingForegroundService is the long-running service that manage the audio-recording logic.
 */
class RecordingForegroundService : Service() {
    companion object {
        // -- Intent action for controlling and initializing the service lifecycle. --

        /** Intent action sent to this service to initialize the service and immediately start a new recording session. */
        const val ACTION_START_RECORDING = "com.kitsumed.shizucallrecorder.START_RECORDING"

        /** Intent action sent to this service to initialize and prepare the recording session in standby mode. */
        const val ACTION_STANDBY = "com.kitsumed.shizucallrecorder.STANDBY"

        /** Intent action sent to this service to stop the current recording session and kill the service. */
        const val ACTION_STOP_RECORDING = "com.kitsumed.shizucallrecorder.STOP_RECORDING"
        internal const val EXTRA_PHONE_CALL_ID = "phone_call_id"

        // -- Intent action for controlling an active recording session with notifications. --

        /** Intent action sent to this service to pause the current recording. */
        const val ACTION_PAUSE_RECORDING = "com.kitsumed.shizucallrecorder.PAUSE_RECORDING"

        /** Intent action sent to this service to resume the current recording. */
        const val ACTION_RESUME_RECORDING = "com.kitsumed.shizucallrecorder.RESUME_RECORDING"


        /**
         * Intent action sent by the standby notification's "Record" button.
         */
        const val ACTION_MANUAL_START = "com.kitsumed.shizucallrecorder.MANUAL_START_RECORDING"

        /** Intent action sent to this service when the user dismisses the notification (Android 14+). */
        const val ACTION_NOTIFICATION_DISMISSED = "com.kitsumed.shizucallrecorder.SERVICE_NOTIFICATION_DISMISSED"
        private val _serviceState = MutableStateFlow<RecordingServiceState>(RecordingServiceState.Standby())
        internal val serviceState = _serviceState.asStateFlow()
        internal val inCallControlsVisible = MutableStateFlow(false)
    }

    // ── Dependencies ──────────────────────────────────────────────────────────
    private lateinit var shizukuManager: ShizukuConnectionManager

    private lateinit var appPreferences: AppPreferences

    private lateinit var recordingPlanResolver: RecordingPlanResolver
    private lateinit var notificationHelper: RecordingNotificationHelper

    private lateinit var overlayController: RecordingOverlayController

    /** IPC stub to the privileged ShellService running in the shell process. */
    private var shellService: IShellService? = null

    /** True while the built-in recorder ([InAppRecorder]) is capturing the microphone. */
    private var usesMicrophone = false

    /** Scope for service lifecycle operations (binding, etc.) */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ── Recording session state ────────────────────────────────────────────────────────

    // ── Service lifecycle ──────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        notificationHelper = RecordingNotificationHelper(this)
        notificationHelper.createNotificationChannels()
        overlayController = RecordingOverlayController(this)

        appPreferences = AppPreferences(this)
        recordingPlanResolver = RecordingPlanResolver(this)

        // Launch a collector to do actions on the service state changes
        serviceScope.launch(Dispatchers.Main.immediate) { // Use immediate to ensure we get the initial (oldState) value on launch
            var oldState: RecordingServiceState = _serviceState.value
            combine(_serviceState, inCallControlsVisible, ::Pair).collect { (newState, inCallVisible) ->
                if (oldState != newState) {
                    updateNotification()
                    notificationHelper.handleStateChangeToasts(oldState, newState)
                    oldState = newState
                }
                if (inCallVisible || newState.metadata == null) overlayController.hideOverlay()
                else overlayController.showOverlay(newState)
            }
        }

        shizukuManager = ShizukuConnectionManager(this) {
            AppLogger.w( "Received callback from ShizukuConnectionManager: Shizuku disconnected unexpectedly. Stopping recording service...")
            // Handle cleanup if the service dies during recording
            if (_serviceState.value.isRecordingActive && !usesMicrophone) {
                notificationHelper.showErrorNotification(getString(R.string.archive_recording_failed))
                stopRecordingSessionAndService()
            }
        }

        AppLogger.d( "RecordingForegroundService initialized")
    }

    // No binding. This is a fully command-based service. All interactions are via startService with intent actions.
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Entry point for intent-based commands (START / MANUAL_START / STOP).
     *
     * Returns [Service.START_NOT_STICKY] so Android does not auto-restart the service after a process
     * kill; recording must always be explicitly triggered by an active call.
     *
     * @param intent  The intent carrying the action constant.
     * @param flags   Standard Android service start flags.
     * @param startId Unique ID for this start request (not used; state is managed manually).
     * @return [Service.START_NOT_STICKY].
     */
    private var phoneCallId: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val state = _serviceState.value
        val requestedCallId = intent?.getStringExtra(EXTRA_PHONE_CALL_ID)
        val requestedMetadata = intent?.let {
            IntentCompat.getParcelableExtra(it, EnrichedCallData.EXTRA_METADATA, EnrichedCallData::class.java)
        }
        if (action == ACTION_STOP_RECORDING || action == ACTION_PAUSE_RECORDING || action == ACTION_RESUME_RECORDING) {
            if (requestedCallId != null && requestedCallId != phoneCallId) {
                if (state.metadata == null) stopSelf(startId)
                return START_NOT_STICKY
            }
            if (requestedMetadata != null && requestedMetadata != state.metadata) {
                if (state.metadata == null) stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        val currentMeta = requestedMetadata ?: state.metadata

        // Quickly show a notification to satisfy Android's foreground service requirements,
        // as starting/waiting for Shizuku can take long enough for the OS to kill the service.
        updateNotification()

        when (action) {
            ACTION_START_RECORDING, ACTION_MANUAL_START -> {
                if (state.isRecordingActive || state.isStarting) {
                    AppLogger.w( "Start request ignored. A session is already on-going.")
                    return START_NOT_STICKY
                }

                // At this point, we should already have the metadata from the intents, if it's missing, there's a logic error to be fixed.
                if (currentMeta == null) {
                    AppLogger.e( "Start request received without metadata. Cannot start recording session.")
                    notificationHelper.showErrorNotification(getString(R.string.recording_unexpected_error))
                    stopRecordingSessionAndService()
                    return START_NOT_STICKY // We won't reach this anyway.
                }

                phoneCallId = requestedCallId
                val starting = RecordingServiceState.Starting(currentMeta)
                _serviceState.value = starting

                // Built-in recorder: no Shizuku needed, records the microphone inside QCaller's own process.
                if (shouldUseInAppRecorder()) {
                    AppLogger.i("Using the built-in recorder (microphone source ${appPreferences.getInAppAudioSource()}).")
                    usesMicrophone = true
                    updateNotification()
                    startNewRecordingSession(InAppRecorder(), currentMeta, recordingPlanResolver.resolveInApp())
                    if (_serviceState.value === starting) {
                        usesMicrophone = false
                        phoneCallId = null
                        _serviceState.value = RecordingServiceState.Standby(currentMeta)
                    }
                    return START_NOT_STICKY
                }

                // If enabled in the user preferences, we try to start the Shizuku as we are now starting the recording.
                tryStartShizukuServer()

                serviceScope.launch {
                    try {
                        // Wait for Shizuku server to be available
                        check(ShizukuConnectionManager.waitForServer()) { "Recording helper did not start" }
                        val service = shizukuManager.getShellService()
                        if (_serviceState.value !== starting) return@launch
                        shellService = service // update local ref
                        startNewRecordingSession(service, currentMeta)
                    } catch (e: SecurityException) { // Shizuku permission not granted
                        if (_serviceState.value !== starting) return@launch
                        AppLogger.e( "Shizuku permission was denied / not granted", e)
                        notificationHelper.showErrorNotification(getString(R.string.archive_recording_failed))
                        stopRecordingSessionAndService()
                    } catch (e: Exception) { // Shizuku not running or other binding connection errors
                        // Don't catch coroutine cancellations, they are used for cleanup. This creates a false error notification when everything's fine.
                        if (e is CancellationException) throw e
                        if (_serviceState.value !== starting) return@launch

                        AppLogger.e( "Failed to perform ShellService binding with Shizuku. Ensure it is running, else look at error related to failed binding.", e)
                        notificationHelper.showErrorNotification(getString(R.string.archive_recording_failed))
                        stopRecordingSessionAndService()
                    } finally {
                        _serviceState.update { currentState ->
                            // If we failed to start the recording session, we should return to standby state with the current metadata.
                            if (currentState === starting) {
                                phoneCallId = null
                                RecordingServiceState.Standby(currentMeta)
                            } else {
                                currentState
                            }
                        }
                    }
                }
            }

            ACTION_STANDBY -> {
                if (state.isRecordingActive || state.isStarting) return START_NOT_STICKY
                _serviceState.update { RecordingServiceState.Standby(currentMeta) }
                serviceScope.launch {
                    // If enabled in the user preferences, we try to start the Shizuku server as early as possible (in the standby state, RINGING/OUTGOING),
                    // increasing the chance it's ready by the time we need it. But this means Shizuku will be running without the user starting the recording yet.
                    if (!appPreferences.isShizukuStartOnRecordEnabled()) {
                        tryStartShizukuServer()
                    }
                    AppLogger.i( "Entered standby for ${currentMeta?.direction} call")
                }
            }

            ACTION_PAUSE_RECORDING -> {
                _serviceState.update { currentState ->
                    if (currentState is RecordingServiceState.Active) {
                        currentState.session.pause() // Pause the recording session
                        currentState.copy(isPaused = true) // Update the service state to reflect the paused state
                    } else {
                        currentState
                    }
                }
            }

            ACTION_RESUME_RECORDING -> {
                _serviceState.update { currentState ->
                    if (currentState is RecordingServiceState.Active) {
                        currentState.session.resume()
                        currentState.copy(isPaused = false)
                    } else {
                        currentState
                    }
                }
            }

            ACTION_STOP_RECORDING -> stopRecordingSessionAndService()
            ACTION_NOTIFICATION_DISMISSED -> {
                AppLogger.d( "Ongoing foreground service notification dismissed by user (Android 14+), reposting.")
                updateNotification()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Tries to start the Shizuku server if "Auto-manage Shizuku" is enabled in the user preferences.
     * If the auth key is missing, shows an error notification and stops the service since we won't be able to record without Shizuku.
     * **This does not check the user preference for if shizuku should only start when recording or directly at standby**.
     */
    private fun tryStartShizukuServer() {
        if (appPreferences.isShizukuAutoManageEnabled() && !ShizukuConnectionManager.isAvailable()) {
            val authKey = appPreferences.getShizukuAuthKey()
            if (authKey.isNotBlank()) {
                ShizukuConnectionManager.startServer(this, authKey)
            } else {
                notificationHelper.showErrorNotification(getString(R.string.archive_recording_failed))
                stopRecordingSessionAndService()
            }
        }
    }

    override fun onDestroy() {
        // Always clean up, even if the OS kills the service mid-recording.
        // This is the guaranteed last callback before the service process is cleaned up.
        AppLogger.v( "RecordingForegroundService is destroying... Ensuring cleanup...")
        serviceScope.cancel()
        overlayController.hideOverlay()
        stopRecordingSessionAndService()
        shizukuManager.unbind()
        if (appPreferences.isShizukuAutoManageEnabled() && !appPreferences.isShizukuKeepAliveEnabled()) {
            ShizukuConnectionManager.stopServer(this, appPreferences.getShizukuAuthKey())
        }
        super.onDestroy()
    }

    // ── Service internal logic ───────────────────────────────────────

    /**
     * Starts a new recording session based on the provided parameters.
     *
     * If a session is already active, this method will log a warning and return without starting a new session.
     *
     * @param service The [IShellService] instance to use for recording.
     * @param metadata The [EnrichedCallData] containing call information for the recording session.
     */
    private fun startNewRecordingSession(
        service: IShellService,
        metadata: EnrichedCallData,
        plan: RecordingPlan = recordingPlanResolver.resolve(metadata)
    ) {
        if (_serviceState.value.isRecordingActive) {
            AppLogger.w("startNewRecordingSession() called while a session is already active – ignoring")
            return
        }

        AppLogger.i("Resolved final recording plan: $plan")

        val activeSession = try {
            RecordingSession(
                context = this,
                remoteService = service,
                initializationMetadata = metadata,
                plan = plan,
                // Handle events reported by the remote recording engine
                listener = object : RecordingSession.SessionListener {
                    override fun onSessionFailed(failure: RecordingFailure) {
                        serviceScope.launch {
                            val userFriendlyMessage = getString(failure.descriptionResId)
                            AppLogger.w("Recording session was notified of a failure with error: $failure. Showing user-friendly message: $userFriendlyMessage")
                            notificationHelper.showErrorNotification(userFriendlyMessage)
                            stopRecordingSessionAndService()
                        }
                    }
                }
            )
        } catch (e: RecordingSession.InitializationException) {
            AppLogger.e(e.message ?: "Empty Message.", "Remote recording engine reported: $e")
            notificationHelper.showErrorNotification(e.userFriendlyMessage)
            stopRecordingSessionAndService()
            return
        }

        _serviceState.update {
            RecordingServiceState.Active(
                session = activeSession,
                isPaused = false,
                metadata = metadata
            )
        }

        AppLogger.i("The recording session has been started successfully. Service state updated to Active.")
    }

    /**
     * Stops the current recording session (if any) and stops the foreground service.
     */
    /**
     * True when the Shizuku recorder is not ready but QCaller may use the microphone itself.
     * Shizuku is kept only as a silent fallback for phones where it is already set up.
     */
    private fun shouldUseInAppRecorder(): Boolean {
        val shizukuReady = ShizukuConnectionManager.isAvailable() && ShizukuConnectionManager.hasPermission()
        val shizukuManaged = appPreferences.isShizukuAutoManageEnabled() && appPreferences.getShizukuAuthKey().isNotBlank()
        return !shizukuReady && !shizukuManaged && PermissionChecks.hasMicrophonePermission(this)
    }

    private fun stopRecordingSessionAndService() {
        usesMicrophone = false
        phoneCallId = null
        val activeSession = (_serviceState.value as? RecordingServiceState.Active)?.session

        if (activeSession == null) {
            AppLogger.d("No active session, exiting standby state, removing foreground notification and stopping service.")
            _serviceState.value = RecordingServiceState.Standby()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        AppLogger.i("Stopping active recording session, removing foreground notification and stopping service...")
        activeSession.release()
        activeSession.currentRecordingUri?.let {
            RecordingStorage.recordingFinished(applicationContext, it)
            val call = activeSession.initializationMetadata
            Enterprise.recordingFinished(applicationContext, it, call.getBestNumber(), call.direction)
        }

        // If the user has enabled post-recording file actions, show a notification with options.
        if (appPreferences.isPostRecordingFileActionsNotificationEnabled()) {
            activeSession.currentRecordingUri?.let { filePathUri ->
                activeSession.initializationMetadata.let { metadata ->

                    // Ensure the file was written and exists
                    if (RecordingStorage.length(applicationContext, filePathUri) > 0) {
                        AppLogger.d("Showing post-recording notification for user actions.")

                        notificationHelper.showPostCallNotification(
                            filePathUri,
                            metadata
                        )
                    }
                }
            }
        }

        _serviceState.update {
            RecordingServiceState.Standby(null)
        }

        AppLogger.i("Recording session stopped and resources released. Stopping foreground service.")

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf() // Stop the service since the session is over
    }

    /**
     * Updates the foreground service notification based on the current state (Recording or Standby).
     */
    private fun updateNotification() {
        val notification = notificationHelper.getServiceNotification(_serviceState.value)
        startForegroundWithType(notification)
    }


    /**
     * Calls [startForeground] with the appropriate [ServiceInfo] foreground service type.
     *
     * @see <a href="https://developer.android.com/guide/components/foreground-services#background-start-restriction">Foreground Service Restrictions (Android 12+)</a>
     * @param notification The notification to display while in the foreground.
     */
    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            // specialUse is the best type to use from Android 14+ for our call recording use-cases.
            // See: https://developer.android.com/about/versions/14/changes/fgs-types-required#special-use
            // The built-in recorder also needs the microphone type, or Android 14+ feeds it silence.
            if (usesMicrophone) {
                try {
                    startForeground(
                        RecordingNotificationHelper.SERVICE_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                    return
                } catch (e: SecurityException) {
                    AppLogger.w("Android refused the microphone foreground type (app not in an eligible state).", e)
                }
            }
            startForeground(
                RecordingNotificationHelper.SERVICE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else if (usesMicrophone) {
            startForeground(
                RecordingNotificationHelper.SERVICE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            // Android 11-13 uses the not yet restricted Data Sync type.
            // Starting Android 15, dataSync type is restricted to a total of 6 hours runtime in a specific time period.
            startForeground(
                RecordingNotificationHelper.SERVICE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        }
    }
}
