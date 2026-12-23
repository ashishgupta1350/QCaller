package com.kitsumed.shizucallrecorder.ui.screens

import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kitsumed.shizucallrecorder.BuildConfig
import com.kitsumed.shizucallrecorder.R
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.enterprise.EnterpriseSession
import com.kitsumed.shizucallrecorder.phone.EdgeColor
import com.kitsumed.shizucallrecorder.phone.IncomingEdgeLighting
import com.kitsumed.shizucallrecorder.phone.PhoneOptions
import com.kitsumed.shizucallrecorder.phone.SpeedDialEntry
import com.kitsumed.shizucallrecorder.phone.openIntent
import com.kitsumed.shizucallrecorder.phone.isDefaultPhoneApp

@Composable
internal fun SettingsOverview(
    onNavigate: (ArchiveSettingsPage) -> Unit,
    onSetup: () -> Unit
) {
    val context = LocalContext.current
    val roles = context.getSystemService(RoleManager::class.java)
    var defaultPhone by remember { mutableStateOf(context.isDefaultPhoneApp()) }
    val selectPhone = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        defaultPhone = context.isDefaultPhoneApp()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { defaultPhone = context.isDefaultPhoneApp() }
    val session = remember(context) { EnterpriseSession.get(context) }
    val company by session.account.collectAsStateWithLifecycle()
    val crmEnabled by session.enabled.collectAsStateWithLifecycle()
    SettingsList {
        PreferenceGroup {
            RecordingSwitch(R.string.phone_crm_toggle, crmEnabled, session::setEnabled)
            if (!crmEnabled) return@PreferenceGroup
            SettingsDivider()
            val paired = company
            SettingsLink(stringResource(R.string.enterprise_company_title),
                if (paired != null) stringResource(R.string.enterprise_company_summary_paired,
                    paired.settings?.companyName ?: paired.server.substringAfter("://"))
                else stringResource(R.string.enterprise_company_summary)) { onNavigate(ArchiveSettingsPage.Company) }
        }
        PreferenceGroup {
            if (roles?.isRoleAvailable(RoleManager.ROLE_DIALER) == true) {
                SettingsLink(R.string.settings_default_phone,
                    if (defaultPhone) R.string.settings_default_phone_active else R.string.settings_default_phone_prompt) {
                    if (defaultPhone) openSystem(context, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, Settings.ACTION_SETTINGS)
                    else selectPhone.launch(roles.createRequestRoleIntent(RoleManager.ROLE_DIALER))
                }
                SettingsDivider()
                if (defaultPhone && android.os.Build.VERSION.SDK_INT >= 34) {
                    SettingsLink(R.string.caller_full_screen_setting, R.string.caller_full_screen_help) {
                        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            Uri.fromParts("package", context.packageName, null))) }
                    }
                    SettingsDivider()
                }
            }
            SettingsLink(R.string.settings_speed_dial, R.string.settings_speed_summary) { onNavigate(ArchiveSettingsPage.SpeedDial) }
            SettingsDivider()
            SettingsLink(R.string.settings_answer_end, R.string.settings_answer_summary) { onNavigate(ArchiveSettingsPage.AnswerEnd) }
        }
        PreferenceGroup {
            SettingsLink(R.string.tab_recordings) { onNavigate(ArchiveSettingsPage.Recordings) }
            SettingsDivider()
            SettingsLink(R.string.setup_recorder_title) { onNavigate(ArchiveSettingsPage.Recording) }
            SettingsDivider()
            SettingsLink(R.string.drive_title) { onNavigate(ArchiveSettingsPage.Drive) }
            SettingsDivider()
            SettingsLink(R.string.transcription_settings_title) { onNavigate(ArchiveSettingsPage.Gemini) }
            SettingsDivider()
            SettingsLink(R.string.settings_block_filter) { onNavigate(ArchiveSettingsPage.Spam) }
        }
        PreferenceGroup {
            SettingsLink(R.string.settings_carrier) { onNavigate(ArchiveSettingsPage.Carrier) }
            SettingsDivider()
            SettingsLink(R.string.settings_sim) {
                openSystem(context, TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS, Settings.ACTION_WIRELESS_SETTINGS)
            }
        }
        PreferenceGroup {
            if (BuildConfig.LOCAL_CALL_CAPTURE) {
                SettingsLink(R.string.settings_edge_lighting) { onNavigate(ArchiveSettingsPage.Lighting) }
                SettingsDivider()
            }
            SettingsLink(R.string.settings_more) { onNavigate(ArchiveSettingsPage.More) }
        }
        PreferenceGroup {
            SettingsLink(R.string.setup_manage_access, onClick = onSetup)
            SettingsDivider()
            SettingsLink(R.string.settings_section_about) { onNavigate(ArchiveSettingsPage.About) }
        }
    }
}

