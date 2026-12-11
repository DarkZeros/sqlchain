package org.sqlchain.messenger.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sqlchain.core.Document
import org.sqlchain.core.Kit
import org.sqlchain.core.RoomCrypto
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.ChatMessage
import org.sqlchain.messenger.MAX_VERSION_FILE
import org.sqlchain.messenger.MsgState
import org.sqlchain.messenger.RoomInfo
import org.sqlchain.messenger.document
import org.sqlchain.messenger.latestVersion
import org.sqlchain.messenger.roomKey
import org.sqlchain.messenger.textDocument
import org.sqlchain.messenger.versionContent

/** A chat: a direct one or a group (room [owner], [room]). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomScreen(vm: AppViewModel, owner: Long, room: Long, snackbar: SnackbarHostState) {
    val chat = LocalChatColors.current
    val info = vm.room(owner, room)
    val key = roomKey(owner, room)
    val msgs = vm.messagesIn(key)
    val list = rememberLazyListState()
    var draft by rememberSaveable(key) { mutableStateOf("") }
    val items = remember(msgs) { chatItems(msgs) }
    LaunchedEffect(items.size) { list.animateScrollToItem(0) }
    if (info == null) {
        LaunchedEffect(Unit) { vm.back() }
        return
    }
    val group = info.kind != "direct"
    val title = vm.titleOf(info)

    // Notices show over the messages, above the composer: over it, they would take the taps
    // meant for Send while they show.
    Scaffold(
        topBar = { RoomBar(vm, info, title, subtitle = roomSubtitle(info)) },
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().wallpaper(chat.wallpaper, chat.doodle).navigationBarsPadding().imePadding()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = list,
                    reverseLayout = true,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.Bottom),
                ) {
                    items(items.size, key = { items[it].key }) {
                        when (val r = items[it]) {
                            is ChatItem.Message -> Bubble(r.m, first = r.first, author = if (group && r.first && !r.m.outgoing) vm.nameOf(r.m.author) else null) {
                                vm.retry(r.m)
                            }
                            is ChatItem.Day -> DayChip(r.timeMs)
                            ChatItem.Note -> EncryptionNote(group)
                        }
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
            when {
                info.gone -> GoneBar(vm, info)
                !vm.has(Kit.POSTS) && vm.kits != null -> Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "To write, create your posts table: your messages are kept there.",
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(onClick = { vm.installKit(Kit.POSTS) }, enabled = vm.busy == null) { Text("Create") }
                    }
                }
                else -> Composer(
                    draft, { draft = it },
                    canSend = vm.account != null,
                    send = { vm.send(owner, room, draft); draft = "" },
                )
            }
        }
    }
}

/** The line under a room's title: "3 members · end-to-end encrypted". */
internal fun roomSubtitle(r: RoomInfo): String = when (r.kind) {
    "direct" -> "end-to-end encrypted"
    "doc" -> "shared document · ${r.members.size} members"
    else -> "${r.members.size} members · end-to-end encrypted"
}

/** The top bar of a room or document: its title, and its menu (members, rename, leave, delete). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoomBar(vm: AppViewModel, r: RoomInfo, title: String, subtitle: String, extra: @Composable () -> Unit = {}) {
    val chat = LocalChatColors.current
    var menu by remember { mutableStateOf(false) }
    var members by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val mine = r.owner == vm.accId
    TopAppBar(
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { members = true }) {
                RoomAvatar(vm, r, title, 38.dp)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, style = MaterialTheme.typography.labelMedium, color = chat.onBar.copy(alpha = 0.8f), maxLines = 1)
                }
            }
        },
        navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        actions = {
            extra()
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Members") }, onClick = { menu = false; members = true })
                if (r.isAdmin && r.kind != "direct" && !r.gone) {
                    DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; renaming = true })
                }
                DropdownMenuItem(text = { Text("Check for messages") }, onClick = { menu = false; vm.refresh(fetch = true) })
                when {
                    r.gone -> DropdownMenuItem(text = { Text("Remove from this phone") }, onClick = { menu = false; confirm = "forget" })
                    mine -> DropdownMenuItem(text = { Text(if (r.kind == "doc") "Delete document" else "Delete chat") },
                        onClick = { menu = false; confirm = "delete" })
                    else -> DropdownMenuItem(text = { Text("Leave") }, onClick = { menu = false; confirm = "leave" })
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = chat.bar, titleContentColor = chat.onBar,
            navigationIconContentColor = chat.onBar, actionIconContentColor = chat.onBar,
        ),
    )
    if (members) MembersDialog(vm, r) { members = false }
    if (renaming) RenameDialog(vm, r) { renaming = false }
    confirm?.let { what ->
        val (q, text, button) = when (what) {
            "delete" -> Triple(
                "Delete for everyone?",
                "It is deleted from your rooms table: nobody can read it or write in it any more. Your messages in it " +
                    "are deleted from your posts table; each member's app deletes theirs when it sees it gone.",
                "Delete",
            )
            "leave" -> Triple(
                "Leave?",
                "You stop receiving its messages, and your own messages in it are deleted from your posts table.",
                "Leave",
            )
            else -> Triple("Remove from this phone?", "Its messages are deleted from this phone.", "Remove")
        }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(q) },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    when (what) {
                        "delete" -> vm.deleteRoom(r.owner, r.room)
                        "leave" -> vm.leaveRoom(r.owner, r.room)
                        else -> vm.forgetRoom(r.owner, r.room)
                    }
                }) { Text(button) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

/** Instead of the composer, once the room is gone: deleted by its owner, or this account was
 *  removed from it. */
