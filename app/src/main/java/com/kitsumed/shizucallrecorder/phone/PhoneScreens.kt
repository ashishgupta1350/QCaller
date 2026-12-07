package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import com.kitsumed.shizucallrecorder.enterprise.TodayPane
import com.kitsumed.shizucallrecorder.enterprise.UnpairedBanner
import com.kitsumed.shizucallrecorder.ui.screens.RecordingSwitch
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun rememberPermission(permission: String): Pair<Boolean, () -> Unit> {
    val context = LocalContext.current
    var granted by remember(permission) { mutableStateOf(context.hasPermission(permission)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted = context.hasPermission(permission) }
    return granted to { launcher.launch(permission) }
}

private enum class PhonePage(val title: Int) {
    /** QCaller Enterprise call list, shown only while the phone is paired with a CRM. */
    Today(R.string.enterprise_today),
    Keypad(R.string.phone_keypad), Recents(R.string.phone_recents), Contacts(R.string.phone_contacts)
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
    var page by rememberSaveable { mutableStateOf(if (Enterprise.isPaired(context)) PhonePage.Today else defaultPage) }
    var pendingLeadCall by rememberSaveable { mutableStateOf<String?>(null) }
    var showDialer by rememberSaveable { mutableStateOf(false) }
    var dialerNumber by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(crmAccount == null) {
        if (crmAccount == null && page == PhonePage.Today) page = defaultPage
    }
    LaunchedEffect(crmLead, crmAccount != null) {
        if (crmLead == null || crmAccount == null) return@LaunchedEffect
        page = PhonePage.Today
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
        val id = pendingLeadCall
        pendingLeadCall = null
        val lead = enterprise.today.value.items.firstOrNull { it.id == id } ?: enterprise.lead.value?.detail?.lead?.takeIf { it.id == id }
        if (granted && lead != null) callLead(lead.id, lead.name, lead.phoneMasked)
    }
    fun placeLeadCall(lead: CrmLead) {
        if (context.hasPermission(Manifest.permission.CALL_PHONE)) callLead(lead.id, lead.name, lead.phoneMasked)
        else {
            pendingLeadCall = lead.id
            requestLeadCall.launch(Manifest.permission.CALL_PHONE)
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (crmUnpaired && crmAccount == null) Box(Modifier.padding(horizontal = 20.dp)) {
                UnpairedBanner(onPair = onCompanySettings, onDismiss = enterprise::dismissUnpairedNotice)
            }
            Surface(Modifier.padding(horizontal = 20.dp), shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PhonePage.entries.filter { it != PhonePage.Today || crmAccount != null }.forEach { destination ->
                        val active = destination == page
                        Surface(
                            onClick = { page = destination },
                            modifier = Modifier.weight(1f).padding(4.dp),
                            shape = CircleShape,
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                        ) {
                            Box(Modifier.height(44.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(destination.title), style = MaterialTheme.typography.labelLarge,
                                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        phonePageState.SaveableStateProvider(page.name) {
            when (page) {
                PhonePage.Today -> crmAccount?.let { account ->
                    Box(Modifier.fillMaxSize()) {
                        Column {
                            notice?.let { Text(stringResource(it), Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error) }
                            TodayPane(enterprise, account, ::placeLeadCall, enterprise::openLead)
                        }
                        ExtendedFloatingActionButton(
                            onClick = { notice = null; showDialer = true },
                            icon = { Icon(Icons.Outlined.Dialpad, null) },
                            text = { Text(stringResource(R.string.enterprise_dial)) },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp)
                        )
                    }
                }
                PhonePage.Keypad -> {
                    val contacts = if (contactsAccess.first) directory?.getOrNull()?.contacts.orEmpty() else emptyList()
                    KeypadPane(number, { number = dialable(it) }, { placeCall(number) }, notice, contacts) { digit ->
                        val entry = options.speedDial(digit)
                        if (entry == null) onSpeedDialSettings() else placeCall(dialable(entry.number))
                    }
                }
                PhonePage.Recents -> RecentCallsPane(editRecents, { editRecents = it }, ::placeCall)
                PhonePage.Contacts -> ContactsPane(showContactTools, { showContactTools = it }, ::placeCall,
                    directory, contactsAccess, callLogAccess, directoryViewModel::refresh)
            }
        }
    }
    crmAccount?.let { account -> LeadDialog(enterprise, account, ::placeLeadCall) }
    if (showDialer) DialerDialog(
        number = dialerNumber,
        onNumber = { dialerNumber = dialable(it) },
        contacts = if (contactsAccess.first) directory?.getOrNull()?.contacts.orEmpty() else emptyList(),
        onAllowContacts = contactsAccess.second.takeUnless { contactsAccess.first },
        notice = notice,
        onSpeedDial = { digit ->
            val entry = options.speedDial(digit)
            if (entry == null) { showDialer = false; onSpeedDialSettings() } else placeCall(dialable(entry.number))
        },
        onCall = { target ->
            showDialer = false
            dialerNumber = ""
            placeCall(target)
        },
        onDismiss = { showDialer = false }
    )
}

/** Today's dialer: search contacts by name or number, or type a number on the keypad. */
@Composable
private fun DialerDialog(
    number: String,
    onNumber: (String) -> Unit,
    contacts: List<ContactNumber>,
    onAllowContacts: (() -> Unit)?,
    notice: Int?,
    onSpeedDial: (Int) -> Unit,
    onCall: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val region = remember(context) { phoneRegion(context) }
    var query by rememberSaveable { mutableStateOf("") }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.padding(horizontal = 12.dp).widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.enterprise_dial_title), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, stringResource(R.string.general_close)) }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.contact_search_hint)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, null) },
                    trailingIcon = if (query.isEmpty()) null else ({
                        IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, stringResource(R.string.general_close)) }
                    }),
                    shape = CircleShape
                )
                onAllowContacts?.let { allow ->
                    TextButton(onClick = allow, modifier = Modifier.padding(horizontal = 8.dp)) { Text(stringResource(R.string.phone_allow_contacts)) }
                }
                if (query.isNotBlank()) {
                    val results by produceState(emptyList<ContactNumber>(), contacts, query) {
                        value = withContext(Dispatchers.Default) { searchContacts(contacts, query) }
                    }
                    if (results.isEmpty()) Text(stringResource(R.string.enterprise_dial_no_match), Modifier.padding(horizontal = 20.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                        items(results, key = ContactNumber::id) { contact ->
                            ListItem(
                                modifier = Modifier.clip(MaterialTheme.shapes.large).clickable { onCall(dialable(contact.number)) },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                headlineContent = { Text(contact.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(displayPhoneNumber(contact.number, region), maxLines = 1) },
                                trailingContent = { Icon(Icons.Default.Call, stringResource(R.string.phone_call), tint = MaterialTheme.colorScheme.primary) }
                            )
                        }
                    }
                } else {
                    KeypadPane(number, onNumber, { onCall(number) }, notice, contacts, onSpeedDial)
                }
            }
        }
    }
}

