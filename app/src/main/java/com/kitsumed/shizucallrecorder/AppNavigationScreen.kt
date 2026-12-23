/*
 * Based on ShizuCallRecorder, Copyright (C) 2026-present kitsumed (Med).
 * Modified for Call Archive. Licensed under GPL v3 or later with Section 7 terms.
 */

package com.kitsumed.shizucallrecorder

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.enterprise.EnterpriseAfterCall
import com.kitsumed.shizucallrecorder.enterprise.EnterpriseSession
import com.kitsumed.shizucallrecorder.phone.PhoneTone
import androidx.compose.ui.platform.LocalContext
import com.kitsumed.shizucallrecorder.phone.PhoneScreen
import com.kitsumed.shizucallrecorder.phone.CardScanner
import com.kitsumed.shizucallrecorder.phone.CallNavigationStatus
import com.kitsumed.shizucallrecorder.phone.PhoneAction
import com.kitsumed.shizucallrecorder.phone.MessagesHome
import com.kitsumed.shizucallrecorder.phone.StatisticsScreen
import com.kitsumed.shizucallrecorder.ui.screens.FirstSetupScreen
import com.kitsumed.shizucallrecorder.ui.screens.ArchiveSettingsScreen
import com.kitsumed.shizucallrecorder.ui.screens.ArchiveSettingsPage
import com.kitsumed.shizucallrecorder.ui.theme.ShizuCallRecorderTheme
import com.kitsumed.shizucallrecorder.ui.viewmodels.AppNavigationViewModel
import com.kitsumed.shizucallrecorder.ui.viewmodels.SettingsViewModel
import rikka.shizuku.Shizuku

private enum class Destination(val label: Int, val title: Int, val icon: ImageVector) {
    Phone(R.string.tab_phone, R.string.tab_phone, Icons.Outlined.Call),
    Sms(R.string.nav_messages, R.string.nav_messages, Icons.Outlined.Forum),
    Recordings(R.string.tab_recordings, R.string.tab_recordings, Icons.Outlined.GraphicEq),
    Statistics(R.string.statistics_title, R.string.statistics_title, Icons.Outlined.BarChart)
}

