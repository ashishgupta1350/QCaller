package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalFocusManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Dialpad
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.enterprise.CrmLead
import com.kitsumed.shizucallrecorder.enterprise.Enterprise
import com.kitsumed.shizucallrecorder.enterprise.EnterpriseViewModel
import com.kitsumed.shizucallrecorder.enterprise.LeadDialog
import com.kitsumed.shizucallrecorder.enterprise.LeadsHome
import com.kitsumed.shizucallrecorder.enterprise.UnpairedBanner
import com.kitsumed.shizucallrecorder.system.openAppSettings
import com.kitsumed.shizucallrecorder.ui.screens.RecordingSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun rememberPermission(permission: String): Pair<Boolean, () -> Unit> {
    val context = LocalContext.current
    var granted by remember(permission) { mutableStateOf(context.hasPermission(permission)) }
    val asked = remember { longArrayOf(0) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        // After two refusals Android answers at once without asking, and only App info can still allow it.
        if (!it && SystemClock.elapsedRealtime() - asked[0] < 400) context.openAppSettings()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted = context.hasPermission(permission) }
    return granted to {
        asked[0] = SystemClock.elapsedRealtime()
        launcher.launch(permission)
    }
}

private enum class PhonePage(val title: Int, val icon: ImageVector, val tone: PhoneTone, val requiresCrm: Boolean = false) {
    Leads(R.string.enterprise_leads, Icons.Outlined.Badge, PhoneTone.Blue, true),
    Keypad(R.string.phone_keypad, Icons.Outlined.Dialpad, PhoneTone.Jade),
    Recents(R.string.phone_recents, Icons.Outlined.History, PhoneTone.Blue),
    Contacts(R.string.phone_contacts, Icons.Outlined.Contacts, PhoneTone.Plum)
}