@Composable
internal fun AnswerEndSettings() {
    val context = LocalContext.current
    SettingsList {
        Text(stringResource(R.string.answer_system_explanation), color = MaterialTheme.colorScheme.onSurfaceVariant)
        PreferenceGroup {
            SettingsLink(R.string.answer_device_controls, R.string.answer_hardware_controls) {
                openSystem(context, Settings.ACTION_ACCESSIBILITY_SETTINGS)
            }
            SettingsDivider()
            SettingsLink(R.string.answer_calling_accounts) {
                openSystem(context, TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS, Settings.ACTION_SETTINGS)
            }
        }
    }
}

@Composable
internal fun CarrierSettings() {
    val context = LocalContext.current
    SettingsList {
        Text(stringResource(R.string.carrier_system_explanation), color = MaterialTheme.colorScheme.onSurfaceVariant)
        PreferenceGroup {
            SettingsLink(R.string.carrier_network) { openSystem(context, Settings.ACTION_NETWORK_OPERATOR_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS) }
            SettingsDivider()
            SettingsLink(R.string.carrier_mobile_data) { openSystem(context, Settings.ACTION_DATA_ROAMING_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS) }
            SettingsDivider()
            SettingsLink(R.string.carrier_voicemail) { openSystem(context, TelephonyManager.ACTION_CONFIGURE_VOICEMAIL) }
        }
    }
}

@Composable
internal fun LightingSettings() {
    if (!BuildConfig.LOCAL_CALL_CAPTURE) return
    val context = LocalContext.current
    val options = remember(context) { PhoneOptions(context) }
    var enabled by remember { mutableStateOf(options.edgeLightingEnabled) }
    var color by remember { mutableStateOf(options.edgeColor) }
    var permitted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { permitted = Settings.canDrawOverlays(context) }
    fun requestOverlay() {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", context.packageName, null))
        if (!context.openIntent(intent)) openSystem(context, Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
    }
    SettingsList {
        PreferenceGroup {
            RecordingSwitch(R.string.settings_edge_lighting, enabled) {
                enabled = it
                options.edgeLightingEnabled = it
                if (it && !permitted) requestOverlay()
            }
            if (enabled && !permitted) SettingsLink(R.string.edge_allow_overlay, onClick = ::requestOverlay)
        }
        Text(stringResource(R.string.edge_screening_explanation), color = MaterialTheme.colorScheme.onSurfaceVariant)
        PreferenceGroup {
            EdgeColor.entries.forEach { choice ->
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(choice.label)) },
                    leadingContent = {
                        Text("●", color = Color(choice.argb))
                    },
                    trailingContent = { RadioButton(choice == color, onClick = {
                        color = choice
                        options.edgeColor = choice
                    }) }
                )
            }
        }
        Surface(Modifier.fillMaxWidth().border(2.dp, Color(color.argb), MaterialTheme.shapes.large),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
            TextButton(onClick = {
                if (permitted) IncomingEdgeLighting.show(context, color) else requestOverlay()
            }) { Text(stringResource(R.string.edge_preview)) }
        }
    }
}

@Composable
internal fun MorePhoneSettings(preferences: AppPreferences, onChange: () -> Unit) {
    val context = LocalContext.current
    val options = remember(context) { PhoneOptions(context) }
    var confirm by remember { mutableStateOf(options.confirmRecentCalls) }
    var recents by remember { mutableStateOf(options.showRecentsOnOpen) }
    var theme by remember { mutableStateOf(preferences.getThemeMode()) }
    SettingsList {
        PreferenceGroup {
            RecordingSwitch(R.string.settings_confirm_recent, confirm) {
                confirm = it
                options.confirmRecentCalls = it
            }
            SettingsDivider()
            RecordingSwitch(R.string.settings_recents_first, recents) {
                recents = it
                options.showRecentsOnOpen = it
            }
        }
        Text(stringResource(R.string.settings_theme_mode), style = MaterialTheme.typography.titleMedium)
        PreferenceGroup {
            AppPreferences.ThemeMode.entries.forEach { choice ->
                val label = when (choice) {
                    AppPreferences.ThemeMode.SYSTEM -> R.string.settings_theme_mode_system
                    AppPreferences.ThemeMode.LIGHT -> R.string.settings_theme_mode_light
                    AppPreferences.ThemeMode.DARK -> R.string.settings_theme_mode_dark
                }
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(stringResource(label)) },
                    trailingContent = {
                        RadioButton(choice == theme, onClick = {
                            theme = choice
                            preferences.setThemeMode(choice)
                            onChange()
                        })
                    }
                )
            }
        }
    }
}

