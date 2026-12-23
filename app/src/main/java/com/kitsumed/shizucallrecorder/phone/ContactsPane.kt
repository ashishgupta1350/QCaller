package com.kitsumed.shizucallrecorder.phone

import android.Manifest
import android.content.Intent
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.automirrored.outlined.TrendingUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kitsumed.shizucallrecorder.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class ContactsMenu { Groups, Duplicates, Jump }

@Composable
internal fun ContactsPane(
    showTools: Boolean,
    onShowTools: (Boolean) -> Unit,
    onCall: (String) -> Unit,
    directory: Result<ContactsDirectory>?,
    contactsAccess: Pair<Boolean, () -> Unit>,
    callLogAccess: Pair<Boolean, () -> Unit>,
    onContactsChanged: () -> Unit
) {
    val context = LocalContext.current
    val region = remember(context) { phoneRegion(context) }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val (permission, requestPermission) = contactsAccess
    val (canReadCallLog, requestCallLog) = callLogAccess
    var query by rememberSaveable { mutableStateOf("") }
    var favorites by rememberSaveable { mutableStateOf(false) }
    var groupId by rememberSaveable { mutableStateOf<Long?>(null) }
    var groupName by rememberSaveable { mutableStateOf<String?>(null) }
    var dialog by rememberSaveable { mutableStateOf<ContactsMenu?>(null) }
    var mergeSelection by remember { mutableStateOf<List<ContactNumber>?>(null) }
    var feedback by remember { mutableStateOf<Int?>(null) }
    var merging by remember { mutableStateOf(false) }

    val unfiltered = remember(directory) { directory?.map(ContactsDirectory::contacts) }
    val requiresQuery = query.isNotBlank() || groupId != null
    val filtered by produceState<Result<List<ContactNumber>>?>(null, query, groupId, permission, directory) {
        if (permission && requiresQuery) {
            val filter = groupId
            val text = query.trim()
            val snapshot = directory ?: return@produceState
            value = withContext(Dispatchers.IO) {
                snapshot.mapCatching { cached ->
                    val all = if (text.isEmpty()) cached.contacts else cached.searchOrder.filter {
                        matchesPhoneSearch(it.name, it.number, text) || matchesPhoneSearch(null, it.normalizedNumber.orEmpty(), text)
                    }.distinctBy { it.contactId to (it.normalizedNumber ?: it.number.filter(Char::isDigit)) }
                    if (filter == null) all else {
                        val members = loadGroupContactIds(context, filter)
                        all.filter { it.contactId in members }
                    }
                }
            }
        }
    }
    val results = if (requiresQuery) filtered else unfiltered
    val groups by produceState<List<PhoneContactGroup>?>(null, dialog, permission) {
        if (permission && dialog == ContactsMenu.Groups) {
            value = withContext(Dispatchers.IO) { runCatching { loadContactGroups(context) }.getOrDefault(emptyList()) }
        }
    }
    val duplicates by produceState<List<List<ContactNumber>>?>(null, dialog, permission, unfiltered) {
        if (permission && dialog == ContactsMenu.Duplicates) {
            val entries = unfiltered?.getOrNull()
            value = when {
                unfiltered?.isFailure == true -> emptyList()
                entries == null -> null
                else -> withContext(Dispatchers.Default) { duplicateContacts(entries) }
            }
        }
    }
    fun mergeContacts(selection: List<ContactNumber>) {
        if (merging) return
        merging = true
        scope.launch {
            val linked = withContext(Dispatchers.IO) {
                runCatching { linkDuplicateContacts(context, selection.map(ContactNumber::contactId)) }.getOrDefault(false)
            }
            merging = false
            mergeSelection = null
            feedback = if (linked) R.string.contact_merge_done else R.string.contact_merge_failed
            if (linked) onContactsChanged()
        }
    }
    val writePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) mergeSelection?.let(::mergeContacts) else {
            feedback = R.string.contact_merge_failed
            mergeSelection = null
        }
    }

    if (!permission) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            FeaturePanel(Icons.Outlined.Search, R.string.phone_contacts, R.string.phone_contacts_permission) {
                TextButton(onClick = requestPermission) { Text(stringResource(R.string.phone_allow_contacts)) }
            }
        }
        return
    }
    val contacts = remember(results, favorites) {
        val entries = results?.getOrNull().orEmpty()
        if (favorites) entries.filter(ContactNumber::favorite) else entries
    }
    val showMostCalled = query.isBlank() && !favorites && groupId == null
    val mostCalled = directory?.getOrNull()?.mostCalled
    val frequentContacts = if (showMostCalled && canReadCallLog) mostCalled?.getOrNull().orEmpty() else emptyList()
    val mostCalledRows = if (showMostCalled) 1 + frequentContacts.size else 0

    fun openContact(contact: ContactNumber) {
        val uri = ContactsContract.Contacts.getLookupUri(contact.contactId, contact.lookupKey)
        if (!context.openIntent(Intent(Intent.ACTION_VIEW, uri))) feedback = R.string.contact_editor_unavailable
    }

    Column(Modifier.fillMaxSize()) {
        PhoneSearch(query, R.string.phone_find_contact, Modifier.padding(horizontal = 16.dp)) {
            query = it
            list.requestScrollToItem(0)
        }
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(), state = list,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    FilterChip(favorites, { favorites = !favorites; list.requestScrollToItem(0) }, { Text(stringResource(R.string.contact_favorites), maxLines = 1) })
                    FilterChip(groupId != null, { dialog = ContactsMenu.Groups },
                        { Text(groupName ?: stringResource(R.string.contact_groups), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                        modifier = Modifier.weight(1f, fill = false))
                    IconButton(onClick = {
                        if (!context.openContactEditor()) feedback = R.string.contact_editor_unavailable
                    }) { Icon(Icons.Outlined.PersonAdd, stringResource(R.string.contact_add)) }
                    IconButton(onClick = { onShowTools(true) }) {
                        Icon(Icons.Outlined.MoreVert, stringResource(R.string.phone_manage_contacts))
                    }
                }
                feedback?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (contacts.isEmpty()) {
                    Text(stringResource(when {
                        results == null -> R.string.archive_loading
                        results.isFailure -> R.string.contact_unavailable
                        else -> R.string.phone_no_contacts
                    }))
                }
            }
        }
        if (showMostCalled) {
            item {
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.TrendingUp, null, tint = PhoneTone.Plum.ink)
                        Text(stringResource(R.string.contact_most_called, FREQUENT_CONTACT_DAYS),
                            style = MaterialTheme.typography.titleMedium)
                    }
                    when {
                        !canReadCallLog -> TextButton(onClick = requestCallLog) {
                            Text(stringResource(R.string.phone_allow_call_log))
                        }
                        mostCalled?.isFailure == true -> Text(stringResource(R.string.phone_call_log_unavailable))
                        frequentContacts.isEmpty() && results != null && (mostCalled != null || contacts.isEmpty()) -> Text(
                            stringResource(R.string.contact_most_called_empty),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            items(frequentContacts, key = { "frequent-${it.contact.contactId}" }) { entry ->
                val contact = entry.contact
                val target = dialable(contact.number)
                val count = pluralStringResource(R.plurals.contact_most_called_count, entry.count, entry.count)
                PhoneListRow(contact.name, stringResource(R.string.contact_most_called_detail, displayPhoneNumber(contact.number, region), count),
                    onCall = { onCall(target) }, dialable = target.isNotBlank()) { openContact(contact) }
            }
        }
        items(contacts, key = ContactNumber::id) { contact ->
            val target = dialable(contact.number)
            PhoneListRow(contact.name, displayPhoneNumber(contact.number, region), onCall = { onCall(target) }, dialable = target.isNotBlank()) {
                openContact(contact)
            }
        }
    }
    }
    if (showTools) AlertDialog(
        onDismissRequest = { onShowTools(false) },
        title = { Text(stringResource(R.string.phone_manage_contacts)) },
        text = {
            Column {
                TextButton(onClick = {
                    onShowTools(false)
                    if (!context.openIntent(Intent(Intent.ACTION_VIEW, ContactsContract.Profile.CONTENT_URI)) &&
                        !context.openContacts()) feedback = R.string.contact_editor_unavailable
                }) { Text(stringResource(R.string.contact_profile)) }
                TextButton(onClick = { onShowTools(false); dialog = ContactsMenu.Groups }) { Text(stringResource(R.string.contact_groups)) }
                TextButton(onClick = { onShowTools(false); dialog = ContactsMenu.Duplicates }) { Text(stringResource(R.string.contact_duplicates)) }
                TextButton(enabled = contacts.isNotEmpty(), onClick = { onShowTools(false); dialog = ContactsMenu.Jump }) {
                    Text(stringResource(R.string.contact_jump))
                }
                TextButton(onClick = {
                    onShowTools(false)
                    if (!context.openContacts()) feedback = R.string.contact_editor_unavailable
                }) { Text(stringResource(R.string.contact_open_system)) }
            }
        },
        confirmButton = { TextButton(onClick = { onShowTools(false) }) { Text(stringResource(R.string.general_close)) } }
    )
    when (dialog) {
        ContactsMenu.Groups -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.contact_groups)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    item {
                        TextButton(onClick = {
                            groupId = null
                            list.requestScrollToItem(0)
                            groupName = null
                            dialog = null
                        }) { Text(stringResource(R.string.contact_all_groups)) }
                    }
                    items(groups.orEmpty(), key = PhoneContactGroup::id) { group ->
                        TextButton(onClick = {
                            groupId = group.id
                            list.requestScrollToItem(0)
                            groupName = group.title
                            dialog = null
                        }) { Text(group.title) }
                    }
                    if (groups?.isEmpty() == true) item { Text(stringResource(R.string.contact_no_groups)) }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.general_close)) } }
        )
        ContactsMenu.Duplicates -> if (mergeSelection == null) AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.contact_duplicates)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 340.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        feedback?.let { Text(stringResource(it)) }
                        Text(stringResource(when {
                            duplicates == null -> R.string.archive_loading
                            duplicates?.isEmpty() == true -> R.string.contact_no_duplicates
                            else -> R.string.contact_duplicate_hint
                        }))
                    }
                    items(duplicates.orEmpty()) { candidates ->
                        Text(candidates.take(3).joinToString(" · ") { it.name })
                        Text(displayPhoneNumber(candidates.first().number, region), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { mergeSelection = candidates }) {
                            Text(stringResource(R.string.contact_review_merge))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.general_close)) } }
        )
        ContactsMenu.Jump -> {
            val sections = remember(contacts) {
                contacts.withIndex().distinctBy { position -> contactInitial(position.value.name) }
            }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.contact_jump)) },
                text = {
                    LazyColumn(Modifier.heightIn(max = 340.dp)) {
                        items(sections) { (index, entry) ->
                            TextButton(onClick = {
                                dialog = null
                                scope.launch { list.scrollToItem(index + 1 + mostCalledRows) }
                            }) { Text(contactInitial(entry.name).toString()) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.general_close)) } }
            )
        }
        null -> Unit
    }
    mergeSelection?.let { selection ->
        AlertDialog(
            onDismissRequest = { if (!merging) mergeSelection = null },
            title = { Text(stringResource(R.string.contact_review_merge)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 270.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item { Text(stringResource(R.string.contact_merge_explanation)) }
                    items(selection, key = ContactNumber::contactId) { Text(it.name) }
                }
            },
            confirmButton = {
                TextButton(enabled = !merging, onClick = {
                    feedback = null
                    if (context.hasPermission(Manifest.permission.WRITE_CONTACTS)) mergeContacts(selection)
                    else writePermission.launch(Manifest.permission.WRITE_CONTACTS)
                }) { Text(stringResource(R.string.contact_merge)) }
            },
            dismissButton = { TextButton(enabled = !merging, onClick = { mergeSelection = null }) {
                Text(stringResource(R.string.general_close))
            } }
        )
    }
}

private fun contactInitial(name: String): Char = name.firstOrNull()?.takeIf(Char::isLetter)?.uppercaseChar() ?: '#'
