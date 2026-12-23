package com.kitsumed.shizucallrecorder.enterprise

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.phone.PhoneTone

/** Longer chats are shown as a preview, because an editable field this long makes the phone stutter. */
private const val EDITABLE_CHAT = 6_000

// ---------------------------------------------------------------- Shared pieces of the Leads screens

@Composable
internal fun LeadAvatar(name: String, size: Dp = 44.dp, tone: PhoneTone? = null) {
    Surface(Modifier.size(size), shape = CircleShape, color = tone?.tint ?: MaterialTheme.colorScheme.secondaryContainer) {
        Box(contentAlignment = Alignment.Center) {
            Text(EnterpriseRules.initials(name), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                color = tone?.ink ?: MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
internal fun StagePill(stage: String, label: String) {
    val colors = MaterialTheme.colorScheme
    val (background, ink) = when (stage) {
        "new" -> colors.primaryContainer to colors.onPrimaryContainer
        "booked" -> colors.primary to colors.onPrimary
        "lost" -> colors.surfaceVariant to colors.onSurfaceVariant
        else -> colors.secondaryContainer to colors.onSecondaryContainer
    }
    Surface(shape = CircleShape, color = background) {
        Text(label, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), color = ink, maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
    }
}

/** A choice whose selected state stands out on any card; the default one is almost invisible in dialogs. */
@Composable
internal fun ChoiceChip(selected: Boolean, onClick: () -> Unit, label: @Composable () -> Unit, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    FilterChip(selected, onClick, label, enabled = enabled, shape = CircleShape, colors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = colors.primary, selectedLabelColor = colors.onPrimary))
}

/** One card of the lead screen. */
@Composable
internal fun LeadCard(title: String, action: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(start = 18.dp, end = 18.dp, top = if (action == null) 16.dp else 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                action?.invoke()
            }
            content()
        }
    }
}

@Composable
internal fun Fact(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(0.38f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(0.62f), style = MaterialTheme.typography.bodyMedium)
    }
}

/** A full-height sheet with a title, a scrolling body and one main button that stays above the keyboard. */
@Composable
private fun LeadSheet(
    title: Int,
    busy: Boolean,
    confirm: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    Dialog(onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.padding(horizontal = 12.dp).imePadding().widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(top = 10.dp, bottom = 20.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = onDismiss, enabled = !busy) { Icon(Icons.Outlined.Close, stringResource(R.string.general_close)) }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
                Button(onClick = onConfirm, enabled = !busy, shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(min = 52.dp)) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Text(stringResource(confirm))
                }
            }
        }
    }
}

