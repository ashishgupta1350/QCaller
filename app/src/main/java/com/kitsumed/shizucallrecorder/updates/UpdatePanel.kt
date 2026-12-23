package com.kitsumed.shizucallrecorder.updates

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.phone.openIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class UpdateFileProvider : FileProvider()

@Composable
internal fun UpdatePanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf(AppUpdates.saved(context)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<Int?>(null) }

    fun install(update: QCallerRelease) {
        busy = true
        status = R.string.updates_downloading
        scope.launch {
            try {
                val intent = AppUpdates.download(context, update)
                if (!context.openIntent(intent)) status = R.string.updates_install_error
                else status = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = R.string.updates_download_error
            } finally {
                busy = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) release?.let(::install)
        else status = R.string.updates_needs_permission
    }

    Column {
        TextButton(enabled = !busy, onClick = {
            busy = true
            status = null
            scope.launch {
                try {
                    release = AppUpdates.check(context, force = true)
                    status = if (release == null) R.string.updates_current else null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    status = R.string.updates_check_error
                } finally {
                    busy = false
                }
            }
        }) { Text(stringResource(R.string.updates_check)) }
        release?.let { update ->
            Text(stringResource(R.string.updates_available, update.version), style = MaterialTheme.typography.titleMedium)
            if (BuildConfig.LOCAL_CALL_CAPTURE) Button(enabled = !busy, onClick = {
                if (context.packageManager.canRequestPackageInstalls()) install(update)
                else try {
                    permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                } catch (_: RuntimeException) {
                    status = R.string.updates_needs_permission
                }
            }) { Text(stringResource(R.string.updates_install)) }
            TextButton(onClick = { context.openIntent(Intent(Intent.ACTION_VIEW,
                Uri.parse("https://github.com/ashishgupta1350/QCaller/releases/tag/v${update.version}"))) }) {
                Text(stringResource(R.string.updates_release_notes))
            }
        }
        status?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}