@Composable
internal fun SpeedDialSettings() {
    val context = LocalContext.current
    val options = remember(context) { PhoneOptions(context) }
    var entries by remember { mutableStateOf((2..9).associateWith(options::speedDial)) }
    var slot by rememberSaveable { mutableStateOf<Int?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var number by rememberSaveable { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) result.data?.data?.let { uri ->
            runCatching {
                context.contentResolver.query(uri, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), null, null, null)
                    ?.use { if (it.moveToFirst()) SpeedDialEntry(it.getString(0).orEmpty(), it.getString(1).orEmpty()) else null }
            }.getOrNull()?.let {
                name = it.name
                number = it.number
            }
        }
    }
    fun save(digit: Int, entry: SpeedDialEntry?) {
        options.setSpeedDial(digit, entry)
        entries = entries + (digit to entry)
        slot = null
    }
    SettingsList {
        Text(stringResource(R.string.speed_hold_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        PreferenceGroup {
            (2..9).forEach { digit ->
                val entry = entries[digit]
                if (digit != 2) SettingsDivider()
                SettingsLink(
                    title = stringResource(R.string.speed_dial_key, digit),
                    subtitle = entry?.name?.takeIf { it.isNotBlank() } ?: entry?.number ?: stringResource(R.string.speed_unassigned)
                ) {
                    slot = digit
                    name = entry?.name.orEmpty()
                    number = entry?.number.orEmpty()
                }
            }
        }
    }
    slot?.let { digit ->
        AlertDialog(
            onDismissRequest = { slot = null },
            title = { Text(stringResource(R.string.speed_dial_key, digit)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.contact_name)) })
                    OutlinedTextField(number, { number = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        label = { Text(stringResource(R.string.phone_number)) })
                    TextButton(onClick = {
                        if (runCatching { pick.launch(Intent(Intent.ACTION_PICK).setType(Phone.CONTENT_TYPE)) }.isFailure) {
                            Toast.makeText(context, R.string.contact_editor_unavailable, Toast.LENGTH_SHORT).show()
                        }
                    }) { Text(stringResource(R.string.speed_choose_contact)) }
                    if (entries[digit] != null) TextButton(onClick = { save(digit, null) }) {
                        Text(stringResource(R.string.speed_clear))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = number.count(Char::isDigit) >= 2, onClick = {
                    save(digit, SpeedDialEntry(name.trim(), number.trim()))
                }) { Text(stringResource(R.string.contact_save)) }
            },
            dismissButton = { TextButton(onClick = { slot = null }) { Text(stringResource(R.string.general_close)) } }
        )
    }
}

@Composable
private fun SettingsList(content: @Composable () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
        item { Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { content() } }
    }
}

@Composable
private fun PreferenceGroup(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        Column { content() }
    }
}

@Composable
private fun SettingsDivider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp))

@Composable
private fun SettingsLink(title: Int, summary: Int? = null, onClick: () -> Unit) =
    SettingsLink(stringResource(title), summary?.let { stringResource(it) }, onClick)

@Composable
private fun SettingsLink(title: String, subtitle: String?, onClick: () -> Unit) {
    Surface(onClick = onClick, color = Color.Transparent) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(title) },
            supportingContent = subtitle?.let { { Text(it) } },
            trailingContent = {
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        )
    }
}

private fun openSystem(context: android.content.Context, action: String, fallback: String? = null) {
    if (context.openIntent(Intent(action))) return
    if (fallback != null && context.openIntent(Intent(fallback))) return
    Toast.makeText(context, R.string.settings_system_unavailable, Toast.LENGTH_SHORT).show()
}
