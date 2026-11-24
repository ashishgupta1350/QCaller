package com.kitsumed.shizucallrecorder.phone

import android.net.Uri
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.kitsumed.shizucallrecorder.R
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class CardFields(val name: String, val number: String, val email: String)

private fun parseCard(text: String): CardFields {
    val mail = Patterns.EMAIL_ADDRESS.matcher(text)
    val phone = Patterns.PHONE.matcher(text)
    val email = if (mail.find()) mail.group().orEmpty() else ""
    var number = ""
    while (phone.find()) {
        val candidate = phone.group().orEmpty().trim()
        if (candidate.count(Char::isDigit) in 7..15) {
            number = candidate
            break
        }
    }
    val name = text.lineSequence().map(String::trim).firstOrNull { line ->
        line.length in 3..50 && line.count(Char::isLetter) >= 3 &&
            line.none { it.isDigit() || it in "@/#:" } && !line.contains("www.", ignoreCase = true)
    }.orEmpty()
    return CardFields(name, number, email)
}

@Composable
internal fun CardScanner(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    var number by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val photo = remember(context) { File(context.cacheDir, "scans/contact-card.jpg") }

    fun recognize(uri: Uri, fromCamera: Boolean) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val card = withContext(Dispatchers.IO) {
                    val image = InputImage.fromFilePath(context, uri)
                    val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    try {
                        parseCard(Tasks.await(reader.process(image), 35, TimeUnit.SECONDS).text)
                    } finally {
                        reader.close()
                    }
                }
                if (card.name.isBlank() && card.number.isBlank() && card.email.isBlank()) {
                    error = R.string.scan_no_text
                } else {
                    name = card.name
                    number = card.number
                    email = card.email
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = R.string.scan_unavailable
            } finally {
                if (fromCamera) photo.delete()
                busy = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) recognize(uri, fromCamera = false)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        if (saved && photo.exists()) {
            recognize(FileProvider.getUriForFile(context, "${context.packageName}.recordings", photo), fromCamera = true)
        } else photo.delete()
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.phone_scan_card)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.scan_prompt))
                Button(enabled = !busy, onClick = {
                    error = null
                    if (runCatching {
                        photo.parentFile?.mkdirs()
                        photo.delete()
                        camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.recordings", photo))
                    }.isFailure) error = R.string.scan_camera_unavailable
                }) { Text(stringResource(R.string.scan_take_photo)) }
                TextButton(enabled = !busy, onClick = { picker.launch("image/*") }) {
                    Text(stringResource(R.string.scan_choose_photo))
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                    label = { Text(stringResource(R.string.contact_name)) })
                OutlinedTextField(number, { number = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    label = { Text(stringResource(R.string.phone_number)) })
                OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    label = { Text(stringResource(R.string.contact_email)) })
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && listOf(name, number, email).any(String::isNotBlank), onClick = {
                if (context.openContactEditor(name.trim(), number.trim(), email.trim())) onClose()
                else error = R.string.contact_editor_unavailable
            }) { Text(stringResource(R.string.contact_save)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onClose) { Text(stringResource(R.string.general_close)) }
        }
    )
}