@Composable
internal fun PhoneScreen(
    action: PhoneAction?,
    onActionHandled: () -> Unit,
    dialNumber: String?,
    onDialNumberHandled: () -> Unit,
    onSpeedDialSettings: () -> Unit,
    crmLead: String? = null,
    onCrmLeadHandled: () -> Unit = {},
    onCompanySettings: () -> Unit = {}
) {
    val context = LocalContext.current
    val options = remember(context) { PhoneOptions(context) }
    val enterprise: EnterpriseViewModel = viewModel()
    val crmAccount by enterprise.account.collectAsStateWithLifecycle()
    val crmEnabled by enterprise.enabled.collectAsStateWithLifecycle()
    val crmUnpaired by enterprise.unpairedNotice.collectAsStateWithLifecycle()
    val directoryViewModel: ContactsDirectoryViewModel = viewModel()
    val contactsAccess = rememberPermission(Manifest.permission.READ_CONTACTS)
    val callLogAccess = rememberPermission(Manifest.permission.READ_CALL_LOG)
    val directory by directoryViewModel.directory.collectAsStateWithLifecycle()
    LaunchedEffect(contactsAccess.first, callLogAccess.first) {
        directoryViewModel.observe(contactsAccess.first, callLogAccess.first)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { directoryViewModel.refreshIfStale() }
    var number by rememberSaveable { mutableStateOf("") }
    var pendingCall by rememberSaveable { mutableStateOf<String?>(null) }
    val defaultPage = if (options.showRecentsOnOpen) PhonePage.Recents else PhonePage.Keypad
    var page by rememberSaveable { mutableStateOf(if (Enterprise.isPaired(context)) PhonePage.Leads else defaultPage) }
    var pendingLeadCall by rememberSaveable { mutableStateOf<Triple<String, String, String?>?>(null) }
    LaunchedEffect(crmEnabled) {
        if (!crmEnabled && page.requiresCrm) page = defaultPage
    }
    LaunchedEffect(crmLead, crmAccount != null) {
        if (crmLead == null || crmAccount == null) return@LaunchedEffect
        page = PhonePage.Leads
        enterprise.openLead(crmLead)
        onCrmLeadHandled()
    }
    val phonePageState = rememberSaveableStateHolder()
    var editRecents by rememberSaveable { mutableStateOf(false) }
    var showContactTools by rememberSaveable { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(action) {
        when (action) {
            PhoneAction.ReviewRecents -> {
                page = PhonePage.Recents
                editRecents = true
            }
            PhoneAction.ManageContacts -> {
                page = PhonePage.Contacts
                showContactTools = true
            }
            null -> return@LaunchedEffect
        }
        onActionHandled()
    }
    LaunchedEffect(dialNumber) {
        if (dialNumber != null) {
            number = dialable(dialNumber)
            page = PhonePage.Keypad
            onDialNumberHandled()
        }
    }
    fun call(target: String, direct: Boolean) {
        notice = null
        if (direct && context.placePhoneCall(target)) return
        if (!context.openOtherDialer(target)) notice = R.string.phone_dial_error
    }
    val requestCall = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pendingCall?.let { call(it, granted) }
        pendingCall = null
    }
    fun placeCall(target: String) {
        if (target.isBlank()) return
        if (context.hasPermission(Manifest.permission.CALL_PHONE)) call(target, true)
        else {
            pendingCall = target
            requestCall.launch(Manifest.permission.CALL_PHONE)
        }
    }
    // A lead's number comes from the CRM only when the call starts; it is never saved or shown.
    fun callLead(id: String, name: String, masked: String?) {
        notice = null
        enterprise.dial(id, name, masked) { number ->
            if (!context.placePhoneCall(number)) notice = R.string.phone_dial_error
        }
    }
    val requestLeadCall = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val lead = pendingLeadCall
        pendingLeadCall = null
        if (granted && lead != null) callLead(lead.first, lead.second, lead.third)
    }
    fun placeLeadCall(lead: CrmLead) {
        if (context.hasPermission(Manifest.permission.CALL_PHONE)) callLead(lead.id, lead.name, lead.phoneMasked)
        else {
            pendingLeadCall = Triple(lead.id, lead.name, lead.phoneMasked)
            requestLeadCall.launch(Manifest.permission.CALL_PHONE)
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (crmUnpaired && crmAccount == null) Box(Modifier.padding(horizontal = 20.dp)) {
                UnpairedBanner(onPair = onCompanySettings, onDismiss = enterprise::dismissUnpairedNotice)
            }
            Surface(Modifier.padding(horizontal = if (crmEnabled) 8.dp else 14.dp), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    PhonePage.entries.filter { !it.requiresCrm || crmEnabled }.forEach { destination ->
                        val active = destination == page
                        Surface(
                            onClick = { page = destination },
                            modifier = Modifier.weight(1f).padding(if (crmEnabled) 2.dp else 4.dp),
                            shape = MaterialTheme.shapes.large,
                            color = if (active) destination.tone.tint else Color.Transparent
                        ) {
                            BoxWithConstraints(Modifier.height(46.dp), contentAlignment = Alignment.Center) {
                                val stacked = maxWidth < 90.dp * LocalDensity.current.fontScale
                                val label: @Composable () -> Unit = {
                                    Icon(destination.icon, null, Modifier.size(18.dp), tint = destination.tone.ink)
                                    Text(stringResource(destination.title),
                                        style = if (stacked) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = if (active) destination.tone.ink else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (stacked) Column(horizontalAlignment = Alignment.CenterHorizontally) { label() }
                                else Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) { label() }
                            }
                        }
                    }
                }
            }
        phonePageState.SaveableStateProvider(page.name) {
            if (page.requiresCrm && crmAccount == null && crmEnabled && !crmUnpaired) {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(stringResource(R.string.enterprise_company_summary))
                    Button(onClick = onCompanySettings) { Text(stringResource(R.string.enterprise_company_title)) }
                }
            }
            when (page) {
                PhonePage.Leads -> crmAccount?.let { account ->
                    Column {
                        notice?.let { Text(stringResource(it), Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error) }
                        LeadsHome(enterprise, account, ::placeLeadCall, enterprise::openLead)
                    }
                }
                PhonePage.Keypad -> {
                    val contacts = if (contactsAccess.first) directory?.getOrNull()?.searchOrder.orEmpty() else emptyList()
                    KeypadPane(number, { number = dialable(it) }, { placeCall(number) }, notice, contacts) { digit ->
                        val entry = options.speedDial(digit)
                        if (entry == null) onSpeedDialSettings() else placeCall(dialable(entry.number))
                    }
                }
                PhonePage.Recents -> RecentCallsPane(editRecents, { editRecents = it }, ::placeCall) {
                    number = it
                    page = PhonePage.Keypad
                }
                PhonePage.Contacts -> ContactsPane(showContactTools, { showContactTools = it }, ::placeCall,
                    directory, contactsAccess, callLogAccess, directoryViewModel::refresh)
            }
        }
    }
    crmAccount?.let { account -> LeadDialog(enterprise, account, ::placeLeadCall) }
}

