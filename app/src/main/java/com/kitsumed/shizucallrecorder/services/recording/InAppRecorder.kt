package com.kitsumed.shizucallrecorder.services.recording

import android.os.ParcelFileDescriptor
import com.kitsumed.shizucallrecorder.ILogCallback
import com.kitsumed.shizucallrecorder.IRecordingCallback
import com.kitsumed.shizucallrecorder.IShellService
import com.kitsumed.shizucallrecorder.data.recording.RecordingPlan
import com.kitsumed.shizucallrecorder.services.shell.recording.ShellRecordingEngine

/**
 * Built-in recorder that runs the recording engine inside QCaller's own process.
 *
 * It needs only the RECORD_AUDIO permission, so it works without Shizuku, ADB or root.
 * It can capture microphone sources only (MIC, VOICE_RECOGNITION, VOICE_COMMUNICATION, CAMCORDER);
 * VOICE_CALL / VOICE_DOWNLINK need the system-only CAPTURE_AUDIO_OUTPUT permission.
 *
 * Implements [IShellService] so [RecordingSession] can drive it exactly like the Shizuku shell service.
 */
class InAppRecorder : IShellService.Stub() {
    private val engine = ShellRecordingEngine()

    override fun setLogCallback(appLoggerCallback: ILogCallback?, isRedactionEnabled: Boolean) = Unit

    override fun startRecording(outputFile: ParcelFileDescriptor, plan: RecordingPlan, callback: IRecordingCallback) =
        engine.start(outputFile, plan, callback)

    override fun stopRecording() = engine.stop()
    override fun pauseRecording() = engine.pause()
    override fun resumeRecording() = engine.resume()

    override fun grantAppOpByPackage(packageName: String?, opName: String?, userProfileId: Int) = false
    override fun grantAppOpByUid(uid: Int, opName: String?, userProfileId: Int) = false
    override fun grantRole(packageName: String?, roleName: String?, userProfileId: Int) = false
    override fun destroy() = engine.stop()
}