@Composable
internal fun AppNavigationScreen(route: AppRoute? = null, onRouteHandled: () -> Unit = {}) {
    val settings: SettingsViewModel = viewModel()
    val recorder: AppNavigationViewModel = viewModel()
    val status by recorder.onboardingStatus.collectAsStateWithLifecycle()
    val updateTrigger by settings.updateTrigger.collectAsStateWithLifecycle()
    val preferences = settings.preferences
    val crmEnabled by EnterpriseSession.get(LocalContext.current).enabled.collectAsStateWithLifecycle()
    val theme = remember(updateTrigger) {
        preferences.getThemeMode() to preferences.isDynamicColorEnabled()
    }
    val dark = when (theme.first) {
        AppPreferences.ThemeMode.LIGHT -> false
        AppPreferences.ThemeMode.DARK -> true
        AppPreferences.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    LaunchedEffect(updateTrigger) { recorder.refresh() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { recorder.refresh() }
    if (BuildConfig.LOCAL_CALL_CAPTURE) DisposableEffect(recorder) {
        val received = Shizuku.OnBinderReceivedListener { recorder.refresh() }
        val died = Shizuku.OnBinderDeadListener { recorder.refresh() }
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(died)
        onDispose {
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(died)
        }
    }
    var tab by rememberSaveable { mutableStateOf(Destination.Phone) }
    var setupFinished by rememberSaveable { mutableStateOf(preferences.isFirstSetupFinished()) }
    var settingsPage by rememberSaveable { mutableStateOf<ArchiveSettingsPage?>(null) }
    var returnToRecordings by rememberSaveable { mutableStateOf(false) }
    var repeatSetup by rememberSaveable { mutableStateOf(false) }
    var phoneAction by rememberSaveable { mutableStateOf<PhoneAction?>(null) }
    var scanCard by rememberSaveable { mutableStateOf(false) }
    var showPhoneMenu by remember { mutableStateOf(false) }
    val pageState = rememberSaveableStateHolder()
    var dialNumber by rememberSaveable { mutableStateOf<String?>(null) }
    var transcriptId by rememberSaveable { mutableStateOf<String?>(null) }
    var crmLead by rememberSaveable { mutableStateOf<String?>(null) }
    var pairLink by rememberSaveable { mutableStateOf<String?>(null) }
    val destinations = if (BuildConfig.LOCAL_CALL_CAPTURE || BuildConfig.PERSONAL) {
        listOf(Destination.Phone, Destination.Sms, Destination.Statistics)
    } else listOf(Destination.Phone, Destination.Statistics)
    LaunchedEffect(Unit) {
        // A task saved by an earlier APK can still restore the old bottom-tab destination.
        if (tab == Destination.Recordings) {
            tab = Destination.Phone
            settingsPage = ArchiveSettingsPage.Recordings
        }
        if (tab !in destinations) tab = Destination.Phone
        if (!crmEnabled && settingsPage == ArchiveSettingsPage.Company) settingsPage = null
        // Users who finished setup before the built-in recorder existed never saw its microphone and
        // recording-switch steps. Show the recording setup once on launch so recording starts working.
        if (BuildConfig.LOCAL_CALL_CAPTURE && setupFinished &&
            !status.recorderReady && !preferences.isBuiltInRecorderPrompted()) {
            preferences.setBuiltInRecorderPrompted()
            settingsPage = ArchiveSettingsPage.Recording
            repeatSetup = true
        }
    }
    LaunchedEffect(route, setupFinished) {
        if (!setupFinished || route == null) return@LaunchedEffect
        when (route) {
            is AppRoute.Dial -> {
                tab = Destination.Phone
                phoneAction = null
                dialNumber = route.number
            }
            is AppRoute.Transcript -> {
                transcriptId = route.id
            }
            AppRoute.Updates -> Unit
            is AppRoute.CrmLead -> {
                tab = Destination.Phone
                crmLead = route.id
            }
            is AppRoute.PairCompany -> pairLink = route.link
        }
        settingsPage = when (route) {
            is AppRoute.Transcript -> ArchiveSettingsPage.Recordings
            AppRoute.Updates -> ArchiveSettingsPage.About
            is AppRoute.Dial, is AppRoute.CrmLead -> null
            is AppRoute.PairCompany -> ArchiveSettingsPage.Company
        }
        returnToRecordings = false
        repeatSetup = false
        onRouteHandled()
    }

    ShizuCallRecorderTheme(darkTheme = dark, dynamicColor = theme.second) {
        if (!setupFinished || repeatSetup) {
            val recordingSetup = repeatSetup && settingsPage == ArchiveSettingsPage.Recording &&
                status.disclaimerAccepted
            FirstSetupScreen(preferences, status, recorder::refresh, recordingOnly = recordingSetup) {
                setupFinished = true
                repeatSetup = false
                settingsPage = if (recordingSetup) ArchiveSettingsPage.Recording else null
                recorder.refresh()
            }
            return@ShizuCallRecorderTheme
        }
        fun backFromSettings() {
            if (settingsPage == ArchiveSettingsPage.Recordings) transcriptId = null
            settingsPage = when {
                settingsPage == ArchiveSettingsPage.Overview -> null
                settingsPage == ArchiveSettingsPage.Gemini && returnToRecordings -> ArchiveSettingsPage.Recordings
                else -> ArchiveSettingsPage.Overview
            }
            returnToRecordings = false
        }
        val currentSettings = settingsPage
        val showSettings = currentSettings != null
        BackHandler(showSettings) { backFromSettings() }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 22.dp, end = 14.dp, top = 6.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (showSettings) IconButton(onClick = ::backFromSettings) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.archive_back))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(currentSettings?.title ?: tab.title),
                                style = if (showSettings) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.SemiBold, maxLines = if (showSettings) 2 else 1, overflow = TextOverflow.Ellipsis)
                            if (!showSettings && tab == Destination.Phone && preferences.getPhoneRecordingFolderUri() == null) {
                                Text(
                                    stringResource(R.string.phone_recorder_unlinked_label),
                                    Modifier.clickable { settingsPage = ArchiveSettingsPage.Recordings }.padding(top = 2.dp),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        if (!showSettings) {
                            if (tab == Destination.Phone) Box {
                                IconButton(onClick = { showPhoneMenu = true }) {
                                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.phone_menu))
                                }
                                DropdownMenu(expanded = showPhoneMenu, onDismissRequest = { showPhoneMenu = false }) {
                                    listOf(
                                        R.string.phone_edit_recents to { phoneAction = PhoneAction.ReviewRecents },
                                        R.string.phone_scan_card to { scanCard = true },
                                        R.string.phone_manage_contacts to { phoneAction = PhoneAction.ManageContacts }
                                    ).forEach { (label, action) ->
                                        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                                            showPhoneMenu = false
                                            action()
                                        })
                                    }
                                }
                            }
                            IconButton(onClick = { settingsPage = ArchiveSettingsPage.Overview }) {
                                Icon(Icons.Outlined.Settings, stringResource(R.string.phone_open_setup))
                            }
                        }
                    }
                    CallNavigationStatus(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
                }
            },
            bottomBar = {
                if (!showSettings) NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    destinations.forEach { item ->
                        val tone = when (item) {
                            Destination.Phone -> PhoneTone.Jade
                            Destination.Sms -> PhoneTone.Blue
                            Destination.Statistics -> PhoneTone.Plum
                            Destination.Recordings -> PhoneTone.Clay
                        }
                        NavigationBarItem(
                            selected = tab == item,
                            onClick = { tab = item },
                            icon = { Icon(item.icon, null, Modifier.size(23.dp)) },
                            colors = NavigationBarItemDefaults.colors(indicatorColor = tone.tint,
                                selectedIconColor = tone.ink, selectedTextColor = tone.ink, unselectedIconColor = tone.ink),
                            label = {
                                Text(stringResource(item.label), style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1)
                            }
                        )
                    }
                }
            }
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
                if (currentSettings != null) pageState.SaveableStateProvider("settings:${currentSettings.name}") {
                    ArchiveSettingsScreen(preferences, status, currentSettings,
                        transcriptId = transcriptId, onTranscriptOpened = { transcriptId = null }, pairLink = pairLink,
                        onNavigate = {
                            returnToRecordings = currentSettings == ArchiveSettingsPage.Recordings && it == ArchiveSettingsPage.Gemini
                            settingsPage = it
                        }, onSetup = { repeatSetup = true }, onChange = { settings.refresh() })
                } else pageState.SaveableStateProvider(tab.name) {
                    when (tab) {
                        Destination.Phone -> PhoneScreen(
                            action = phoneAction,
                            onActionHandled = { phoneAction = null },
                            dialNumber = dialNumber,
                            onDialNumberHandled = { dialNumber = null },
                            onSpeedDialSettings = { settingsPage = ArchiveSettingsPage.SpeedDial },
                            crmLead = crmLead,
                            onCrmLeadHandled = { crmLead = null },
                            onCompanySettings = { settingsPage = ArchiveSettingsPage.Company }
                        )
                        Destination.Sms -> if (Destination.Sms in destinations) MessagesHome()
                        Destination.Recordings -> Unit // Migrated from saved task state in the effect above.
                        Destination.Statistics -> StatisticsScreen()
                    }
                }
            }
        }
        if (scanCard) CardScanner(onClose = { scanCard = false })
        if (crmEnabled) EnterpriseAfterCall()
    }
}