private val keypad = listOf(
    listOf("1" to "", "2" to "ABC", "3" to "DEF"),
    listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
    listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
    listOf("*" to ",", "0" to "+", "#" to ";")
)

@Composable
private fun KeypadPane(
    number: String,
    onNumber: (String) -> Unit,
    onCall: () -> Unit,
    notice: Int?,
    contacts: List<ContactNumber>,
    onSpeedDial: (Int) -> Unit
) {
    val matches by produceState<Pair<String, List<ContactNumber>>?>(null, contacts, number) {
        value = number to withContext(Dispatchers.Default) { matchDialedContacts(contacts, number) }
    }
    val suggestions = if (contacts.isNotEmpty() && matches?.first == number) matches?.second.orEmpty() else emptyList()
    Column(
        Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(bottom = 8.dp),
        verticalArrangement = Arrangement.Bottom
    ) {
        notice?.let { Text(stringResource(it), Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
        DialPad(number, onNumber, onCall, onSpeedDial, suggestions, Modifier.weight(1f, fill = false))
    }
}

@Composable
private fun DialPad(
    number: String,
    onNumber: (String) -> Unit,
    onCall: () -> Unit,
    onSpeedDial: (Int) -> Unit,
    suggestions: List<ContactNumber>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val region = remember(context) { phoneRegion(context) }
    val dark = darkSurface()
    val digitColor = if (dark) Color(0xFFEBF1FC) else Color(0xFF1E3350)
    val accent = PhoneTone.Jade.ink
    var edited by remember { mutableStateOf(TextFieldValue()) }
    // The cursor stays where it was put, unless the number was changed from elsewhere.
    val field = if (edited.text == number) edited else TextFieldValue(number, TextRange(number.length))
    fun replace(from: Int, to: Int, text: String) {
        edited = TextFieldValue(number.replaceRange(from, to, text), TextRange(from + text.length))
        onNumber(edited.text)
    }
    fun type(text: String) = replace(field.selection.min, field.selection.max, text)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = if (dark) Color(0xFF192736) else Color(0xFFE8F0F9),
        contentColor = digitColor
    ) {
        BoxWithConstraints(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            val compact = maxHeight < 355.dp
            val gap = if (compact) 4.dp else 7.dp
            val numberHeight = if (compact) 40.dp else 46.dp
            val matchHeight = if (compact) 43.dp else 48.dp
            val callHeight = if (compact) 50.dp else 62.dp
            val keysHeight = maxHeight - numberHeight - matchHeight - callHeight - gap * 5
            val keyHeight = (keysHeight / 4).coerceIn(0.dp, 60.dp)
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Box(Modifier.fillMaxWidth().height(numberHeight + matchHeight)) {
                    Row(
                        Modifier.fillMaxWidth().height(numberHeight)
                            .align(if (suggestions.isEmpty()) Alignment.Center else Alignment.TopCenter),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(46.dp)) {
                            if (number.isNotBlank()) IconButton(onClick = { context.openContactEditor(number = number) }) {
                                Icon(Icons.Outlined.PersonAdd, stringResource(R.string.contact_add), tint = accent)
                            }
                        }
                        BasicTextField(
                            value = field,
                            onValueChange = {
                                edited = it
                                if (it.text != number) onNumber(it.text)
                            },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            cursorBrush = SolidColor(accent),
                            textStyle = MaterialTheme.typography.headlineMedium.copy(
                                fontSize = when {
                                    number.length > 14 -> 17.sp
                                    number.length > 10 -> 21.sp
                                    else -> 26.sp
                                }, color = digitColor, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium
                            ),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, showKeyboardOnFocus = false),
                            decorationBox = { input ->
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    if (number.isEmpty()) Text(stringResource(R.string.phone_keypad_hint), color = digitColor.copy(alpha = 0.75f),
                                        style = MaterialTheme.typography.bodyLarge)
                                    input()
                                }
                            }
                        )
                        Box(Modifier.size(46.dp).clip(CircleShape).combinedClickable(
                            enabled = number.isNotEmpty(),
                            onClickLabel = stringResource(R.string.phone_delete_digit),
                            onLongClickLabel = stringResource(R.string.phone_clear_number),
                            onClick = {
                                val cursor = field.selection
                                if (!cursor.collapsed) type("") else if (cursor.start > 0) replace(cursor.start - 1, cursor.start, "")
                            },
                            onLongClick = { onNumber("") }
                        ), contentAlignment = Alignment.Center) {
                            Icon(Icons.AutoMirrored.Filled.Backspace, stringResource(R.string.phone_delete_digit),
                                tint = digitColor.copy(alpha = if (number.isEmpty()) 0.38f else 1f))
                        }
                    }
                    if (suggestions.isNotEmpty()) LazyRow(
                        modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(suggestions, key = ContactNumber::id) { contact ->
                            Surface(
                                onClick = { onNumber(dialable(contact.number)) },
                                modifier = Modifier.widthIn(min = 140.dp, max = 190.dp).height(matchHeight),
                                shape = MaterialTheme.shapes.medium,
                                color = PhoneTone.Plum.tint,
                                contentColor = PhoneTone.Plum.ink
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.Center) {
                                    Text(contact.name, style = MaterialTheme.typography.labelLarge,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(displayPhoneNumber(contact.number, region), style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
                keypad.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { (digit, letters) ->
                            val speedDigit = digit.toIntOrNull()?.takeIf { it in 2..9 && number.isEmpty() }
                            val heldCharacter = when (digit) {
                                "0" -> "+"
                                "*" -> ","
                                "#" -> ";"
                                else -> null
                            }
                            val heldLabel = when (digit) {
                                "0" -> R.string.phone_plus
                                "*" -> R.string.phone_pause
                                "#" -> R.string.phone_wait
                                else -> if (speedDigit != null) R.string.settings_speed_dial else null
                            }
                            Box(
                                Modifier.weight(1f).height(keyHeight).clip(MaterialTheme.shapes.large)
                                    .combinedClickable(
                                        onClick = { type(digit) },
                                        onLongClickLabel = heldLabel?.let { stringResource(it) },
                                        onLongClick = when {
                                            heldCharacter != null -> ({ type(heldCharacter) })
                                            speedDigit != null -> ({ onSpeedDial(speedDigit) })
                                            else -> null
                                        }
                                    )
                            ) {
                                Surface(
                                    Modifier.fillMaxSize(),
                                    color = if (dark) Color(0xFF283B50) else Color(0xFFFAFCFF),
                                    contentColor = digitColor
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center) {
                                        Text(digit, style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                                            fontWeight = FontWeight.Medium)
                                        if (letters.isNotEmpty() && keyHeight >= 40.dp) Text(letters, color = PhoneTone.Blue.ink,
                                            fontSize = 9.sp, letterSpacing = 1.5.sp, lineHeight = 10.sp)
                                    }
                                }
                            }
                        }
                    }
                }
                Button(
                    onClick = onCall,
                    enabled = number.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(callHeight),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF207258), contentColor = Color.White,
                        disabledContainerColor = PhoneTone.Jade.tint,
                        disabledContentColor = PhoneTone.Jade.ink
                    )
                ) {
                    Icon(Icons.Default.Call, null, Modifier.padding(end = 8.dp).size(if (compact) 24.dp else 28.dp))
                    Text(stringResource(R.string.phone_call), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}

@Composable
internal fun PhoneListRow(
    title: String, detail: String, onCall: () -> Unit, dialable: Boolean,
    onLongPress: (() -> Unit)? = null, missed: Boolean = false,
    indicator: ImageVector? = null, tone: PhoneTone = PhoneTone.Jade,
    onDetails: () -> Unit
) {
    Surface(Modifier.clip(MaterialTheme.shapes.large).combinedClickable(
        onClick = onDetails, onLongClick = onLongPress,
        onLongClickLabel = if (onLongPress != null) stringResource(R.string.phone_select_call) else null
    ), color = MaterialTheme.colorScheme.surface) {
        ListItem(
            colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) },
            supportingContent = { Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall) },
            leadingContent = {
                if (indicator == null) InitialBadge(title) else Surface(
                    Modifier.size(40.dp), shape = CircleShape, color = tone.tint
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(indicator, null, Modifier.size(22.dp), tint = tone.ink)
                    }
                }
            },
            trailingContent = {
                FilledIconButton(onClick = onCall, modifier = Modifier.size(48.dp), enabled = dialable, shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = PhoneTone.Jade.ink, contentColor = PhoneTone.Jade.tint)) {
                    Icon(Icons.Default.Call, stringResource(R.string.phone_call_contact, title))
                }
            }
        )
    }
}