/**
 * Contacts whose name contains the query, or whose number contains its digits (3 or more). Names that start with the
 * query come first, then names with a word that starts with it, then the rest.
 */
private fun searchContacts(contacts: List<ContactNumber>, query: String): List<ContactNumber> {
    val text = query.trim()
    val digits = text.filter(Char::isDigit)
    return contacts.asSequence()
        .mapNotNull { contact ->
            val rank = when {
                contact.name.startsWith(text, ignoreCase = true) -> 0
                contact.name.split(' ').any { it.startsWith(text, ignoreCase = true) } -> 1
                contact.name.contains(text, ignoreCase = true) -> 2
                digits.length >= 3 && contact.number.filter(Char::isDigit).contains(digits) -> 3
                else -> return@mapNotNull null
            }
            contact to rank
        }
        .sortedBy { it.second }
        .map { it.first }
        .distinctBy { it.contactId to it.number.filter(Char::isDigit).takeLast(10) }
        .take(60)
        .toList()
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
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(bottom = 8.dp)) {
        DialPad(number, onNumber, onCall, onSpeedDial, suggestions, Modifier.weight(1f, fill = false))
        notice?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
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
    val colors = MaterialTheme.colorScheme
    val digitColor = colors.inverseOnSurface
    val accent = colors.inversePrimary
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.inverseSurface,
        contentColor = digitColor
    ) {
        BoxWithConstraints(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            val compact = maxHeight < 355.dp
            val gap = if (compact) 4.dp else 7.dp
            val numberHeight = if (compact) 40.dp else 46.dp
            val matchHeight = if (compact) 43.dp else 48.dp
            val callHeight = if (compact) 44.dp else 52.dp
            val keysHeight = maxHeight - numberHeight - matchHeight - callHeight - gap * 5
            val keyHeight = (keysHeight / 4).coerceIn(0.dp, 60.dp)
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                Box(Modifier.fillMaxWidth().height(numberHeight + matchHeight)) {
                    Row(
                        Modifier.fillMaxWidth().height(numberHeight)
                            .align(if (suggestions.isEmpty()) Alignment.Center else Alignment.TopCenter),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(46.dp))
                        BasicTextField(
                            value = number,
                            onValueChange = onNumber,
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            cursorBrush = SolidColor(accent),
                            textStyle = MaterialTheme.typography.headlineMedium.copy(
                                color = digitColor, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium
                            ),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, showKeyboardOnFocus = false),
                            decorationBox = { field ->
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    if (number.isEmpty()) Text(stringResource(R.string.phone_keypad_hint), color = digitColor.copy(alpha = 0.75f),
                                        style = MaterialTheme.typography.bodyLarge)
                                    field()
                                }
                            }
                        )
                        Box(Modifier.size(46.dp).clip(CircleShape).combinedClickable(
                            enabled = number.isNotEmpty(),
                            onClickLabel = stringResource(R.string.phone_delete_digit),
                            onLongClickLabel = stringResource(R.string.phone_clear_number),
                            onClick = { onNumber(number.dropLast(1)) },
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
                                color = digitColor.copy(alpha = 0.12f),
                                contentColor = digitColor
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
                            val speedDigit = digit.toIntOrNull()?.takeIf { it in 2..9 }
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
                                        onClick = { onNumber(number + digit) },
                                        onLongClickLabel = heldLabel?.let { stringResource(it) },
                                        onLongClick = when {
                                            heldCharacter != null -> ({ onNumber(number + heldCharacter) })
                                            speedDigit != null -> ({ onSpeedDial(speedDigit) })
                                            else -> null
                                        }
                                    )
                            ) {
                                Surface(
                                    Modifier.fillMaxSize(),
                                    color = digitColor.copy(alpha = 0.09f),
                                    contentColor = digitColor
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center) {
                                        Text(digit, style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                                            fontWeight = FontWeight.Medium)
                                        if (letters.isNotEmpty() && keyHeight >= 36.dp) Text(letters, color = digitColor.copy(alpha = 0.82f),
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
                        containerColor = accent, contentColor = colors.inverseSurface,
                        disabledContainerColor = digitColor.copy(alpha = 0.13f),
                        disabledContentColor = digitColor.copy(alpha = 0.66f)
                    )
                ) {
                    Icon(Icons.Default.Call, null, Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.phone_call), style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

@Composable
internal fun PhoneListRow(title: String, detail: String, onCall: () -> Unit, dialable: Boolean, onDetails: () -> Unit) {
    Surface(onClick = onDetails, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        ListItem(
            colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(detail) },
            leadingContent = { InitialBadge(title) },
            trailingContent = {
                IconButton(onClick = onCall, enabled = dialable) {
                    Icon(Icons.Default.Call, stringResource(R.string.phone_call_contact, title),
                        tint = MaterialTheme.colorScheme.primary)
                }
            }
        )
    }
}

@Composable
private fun InitialBadge(label: String) {
    Surface(Modifier.size(40.dp), shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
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
internal fun SmsScreen() {
    val context = LocalContext.current
    val (granted, request) = rememberPermission(Manifest.permission.READ_SMS)
    var requested by rememberSaveable { mutableStateOf(false) }
    var limit by rememberSaveable { mutableIntStateOf(100) }
    var openMessage by rememberSaveable { mutableStateOf<Long?>(null) }
    val history: PhoneHistoryViewModel = viewModel()
    val messages by history.inbox.collectAsStateWithLifecycle()
    LaunchedEffect(granted, limit) { history.observeSms(granted, limit) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }

    if (!granted) {
        Box(Modifier.padding(horizontal = 20.dp)) {
            FeaturePanel(Icons.Outlined.Sms, R.string.sms_title, R.string.sms_permission) {
                Button(onClick = {
                    requested = true
                    request()
                }) { Text(stringResource(R.string.sms_allow)) }
                if (requested) Text(stringResource(R.string.sms_permission_unavailable))
                TextButton(onClick = { context.openCallIntent(Intent.ACTION_SENDTO, "smsto", "") }) {
                    Text(stringResource(R.string.sms_open_default))
                }
            }
        }
        return
    }
    val inbox = messages?.getOrNull()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (inbox?.messages.isNullOrEmpty()) item {
            FeaturePanel(Icons.Outlined.Sms, R.string.sms_title, when {
                messages == null -> R.string.archive_loading
                messages?.isFailure == true -> R.string.sms_unavailable
                else -> R.string.sms_empty
            })
        }
        items(inbox?.messages.orEmpty(), key = SmsMessage::id) { message ->
            val expanded = openMessage == message.id
            val address = message.address.ifBlank { stringResource(R.string.sms_unknown_sender) }
            Surface(
                onClick = { openMessage = if (expanded) null else message.id },
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface
            ) {
                ListItem(
                    leadingContent = { InitialBadge(address) },
                    colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = {
                        Text(if (message.sent) stringResource(R.string.sms_sent_to, address) else address)
                    },
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(message.body, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                            Text(date.format(Date(message.date)), style = MaterialTheme.typography.labelSmall)
                            if (expanded && message.address.isNotBlank()) {
                                TextButton(onClick = {
                                    context.openCallIntent(Intent.ACTION_SENDTO, "smsto", message.address)
                                }) { Text(stringResource(R.string.sms_reply)) }
                            }
                        }
                    }
                )
            }
        }
        if (inbox?.hasOlder == true) item {
            TextButton(modifier = Modifier.padding(start = 12.dp), onClick = { limit += 100 }) {
                Text(stringResource(R.string.sms_load_older))
            }
        }
    }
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
