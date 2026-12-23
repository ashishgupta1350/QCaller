package com.kitsumed.shizucallrecorder.drive

import android.app.Activity
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DriveBackupPanel() {
    val context = LocalContext.current
    val app = context.applicationContext
    val store = remember(app) { DriveBackupStore.get(app) }
    val client = remember(context) { Identity.getAuthorizationClient(context) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    val status by produceState<DriveBackupStore.Status?>(null, store) {
        store.revisions.collect { value = withContext(Dispatchers.IO) { store.status() } }
    }

    fun reportAuthFailure(error: Throwable) {
        busy = false
        val code = (error as? ApiException)?.statusCode
        if (code == CommonStatusCodes.CANCELED) return
        Log.w("QCallerDrive", "Folder authorization failed with status ${code ?: error.javaClass.simpleName}")
        message = when (code) {
            CommonStatusCodes.DEVELOPER_ERROR -> R.string.drive_registration_error
            CommonStatusCodes.NETWORK_ERROR -> R.string.drive_network_error
            else -> R.string.drive_pick_error
        }
    }

    fun saveSelection(result: AuthorizationResult) {
        val token = result.accessToken
        val picked = result.tokenResponseParams?.getString("picked_file_ids")?.takeIf(String::isNotBlank)
        val id = picked ?: status?.folder?.id
        if (token.isNullOrBlank() || id == null || !id.matches(Regex("[A-Za-z0-9_-]{1,150}"))) {
            busy = false
            message = R.string.drive_selection_error
            return
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val folder = DriveApi(token).destination(id)
                    DriveBackup.connect(app, folder)
                }
                message = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val detail = (error as? DriveApi.HttpError)?.let { "${it.status}/${it.reason}" }
                Log.w("QCallerDrive", "Could not confirm writable Drive folder ${detail.orEmpty()}")
                message = R.string.drive_folder_error
            } finally {
                busy = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { response ->
        busy = false
        if (response.resultCode == Activity.RESULT_OK) {
            busy = true
            try {
                saveSelection(client.getAuthorizationResultFromIntent(response.data))
            } catch (error: Exception) {
                reportAuthFailure(error)
            }
        } else if (response.data != null) {
            runCatching { client.getAuthorizationResultFromIntent(response.data) }
                .onFailure(::reportAuthFailure)
        }
    }

    fun runAction(success: Int? = null, action: () -> Unit) {
        busy = true
        message = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                message = success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = R.string.drive_action_error
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val current = status
        val folder = current?.folder
        Text(folder?.name ?: stringResource(R.string.drive_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.drive_explanation))
        Text(stringResource(R.string.drive_sharing), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (folder == null) Text(stringResource(R.string.drive_picker_tip))
        if (folder != null) {
            Text(folder.account, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.drive_counts, current.pending, current.uploaded))
            if (current.duplicates > 0) Text(stringResource(R.string.drive_duplicates, current.duplicates))
            if (current.unavailable > 0) Text(stringResource(R.string.drive_unavailable, current.unavailable))
            current.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!BuildConfig.LOCAL_CALL_CAPTURE && remember(current) { AppPreferences(app).getPhoneRecordingFolderUri() } == null) {
                Text(stringResource(R.string.drive_link_folder), color = MaterialTheme.colorScheme.error)
            }
        }
        message?.let {
            Text(stringResource(it), color = if (it == R.string.drive_test_queued) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else MaterialTheme.colorScheme.error)
        }
        Button(enabled = !busy && current != null, onClick = {
            busy = true
            message = null
            client.authorize(driveAuthorization(pickFolder = true))
                .addOnSuccessListener { result ->
                    val pendingIntent = result.pendingIntent
                    if (pendingIntent != null) {
                        try {
                            picker.launch(IntentSenderRequest.Builder(pendingIntent).build())
                        } catch (error: IllegalStateException) {
                            reportAuthFailure(error)
                        }
                    } else {
                        saveSelection(result)
                    }
                }.addOnFailureListener(::reportAuthFailure).addOnCanceledListener { busy = false }
        }) {
            Text(stringResource(if (folder == null) R.string.drive_connect else R.string.drive_reconnect))
        }
        if (folder != null) {
            OutlinedButton(enabled = !busy, onClick = {
                runAction { DriveBackup.requestSync(app, append = true) }
            }) { Text(stringResource(R.string.drive_sync)) }
            OutlinedButton(enabled = !busy, onClick = {
                runAction(R.string.drive_test_queued) { DriveBackup.queueTestRecording(app) }
            }) { Text(stringResource(R.string.drive_test)) }
            TextButton(enabled = !busy, onClick = {
                runAction { DriveBackup.disconnect(app) }
            }) { Text(stringResource(R.string.drive_disconnect)) }
        }
    }
}