@Composable
internal fun WideButton(icon: ImageVector, text: Int, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, main: Boolean = false) {
    val content: @Composable () -> Unit = {
        Icon(icon, null, Modifier.padding(end = 8.dp).size(20.dp))
        Text(stringResource(text), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val size = modifier.heightIn(min = 52.dp)
    if (main) Button(onClick, size, enabled, shape = MaterialTheme.shapes.large, contentPadding = PaddingValues(horizontal = 12.dp)) { content() }
    else FilledTonalButton(onClick, size, enabled, shape = MaterialTheme.shapes.large, contentPadding = PaddingValues(horizontal = 12.dp)) { content() }
}

// ---------------------------------------------------------------- Add WhatsApp lead

@Composable
internal fun AddWhatsAppLeadDialog(viewModel: EnterpriseViewModel, form: LeadForm) {
    LeadSheet(R.string.enterprise_whatsapp_add, form.busy, R.string.enterprise_whatsapp_save_lead,
        onConfirm = viewModel::saveWhatsAppLead, onDismiss = viewModel::closeLeadForm) {
        form.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedTextField(form.phone, { value -> viewModel.editLeadForm { it.copy(phone = value.take(30), phoneError = false) } },
            Modifier.fillMaxWidth(), enabled = !form.busy, singleLine = true, shape = MaterialTheme.shapes.large,
            label = { Text(stringResource(R.string.enterprise_whatsapp_phone)) },
            isError = form.phoneError,
            supportingText = if (form.phoneError) { { Text(stringResource(R.string.enterprise_whatsapp_phone_error)) } } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
        OutlinedTextField(form.name, { value -> viewModel.editLeadForm { it.copy(name = value.take(120)) } },
            Modifier.fillMaxWidth(), enabled = !form.busy, singleLine = true, shape = MaterialTheme.shapes.large,
            label = { Text(stringResource(R.string.enterprise_whatsapp_name)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words))
        ChatField(form.chat, form.busy, R.string.enterprise_whatsapp_chat_optional) { text ->
            viewModel.editLeadForm {
                // An unsaved contact's number is in the pasted chat, so it doesn't have to be typed.
                it.copy(chat = text, phone = it.phone.ifBlank { EnterpriseRules.phoneInChat(text).orEmpty() }, phoneError = false)
            }
        }
    }
}

// ---------------------------------------------------------------- The chat on the lead screen

@Composable
internal fun WhatsAppChatCard(chat: CrmChat?, busy: Boolean, labels: NeedLabels, onPaste: () -> Unit) {
    LeadCard(stringResource(R.string.enterprise_whatsapp_chat)) {
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        if (chat == null) {
            Text(stringResource(R.string.enterprise_whatsapp_empty), style = MaterialTheme.typography.bodyMedium, color = muted)
        } else {
            Text(pluralStringResource(R.plurals.enterprise_whatsapp_count, chat.messageCount, chat.messageCount,
                DateUtils.getRelativeTimeSpanString(chat.lastMessageAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()),
                style = MaterialTheme.typography.bodySmall, color = muted)
            if (chat.status == "queued") Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.enterprise_whatsapp_reading), style = MaterialTheme.typography.bodyMedium, color = muted)
            }
            if (chat.status == "failed") Text(stringResource(R.string.enterprise_whatsapp_failed), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error)
            chat.summary?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            chat.budget?.let { Fact(stringResource(labels.budget), it) }
            chat.configuration?.let { Fact(stringResource(labels.configuration), it) }
            chat.purpose?.let { Fact(stringResource(labels.purpose), it) }
            chat.nextStep?.let { Fact(stringResource(R.string.enterprise_whatsapp_next), it) }
        }
        WideButton(Icons.Outlined.ContentPaste,
            if (chat == null) R.string.enterprise_whatsapp_paste else R.string.enterprise_whatsapp_paste_newer,
            onClick = { onPaste() }, modifier = Modifier.fillMaxWidth(), enabled = !busy)
    }
}

@Composable
internal fun PasteChatDialog(draft: String, busy: Boolean, error: String?, onChange: (String) -> Unit, onSave: () -> Unit, onDismiss: () -> Unit) {
    LeadSheet(R.string.enterprise_whatsapp_paste, busy, R.string.enterprise_whatsapp_save_chat, onConfirm = onSave, onDismiss = onDismiss) {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(stringResource(R.string.enterprise_whatsapp_how), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        ChatField(draft, busy, R.string.enterprise_whatsapp_chat, onChange)
    }
}

@Composable
private fun ChatField(text: String, busy: Boolean, label: Int, onChange: (String) -> Unit) {
    val context = LocalContext.current
    var nothingCopied by remember { mutableStateOf(false) }
    if (text.length <= EDITABLE_CHAT) OutlinedTextField(text, { nothingCopied = false; onChange(it) },
        Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 260.dp), enabled = !busy, shape = MaterialTheme.shapes.large,
        label = { Text(stringResource(label)) })
    else Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.enterprise_whatsapp_long, text.length), style = MaterialTheme.typography.labelLarge)
            Text(text.take(400), maxLines = 5, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { onChange("") }, enabled = !busy) { Text(stringResource(R.string.enterprise_whatsapp_clear)) }
        }
    }
    if (text.isBlank()) WideButton(Icons.Outlined.ContentPaste, R.string.enterprise_whatsapp_paste, enabled = !busy, modifier = Modifier.fillMaxWidth(),
        onClick = {
            val copied = copiedText(context)
            nothingCopied = copied == null
            if (copied != null) onChange(copied)
        })
    if (nothingCopied) Text(stringResource(R.string.enterprise_whatsapp_nothing_copied), color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall)
}

/** Text on the clipboard. Read only when the user taps a paste button. */
internal fun copiedText(context: Context): String? = context.getSystemService(ClipboardManager::class.java)?.primaryClip
    ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.takeIf(String::isNotBlank)

/** Opens the chat with [phone], with [message] typed but not sent. Android asks which app when both WhatsApp and WhatsApp Business are installed. */
internal fun Context.openWhatsApp(phone: String, message: String? = null): Boolean {
    val digits = (EnterpriseRules.normalizePhone(phone) ?: return false).removePrefix("+")
    val text = message?.let(Uri::encode)
    return listOf("whatsapp://send?phone=$digits" + text?.let { "&text=$it" }.orEmpty(),
        "https://wa.me/$digits" + text?.let { "?text=$it" }.orEmpty()).any { address ->
        try {
            startActivity(Intent(Intent.ACTION_VIEW, address.toUri()))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
