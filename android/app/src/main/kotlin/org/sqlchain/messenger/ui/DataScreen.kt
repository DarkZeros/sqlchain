package org.sqlchain.messenger.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sqlchain.core.Document
import org.sqlchain.core.Kit
import org.sqlchain.core.Sharing
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.MAX_ITEM_FILE
import org.sqlchain.messenger.MyItem
import org.sqlchain.messenger.SharedItem

/** Test tags: the Data tab's "New" buttons (a document or link, a shared document). */
internal const val NEW_ITEM_TAG = "new-item"
internal const val NEW_DOC_TAG = "new-doc"

/** Links open in the browser only with these schemes: anything else is shown, not opened. */
internal fun openableLink(url: String): Boolean {
    val u = url.trim().lowercase()
    return (u.startsWith("https://") || u.startsWith("http://")) && u.length > 8 && u.none { it.isWhitespace() }
}

/**
 * Data: the profile (public, for chosen contacts, private), this account's documents (text,
 * pictures, files) and links (shared read-only with chosen contacts), the shared documents it is
 * in (editable by their members), and what contacts share with it.
 */
@Composable
fun DataTab(vm: AppViewModel) {
    if (vm.account == null) {
        ActivateAccount(vm)
        return
    }
    LaunchedEffect(vm.accId, vm.contacts.size, vm.kits) { vm.loadData() }
    var editingProfile by remember { mutableStateOf(false) }
    var editingPrivate by remember { mutableStateOf(false) }
    var item by remember { mutableStateOf<MyItem?>(null) }
    var newItem by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<SharedItem?>(null) }
    var newDoc by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        val missing = missingKits(vm.kits, listOf(Kit.PROFILE, Kit.DATA))
        if (missing.isNotEmpty()) {
            KitsCard(
                vm, missing, "Profile and data",
                "Each is a table in your account, paying storage rent: create only those you need.",
            )
        }

        // profile --------------------------------------------------------------------------------
        SectionTitle("Profile")
        val p = vm.sharedProfile
        if (vm.has(Kit.PROFILE)) {
            LevelRow(
                Icons.Filled.Person, "Public",
                listOf(p.publicName, p.publicAbout).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { "Nothing yet" },
                "Anyone can read it",
            ) { editingProfile = true }
            LevelRow(
                AppIcons.Group, "Contacts",
                listOf(p.contactsName, p.contactsAbout).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { "Nothing yet" },
                when (p.readers.size) {
                    0 -> "No contact can read it"
                    1 -> "1 contact can read it"
                    else -> "${p.readers.size} contacts can read it"
                } + if (!p.onChain && p.epoch > 0) " · not saved yet" else "",
            ) { editingProfile = true }
        }
        LevelRow(
            Icons.Filled.Lock, "Private",
            listOf(vm.profile.name, vm.profile.notes.lineSequence().firstOrNull() ?: "").filter { it.isNotBlank() }
                .joinToString(" · ").ifEmpty { "Nothing yet" },
            "Only you: encrypted for your own key",
        ) { editingPrivate = true }

        // my items -------------------------------------------------------------------------------
        if (vm.has(Kit.DATA)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) {
                SectionTitle("My documents", Modifier.weight(1f))
                if (vm.dataLoading) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    IconButton(onClick = { vm.loadData() }) { Icon(Icons.Filled.Refresh, "Read again") }
                }
                TextButton(onClick = { newItem = true }, Modifier.testTag(NEW_ITEM_TAG)) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("New")
                }
            }
            if (vm.items.isEmpty()) {
                Hint("Documents (text, a picture or a file of up to 30 KB) and links you keep on the chain, encrypted. Share each with the contacts you choose: they can read it, not change it.")
            }
            vm.items.sortedByDescending { it.updatedMs }.forEach { i ->
                ItemRow(
                    kindIcon(i.kind, i.type), i.title.ifBlank { "Untitled" },
                    when (i.readers.size) {
                        0 -> "Only you"
                        else -> "Shared with " + i.readers.joinToString(", ") { vm.nameOf(it) }
                    } + if (!i.onChain) " · saving" else "",
                ) { item = i }
            }
        }

        // shared documents ----------------------------------------------------------------------
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) {
            SectionTitle("Shared documents", Modifier.weight(1f))
            TextButton(onClick = { newDoc = true }, Modifier.testTag(NEW_DOC_TAG)) {
                Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("New")
            }
        }
        val docs = vm.docs()
        if (docs.isEmpty()) {
            Hint("Documents that several accounts edit, of text, a picture or a file: each member can save a new version. Like a chat, they live in their creator's rooms table.")
        }
        docs.forEach { ChatRowView(vm, it) }

        // shared with me ---------------------------------------------------------------------------
        SectionTitle("Shared with me")
        if (vm.sharedWithMe.isEmpty()) {
            Hint(if (vm.dataLoading) "Reading…" else "What your contacts share with you shows here.")
        }
        vm.sharedWithMe.forEach { s ->
            ItemRow(kindIcon(s.item.kind, s.item.document.type), s.item.title.ifBlank { "Untitled" }, "From ${vm.nameOf(s.owner)}") {
                viewing = s
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    if (editingProfile) ProfileDialog(vm) { editingProfile = false }
    if (editingPrivate) {
        EditDetailsDialog(
            "Private", vm.profile.name, vm.profile.notes,
            "Only your key reads them: they are kept encrypted with your contacts.",
            onSave = vm::editProfile, close = { editingPrivate = false },
        )
    }
    if (newItem) ItemDialog(vm, null) { newItem = false }
    item?.let { ItemDialog(vm, it) { item = null } }
    viewing?.let { ViewItemDialog(vm, it) { viewing = null } }
    if (newDoc) NewDocDialog(vm) { newDoc = false }
}

/** A link, or a document of text, a picture or another file. */
private fun kindIcon(kind: String, type: String): ImageVector = when {
    kind == Sharing.KIND_LINK -> AppIcons.Link
    type == Document.TEXT -> AppIcons.Note
    type.startsWith("image/") -> AppIcons.Image
    else -> AppIcons.File
}

@Composable
private fun Hint(text: String) = Text(
    text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
)

@Composable
private fun LevelRow(icon: ImageVector, level: String, value: String, who: String, edit: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = edit).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f)) {
            Text(level, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(value, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(who, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Filled.Edit, "Edit", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ItemRow(icon: ImageVector, title: String, subtitle: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconDisc(icon, MaterialTheme.colorScheme.primary, 44.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    HorizontalDivider(Modifier.padding(start = 74.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

/** The public and contacts levels of the profile, and which contacts read the second. */
@Composable
private fun ProfileDialog(vm: AppViewModel, close: () -> Unit) {
    val p = vm.sharedProfile
    var publicName by remember { mutableStateOf(p.publicName) }
    var publicAbout by remember { mutableStateOf(p.publicAbout) }
    var contactsName by remember { mutableStateOf(p.contactsName) }
    var contactsAbout by remember { mutableStateOf(p.contactsAbout) }
    var readers by remember { mutableStateOf(p.readers.toSet()) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Your profile") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Public: anyone can read it", style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(publicName, { publicName = it.take(100) }, label = { Text("Name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(publicAbout, { publicAbout = it.take(1000) }, label = { Text("About") }, maxLines = 4,
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Text("Contacts: only those you tick", style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(contactsName, { contactsName = it.take(100) }, label = { Text("Name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(contactsAbout, { contactsAbout = it.take(1000) }, label = { Text("About") }, maxLines = 4,
                    modifier = Modifier.fillMaxWidth())
                if (vm.contacts.isEmpty()) {
                    Text("Add contacts first (Account tab).", style = MaterialTheme.typography.bodySmall)
                } else {
                    ContactPicker(vm.contacts, readers) { a -> readers = if (a in readers) readers - a else readers + a }
                }
                Text(
                    "Each save uses a new key: a contact you untick cannot read the new version (what they read before, " +
                        "they may have kept).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { vm.saveSharedProfile(publicName, publicAbout, contactsName, contactsAbout, readers.toList()); close() },
                enabled = vm.busy == null,
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

/** A document (text, a picture or a file) or a link of this account: new ([old] null) or a new
 *  version of [old]. */
@Composable
private fun ItemDialog(vm: AppViewModel, old: MyItem?, close: () -> Unit) {
    var kind by remember { mutableStateOf(old?.kind ?: Sharing.KIND_DOC) }
    var title by remember { mutableStateOf(old?.title ?: "") }
    val draft = rememberDocDraft(old?.id, old?.takeIf { !it.isLink }?.document())
    var url by remember { mutableStateOf(old?.url ?: "") }
    var readers by remember { mutableStateOf(old?.readers?.toSet() ?: emptySet()) }
    var deleting by remember { mutableStateOf(false) }
    val link = kind == Sharing.KIND_LINK
    val doc = if (link) null else draft.document()
    // The whole item as the chain will hold it: its header (title, type, name…) and its data.
    val size = MyItem.of("", 1, kind, title.trim(), doc, url.trim(), emptyList(), System.currentTimeMillis(), false)
        .let { Document.encode(it.content(), it.data()).size }
    // A picture or file picked with no title yet gives its name.
    val picked = draft.file?.name
    LaunchedEffect(picked) { if (picked != null && title.isBlank()) title = picked.substringBeforeLast('.').take(200) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (old == null) "New" else "Edit") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (old == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!link, { kind = Sharing.KIND_DOC }, { Text("Document") })
                        FilterChip(link, { kind = Sharing.KIND_LINK }, { Text("Link") })
                    }
                }
                OutlinedTextField(title, { title = it.take(200) }, label = { Text("Title") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                if (link) {
                    OutlinedTextField(
                        url, { url = it.trim() }, label = { Text("Address (https://…)") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        supportingText = {
                            Text("For a file kept elsewhere: only those you share it with see the address.")
                        },
                    )
                } else {
                    DocEditor(draft, MAX_ITEM_FILE, size, Sharing.MAX_DOCUMENT, "Text", minLines = 4)
                }
                Text("Share with (they can read it, not change it)", style = MaterialTheme.typography.labelLarge)
                if (vm.contacts.isEmpty()) {
                    Text("No contacts yet: only you can read it.", style = MaterialTheme.typography.bodySmall)
                } else {
                    ContactPicker(vm.contacts, readers) { a -> readers = if (a in readers) readers - a else readers + a }
                }
                if (old != null) {
                    TextButton(onClick = { deleting = true }) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { vm.saveItem(old, kind, title, doc, url, readers.toList()); close() },
                enabled = vm.busy == null && size <= Sharing.MAX_DOCUMENT && title.isNotBlank() && !draft.reading &&
                    (!link || openableLink(url)),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
    if (deleting && old != null) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete “${old.title}”?") },
            text = { Text("It is deleted from your data table: those you shared it with can no longer read it.") },
            confirmButton = { TextButton(onClick = { deleting = false; vm.deleteItem(old); close() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
        )
    }
}

/** Something a contact shares: read-only. A link opens in the browser (http and https only); a
 *  picture or file can be saved on the phone. */
@Composable
private fun ViewItemDialog(vm: AppViewModel, s: SharedItem, close: () -> Unit) {
    val uri = LocalUriHandler.current
    val c = s.item.content
    val url = c.optString("url")
    val doc = remember(s) { s.item.document }
    AlertDialog(
        onDismissRequest = close,
        icon = { IconDisc(kindIcon(s.item.kind, doc.type), MaterialTheme.colorScheme.primary) },
        title = { Text(s.item.title.ifBlank { "Untitled" }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Shared by ${vm.nameOf(s.owner)} · version ${s.item.version}", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                if (s.item.kind == Sharing.KIND_LINK) {
                    Text(url, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                } else {
                    DocumentView(doc, fallbackName = s.item.title.ifBlank { "document" })
                }
            }
        },
        confirmButton = {
            if (s.item.kind == Sharing.KIND_LINK && openableLink(url)) {
                TextButton(onClick = { runCatching { uri.openUri(url) }; close() }) { Text("Open") }
            } else {
                TextButton(onClick = close) { Text("Close") }
            }
        },
        dismissButton = { if (s.item.kind == Sharing.KIND_LINK) TextButton(onClick = close) { Text("Close") } },
    )
}

/** A shared document: a room of kind doc, with a title and its members. */
@Composable
private fun NewDocDialog(vm: AppViewModel, close: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(setOf<Long>()) }
    var typed by remember { mutableStateOf("") }
    if (!vm.has(Kit.ROOMS)) {
        AlertDialog(
            onDismissRequest = close,
            title = { Text("New shared document") },
            text = { Text("Shared documents live in your rooms table, like the chats you start. Create it first.") },
            confirmButton = {
                TextButton(onClick = { vm.installKit(Kit.ROOMS); close() }, enabled = vm.busy == null && vm.kits != null) {
                    Text("Create rooms table")
                }
            },
            dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = close,
        icon = { IconDisc(AppIcons.Doc, MaterialTheme.colorScheme.primary) },
        title = { Text("New shared document") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { title = it.take(100) }, label = { Text("Title") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                if (vm.contacts.isNotEmpty()) {
                    Text("Who can edit it", style = MaterialTheme.typography.labelLarge)
                    ContactPicker(vm.contacts, picked) { a -> picked = if (a in picked) picked - a else picked + a }
                }
                OutlinedTextField(
                    typed, { typed = it }, label = { Text("Other accounts (numbers or keys)") }, modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { vm.newRoom("doc", title, roomRefs(picked, typed)); close() },
                enabled = title.isNotBlank() && vm.busy == null,
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}
