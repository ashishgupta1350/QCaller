package com.kitsumed.shizucallrecorder.phone

import android.app.Application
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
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

internal data class CardFields(val name: String, val number: String, val email: String)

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

/** Reads the card outside the screen, so turning the phone doesn't lose the photo or its text. */
internal class CardScanViewModel(application: Application) : AndroidViewModel(application) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
    var found by mutableStateOf<CardFields?>(null)

    fun recognize(uri: Uri, photo: File?) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                val card = withContext(Dispatchers.IO) {
                    val image = InputImage.fromFilePath(getApplication(), uri)
                    val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    try {
                        parseCard(Tasks.await(reader.process(image), 35, TimeUnit.SECONDS).text)
                    } finally {
                        reader.close()
                    }
                }
                if (card.name.isBlank() && card.number.isBlank() && card.email.isBlank()) error = R.string.scan_no_text
                else found = card
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = R.string.scan_unavailable
            } finally {
                photo?.delete()
                busy = false
            }
        }
    }
}

@Composable
internal fun CardScanner(onClose: () -> Unit) {
    val context = LocalContext.current
    val scan: CardScanViewModel = viewModel()
    val busy = scan.busy
    val error = scan.error
    var name by rememberSaveable { mutableStateOf("") }
    var number by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    val photo = remember(context) { File(context.cacheDir, "scans/contact-card.jpg") }
    LaunchedEffect(scan.found) {
        val card = scan.found ?: return@LaunchedEffect
        name = card.name
        number = card.number
        email = card.email
        scan.found = null
    }
    LaunchedEffect(Unit) { if (!busy) scan.error = null }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scan.recognize(uri, photo = null)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        if (saved && photo.exists()) {
            scan.recognize(FileProvider.getUriForFile(context, "${context.packageName}.recordings", photo), photo)
        } else photo.delete()
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(stringResource(R.string.phone_scan_card)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.scan_prompt))
                Button(enabled = !busy, onClick = {
                    scan.error = null
                    if (runCatching {
                        photo.parentFile?.mkdirs()
                        photo.delete()
                        camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.recordings", photo))
                    }.isFailure) scan.error = R.string.scan_camera_unavailable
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
                else scan.error = R.string.contact_editor_unavailable
            }) { Text(stringResource(R.string.contact_save)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onClose) { Text(stringResource(R.string.general_close)) }
        }
    )
}