@Composable
private fun GoneBar(vm: AppViewModel, r: RoomInfo) {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (r.kind == "doc") "This document was deleted, or you are no longer in it."
                else "This chat was deleted, or you are no longer in it.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = { vm.forgetRoom(r.owner, r.room) }) { Text("Remove") }
        }
    }
}

/** The members, with their roles. Admins add and remove people; the owner chooses the admins. */
@Composable
private fun MembersDialog(vm: AppViewModel, r: RoomInfo, close: () -> Unit) {
    var ref by remember { mutableStateOf("") }
    val me = vm.accId
    val owner = r.owner == me
    AlertDialog(
        onDismissRequest = close,
        title = { Text("${r.members.size} members") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                r.members.sortedWith(compareBy({ roleOrder(it.role) }, { vm.nameOf(it.acc).lowercase() })).forEach { m ->
                    var menu by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(vm.nameOf(m.acc), m.acc, 34.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(vm.nameOf(m.acc), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "#${m.acc}" + if (m.role != "member") " · ${m.role}" else "",
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val canRemove = r.isAdmin && m.acc != me && m.role != "owner" && (owner || m.role != "admin") && !r.gone
                        if (canRemove || owner && m.acc != me) {
                            Box {
                                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    if (owner && m.acc != me && !r.gone && r.kind != "direct") {
                                        DropdownMenuItem(
                                            text = { Text(if (m.role == "admin") "Make member" else "Make admin") },
                                            onClick = { menu = false; vm.setMemberRole(r.owner, r.room, m.acc, m.role != "admin") },
                                        )
                                    }
                                    if (canRemove) {
                                        DropdownMenuItem(
                                            text = { Text("Remove") }, leadingIcon = { Icon(Icons.Filled.Close, null) },
                                            onClick = { menu = false; vm.removeMember(r.owner, r.room, m.acc) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (r.isAdmin && !r.gone && r.kind != "direct") {
                    Spacer(Modifier.size(8.dp))
                    OutlinedTextField(
                        ref, { ref = it.trim() }, singleLine = true, label = { Text("Add: account number or key") },
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    )
                    val addable = vm.contacts.filter { c -> r.members.none { it.acc == c.accId } }
                    if (addable.isNotEmpty()) {
                        ContactPicker(addable, setOfNotNull(ref.toLongOrNull())) { ref = it.toString() }
                    }
                    Text(
                        "Adding or removing someone gives the chat a new key: those removed cannot read what is " +
                            "written after.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (r.isAdmin && !r.gone && r.kind != "direct") {
                TextButton(onClick = { vm.addMember(r.owner, r.room, ref); ref = "" }, enabled = ref.isNotEmpty() && vm.busy == null) {
                    Text("Add")
                }
            } else {
                TextButton(onClick = close) { Text("Close") }
            }
        },
        dismissButton = { if (r.isAdmin && !r.gone && r.kind != "direct") TextButton(onClick = close) { Text("Close") } },
    )
}

private fun roleOrder(role: String) = when (role) {
    "owner" -> 0
    "admin" -> 1
    else -> 2
}

@Composable
private fun RenameDialog(vm: AppViewModel, r: RoomInfo, close: () -> Unit) {
    var name by remember { mutableStateOf(r.name ?: "") }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Rename") },
        text = {
            OutlinedTextField(
                name, { name = it.take(100) }, singleLine = true, label = { Text("Name") }, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("Encrypted: only the members read it.") },
            )
        },
        confirmButton = {
            TextButton(onClick = { vm.renameRoom(r.owner, r.room, name); close() }, enabled = name.isNotBlank()) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

/** What the chat list shows, bottom-up: the newest message first (the list's item 0), a day chip
 *  above each day's first message, and the encryption note at the top. */
internal sealed interface ChatItem {
    val key: Any

    /** [first]: the first of a run of messages from the same author, drawn with a tail (and in a
     *  group, the author's name). */
    data class Message(val m: ChatMessage, val first: Boolean) : ChatItem {
        override val key: Any get() = m.localId
    }

    data class Day(val timeMs: Long) : ChatItem {
        override val key: Any get() = "day-${dayOf(timeMs)}"
    }

    data object Note : ChatItem {
        override val key: Any get() = "note"
    }
}

/** [msgs], oldest first, as the chat list shows them (see [ChatItem]). */
internal fun chatItems(msgs: List<ChatMessage>): List<ChatItem> {
    val out = ArrayList<ChatItem>(msgs.size * 2 + 1)
    for (i in msgs.indices.reversed()) {
        val m = msgs[i]
        val prev = msgs.getOrNull(i - 1)
        val newDay = prev == null || dayOf(prev.timeMs) != dayOf(m.timeMs)
        out.add(ChatItem.Message(m, first = newDay || prev!!.author != m.author))
        if (newDay) out.add(ChatItem.Day(m.timeMs))
    }
    out.add(ChatItem.Note)
    return out
}

@Composable
private fun EncryptionNote(group: Boolean) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (group) "Messages are encrypted with the group's key: only its members can read them."
                    else "Messages are encrypted for your two keys. Only you two can read them.",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun DayChip(timeMs: Long) {
    val chat = LocalChatColors.current
    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(8.dp), color = chat.chip, shadowElevation = 1.dp) {
            Text(formatDay(timeMs), style = MaterialTheme.typography.labelMedium, color = chat.meta,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
        }
    }
}

/** A message; [author] above it (the first of a run, in a group). A failed one is sent again when
 *  tapped ([retry]). */
@Composable
private fun Bubble(m: ChatMessage, first: Boolean, author: String?, retry: () -> Unit) {
    val chat = LocalChatColors.current
    val mine = m.outgoing
    val r = 14.dp
    val shape = when {
        !first -> RoundedCornerShape(r)
        mine -> RoundedCornerShape(r, 4.dp, r, r)
        else -> RoundedCornerShape(4.dp, r, r, r)
    }
    val color = when (m.state) {
        MsgState.FAILED, MsgState.UNREADABLE -> MaterialTheme.colorScheme.errorContainer
        else -> if (mine) chat.bubbleOut else chat.bubbleIn
    }
    Box(
        Modifier.fillMaxWidth().padding(top = if (first) 6.dp else 0.dp),
        contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Surface(
            shape = shape, color = color, shadowElevation = 0.5.dp,
            modifier = Modifier.widthIn(min = 80.dp, max = 310.dp)
                .then(if (m.state == MsgState.FAILED) Modifier.clickable(onClick = retry) else Modifier),
        ) {
            Column(Modifier.padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 4.dp)) {
                if (author != null) {
                    Text(author, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                        color = avatarColor(m.author), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                when {
                    m.state == MsgState.UNREADABLE -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Warning, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(6.dp))
                        Text("This message cannot be shown: ${m.error ?: "unknown problem"}",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                    m.state == MsgState.DELETED -> Text(
                        "Deleted: its writer no longer stores it", style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic, color = chat.meta,
                    )
                    m.kind != RoomCrypto.KIND_TEXT -> Text(
                        "A message this app cannot show", style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic, color = chat.meta,
                    )
                    else -> Text(m.text, style = MaterialTheme.typography.bodyLarge, color = chat.onBubble)
                }
                if (m.state == MsgState.FAILED) {
                    Text("Not sent: ${m.error ?: "error"}. Tap to send again.", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error)
                }
                Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatClock(m.timeMs), style = MaterialTheme.typography.labelSmall, color = chat.meta)
                    if (mine) {
                        Spacer(Modifier.width(4.dp))
                        StateIcon(m.state, Modifier.size(15.dp))
                    } else if (m.state == MsgState.POOLED) {
                        // Read from the pool: no block has it yet.
                        Spacer(Modifier.width(4.dp))
                        Icon(AppIcons.Schedule, "Not in a block yet", Modifier.size(13.dp), tint = chat.meta)
                    }
                }
            }
        }
    }
}

@Composable
private fun Composer(draft: String, onChange: (String) -> Unit, canSend: Boolean, send: () -> Unit) {
    val chat = LocalChatColors.current
    val bytes = draft.toByteArray().size
    val tooLong = bytes > RoomCrypto.MAX_CONTENT
    Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.Bottom) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp,
            modifier = Modifier.weight(1f)) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                Box {
                    if (draft.isEmpty()) {
                        Text("Message", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    BasicTextField(
                        draft, onChange, maxLines = 6,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 24.dp),
                    )
                }
                if (bytes > RoomCrypto.MAX_CONTENT * 3 / 4) {
                    Text("$bytes / ${RoomCrypto.MAX_CONTENT} bytes", style = MaterialTheme.typography.labelSmall,
                        color = if (tooLong) MaterialTheme.colorScheme.error else chat.meta)
                }
            }
        }
        Spacer(Modifier.width(6.dp))
        val enabled = draft.isNotBlank() && !tooLong && canSend
        FloatingActionButton(
            onClick = { if (enabled) send() },
            shape = CircleShape,
            containerColor = if (enabled) chat.unread else MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = if (enabled) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            elevation = FloatingActionButtonDefaults.elevation(1.dp, 1.dp, 1.dp, 1.dp),
            modifier = Modifier.size(50.dp),
        ) { Icon(Icons.AutoMirrored.Filled.Send, "Send", Modifier.padding(start = 3.dp)) }
    }
}

// shared documents -------------------------------------------------------------------------------

/**
 * A shared document (a room of kind doc): its latest version, which any member may replace: text,
 * a picture or a file. Each version is a post in its writer's posts table; older ones are kept
 * until their writers delete them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocScreen(vm: AppViewModel, owner: Long, room: Long, snackbar: SnackbarHostState) {
    val info = vm.room(owner, room)
    val key = roomKey(owner, room)
    val latest = latestVersion(vm.messages, key)
    val current = remember(latest?.localId, latest?.doc, latest?.text) { latest?.document }
    var editing by rememberSaveable(key) { mutableStateOf(false) }
    val draft = rememberDocDraft(key, null)
    if (info == null) {
        LaunchedEffect(Unit) { vm.back() }
        return
    }
    val title = vm.titleOf(info)
    val canWrite = !info.gone && vm.has(Kit.POSTS)
    Scaffold(
        topBar = {
            RoomBar(vm, info, title, "shared document · ${info.members.size} members") {
                if (!editing && canWrite) {
                    IconButton(onClick = { draft.take(current); editing = true }) { Icon(Icons.Filled.Edit, "Edit") }
                }
            }
        },
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        // Notices over the document, above "Save version" (as in a chat, above Send).
        Column(Modifier.padding(pad).fillMaxSize().navigationBarsPadding().imePadding()) {
            if (info.gone) GoneBar(vm, info)
            if (!vm.has(Kit.POSTS) && vm.kits != null && !info.gone) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("To edit, create your posts table: your versions are kept there.",
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        FilledTonalButton(onClick = { vm.installKit(Kit.POSTS) }, enabled = vm.busy == null) { Text("Create") }
                    }
                }
            }
            val content = if (editing) versionContent(draft.document()) else null
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (editing) {
                    Column(Modifier.fillMaxSize().padding(12.dp).then(
                        if (draft.file != null) Modifier.verticalScroll(rememberScrollState()) else Modifier)) {
                        DocEditor(
                            draft, MAX_VERSION_FILE, content?.size ?: 0, RoomCrypto.MAX_CONTENT, title,
                            maxLines = Int.MAX_VALUE, textField = Modifier.fillMaxWidth().weight(1f),
                        )
                    }
                } else {
                    DocVersion(vm, latest, current, title, canWrite)
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
            if (editing) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { editing = false }) { Text("Cancel") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { vm.saveVersion(owner, room, draft.document()); editing = false },
                        enabled = content != null && content.size <= RoomCrypto.MAX_CONTENT && !draft.reading &&
                            !content.contentEquals(current?.let(::versionContent) ?: versionContent(textDocument(""))),
                    ) { Text("Save version") }
                }
            }
        }
    }
}

/** A document's newest version ([latest], null: none yet; [doc]: what it holds), who saved it
 *  and when. */
@Composable
private fun DocVersion(vm: AppViewModel, latest: ChatMessage?, doc: Document?, title: String, canWrite: Boolean) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        if (latest == null) {
            Text(
                "Empty. " + if (canWrite) "Tap the pencil to write its first version: text, a picture or a file." else "",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                "Version by ${vm.nameOf(latest.author)} · ${formatTime(latest.timeMs)}" +
                    when (latest.state) {
                        MsgState.SENDING, MsgState.POOLED -> " · saving"
                        MsgState.FAILED -> " · not saved: ${latest.error ?: "error"}"
                        else -> ""
                    },
                style = MaterialTheme.typography.labelMedium,
                color = if (latest.state == MsgState.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(12.dp))
            if (doc != null) DocumentView(doc, fallbackName = title)
        }
    }
}