@Composable
internal fun InitialBadge(label: String) {
    val tone = when (label.hashCode() and 3) {
        0 -> PhoneTone.Plum
        1 -> PhoneTone.Blue
        2 -> PhoneTone.Jade
        else -> PhoneTone.Clay
    }
    Surface(Modifier.size(40.dp), shape = CircleShape, color = tone.tint, contentColor = tone.ink) {
        Box(contentAlignment = Alignment.Center) {
            Text(label.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase().orEmpty(),
                style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
internal fun FeaturePanel(icon: ImageVector, title: Int, summary: Int, actions: @Composable () -> Unit = {}) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(summary), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            actions()
        }
    }
}

internal fun dialable(input: String): String =
    input.filter { it in "0123456789+*#,;" }.take(80)

@Composable
internal fun PhoneSearch(query: String, hint: Int, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    val focus = LocalFocusManager.current
    fun clear() {
        onChange("")
        focus.clearFocus()
    }
    BackHandler(query.isNotEmpty()) { clear() }
    OutlinedTextField(
        value = query, onValueChange = onChange, modifier = modifier.fillMaxWidth(),
        singleLine = true, shape = CircleShape,
        leadingIcon = { Icon(Icons.Outlined.Search, null) },
        placeholder = { Text(stringResource(hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = if (query.isEmpty()) null else ({
            IconButton(onClick = ::clear) {
                Icon(Icons.Outlined.Close, stringResource(R.string.phone_clear_search))
            }
        })
    )
}

@Composable
internal fun SpamScreen() {
    val context = LocalContext.current
    val roles = remember { context.getSystemService(RoleManager::class.java) }
    val available = roles?.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) == true
    var enabled by remember { mutableStateOf(available && roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        enabled = available && roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        enabled = available && roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
    }
    val blocklist = remember { NumberBlocklist(context) }
    val options = remember { PhoneOptions(context) }
    var numbers by remember { mutableStateOf(blocklist.numbers().sorted()) }
    var newNumber by rememberSaveable { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    var silenceUnknown by remember { mutableStateOf(options.silenceUnknownContacts) }
    var silenceFailedVerification by remember { mutableStateOf(options.silenceFailedVerification) }
    val (contactAccess, requestContacts) = rememberPermission(Manifest.permission.READ_CONTACTS)

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            FeaturePanel(Icons.Outlined.Shield,
                if (enabled) R.string.spam_screening_active else R.string.setup_screening_title,
                if (enabled) R.string.spam_active else R.string.spam_description) {
                if (available && !enabled) Button(onClick = {
                    request.launch(roles.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
                }) { Text(stringResource(R.string.spam_enable)) }
                if (!available) Text(stringResource(R.string.spam_unavailable))
            }
        }
        item {
            SpamProtectionPanel(screeningEnabled = enabled)
        }
        item {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
                Column {
                    Text(stringResource(R.string.spam_filters), Modifier.padding(start = 16.dp, top = 12.dp),
                        style = MaterialTheme.typography.titleMedium)
                    RecordingSwitch(R.string.spam_silence_noncontacts, silenceUnknown) {
                        silenceUnknown = it
                        options.silenceUnknownContacts = it
                        if (it && !contactAccess) requestContacts()
                    }
                    if (silenceUnknown && !contactAccess) TextButton(onClick = requestContacts) {
                        Text(stringResource(R.string.spam_filter_contacts_permission))
                    }
                    RecordingSwitch(R.string.spam_silence_unverified, silenceFailedVerification) {
                        silenceFailedVerification = it
                        options.silenceFailedVerification = it
                    }
                }
            }
        }
        item {
            Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.spam_list_title), style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(newNumber, {
                    newNumber = it
                    invalid = false
                },
                    modifier = Modifier.fillMaxWidth(), singleLine = true, isError = invalid, shape = MaterialTheme.shapes.large,
                    label = { Text(stringResource(R.string.phone_number)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                if (invalid) Text(stringResource(R.string.spam_invalid_number), color = MaterialTheme.colorScheme.error)
                Button(enabled = newNumber.isNotBlank(), onClick = {
                    if (blocklist.add(newNumber)) {
                        numbers = blocklist.numbers().sorted()
                        newNumber = ""
                    } else invalid = true
                }) { Text(stringResource(R.string.spam_block_number)) }
                if (numbers.isEmpty()) Text(stringResource(R.string.spam_empty))
            }
        }
        items(numbers, key = { it }) { number ->
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
                ListItem(
                    colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text(number) }, trailingContent = {
                        TextButton(onClick = {
                            blocklist.remove(number)
                            numbers = blocklist.numbers().sorted()
                        }) { Text(stringResource(R.string.spam_unblock)) }
                    })
            }
        }
    }
}
