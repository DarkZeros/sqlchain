package org.sqlchain.messenger.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.sqlchain.core.Kit
import org.sqlchain.core.RoomCrypto
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.ChatMessage
import org.sqlchain.messenger.ChatRow
import org.sqlchain.messenger.Contact
import org.sqlchain.messenger.MsgState
import org.sqlchain.messenger.Request
import org.sqlchain.messenger.RoomInfo
import org.sqlchain.messenger.Route
import org.sqlchain.messenger.kitLabel
import org.sqlchain.messenger.kitPurpose

/** The home screen's tabs. The network is not one: the connection line at the top opens it. */
enum class Tab(val label: String) { CHATS("Chats"), DATA("Data"), WALLET("Wallet"), ACCOUNT("Account") }

/** The tables chats need: the inbox (requests and invitations), posts (to write), rooms (to start). */
val CHAT_KITS = listOf(Kit.INBOX, Kit.POSTS, Kit.ROOMS)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    var tab by rememberSaveable { mutableStateOf(Tab.CHATS) }
    var newChat by remember { mutableStateOf(false) }
    val chat = LocalChatColors.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(if (tab == Tab.CHATS) "SQLChain" else tab.label)
                        NetworkLine(vm) { vm.open(Route.Network) }
                    }
                },
                actions = {
                    vm.account?.let {
                        Pill(
                            formatCredits(vm.available ?: 0), chat.onBar.copy(alpha = 0.16f), chat.onBar,
                            Modifier.padding(end = 4.dp).clickable { tab = Tab.WALLET },
                        )
                    }
                    // The connection: its state, and the network screen.
                    IconButton(onClick = { vm.open(Route.Network) }) {
                        BadgedBox(badge = { if (vm.connectionError != null) Badge() }) { Icon(AppIcons.Hub, "Network") }
                    }
                    IconButton(onClick = { vm.refresh(fetch = true) }) { Icon(Icons.Filled.Refresh, "Refresh") }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = chat.bar, titleContentColor = chat.onBar, actionIconContentColor = chat.onBar,
                ),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                val unread = vm.chats().sumOf { it.unread } + vm.pendingRequests().size
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t, onClick = { tab = t }, label = { Text(t.label) },
                        icon = {
                            BadgedBox(badge = {
                                if (t == Tab.CHATS && unread > 0) Badge(containerColor = chat.unread) { Text("$unread") }
                            }) { Icon(t.icon(), t.label) }
                        },
                        colors = NavigationBarItemDefaults.colors(
                            indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )
                }
            }
        },
        floatingActionButton = {
            if (tab == Tab.CHATS && vm.account != null) {
                FloatingActionButton(
                    onClick = { newChat = true }, containerColor = chat.unread, contentColor = MaterialTheme.colorScheme.onSecondary,
                ) { Icon(AppIcons.Chat, "New chat") }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            vm.busy?.let {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = chat.unread)
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "$it…", style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            vm.connectionError?.let { ConnectionBanner(it) { vm.open(Route.Network) } }
            when (tab) {
                Tab.CHATS -> ChatsTab(vm) { newChat = true }
                Tab.DATA -> DataTab(vm)
                Tab.WALLET -> WalletTab(vm)
                Tab.ACCOUNT -> AccountTab(vm)
            }
        }
    }
    if (newChat) NewChatDialog(vm) { newChat = false }
}

private fun Tab.icon(): ImageVector = when (this) {
    Tab.CHATS -> AppIcons.Chat
    Tab.DATA -> AppIcons.Data
    Tab.WALLET -> AppIcons.Wallet
    Tab.ACCOUNT -> Icons.Filled.AccountCircle
}

/** "● Test network · online" under the title, or "… · last connected 25 s ago": tapping it opens
 *  the network screen. */
@Composable
private fun NetworkLine(vm: AppViewModel, open: () -> Unit) {
    val chat = LocalChatColors.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val failed = vm.connectionError != null
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable(onClick = open)) {
        StatusDot(
            when {
                failed -> StatusKind.DOWN
                isOnline(vm.lastOkMs, false, vm.syncEveryMs, now) -> StatusKind.UP
                else -> StatusKind.SEARCHING
            },
        )
        Spacer(Modifier.width(6.dp))
        Text(
            vm.networkLabel + " · " + connectionLabel(vm.lastOkMs, failed, vm.syncEveryMs, now),
            style = MaterialTheme.typography.labelMedium, color = chat.onBar.copy(alpha = 0.8f),
        )
    }
}

@Composable
private fun ConnectionBanner(text: String, open: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth().clickable(onClick = open)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f))
            Text("Network", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
        }
    }
}

// chats ------------------------------------------------------------------------------------------

@Composable
private fun ChatsTab(vm: AppViewModel, newChat: () -> Unit) {
    if (vm.account == null) {
        ActivateAccount(vm)
        return
    }
    val rows = vm.chats()
    val pending = vm.pendingRequests()
    val missing = missingKits(vm.kits, CHAT_KITS)
    if (rows.isEmpty() && pending.isEmpty() && missing.isEmpty()) {
        EmptyState(
            AppIcons.Chat, "No chats yet",
            "Start a chat with an account number or a public key, or a group with several.",
        ) { Button(onClick = newChat) { Text("New chat") } }
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (missing.isNotEmpty()) {
            item(key = "kits") {
                KitsCard(
                    vm, missing, "Set up chats",
                    "Each is a table in your account, paying storage rent: create only those you need.",
                )
            }
        }
        if (pending.isNotEmpty()) {
            item(key = "requests") { SectionTitle("Requests") }
            items(pending, key = { "request-${it.localId}" }) { r -> RequestRow(vm, r) }
            if (rows.isNotEmpty()) item(key = "chats") { SectionTitle("Chats") }
        }
        items(rows, key = { it.room.key }) { c -> ChatRowView(vm, c) }
    }
}

/** Activate the account: the faucet, or credits from someone. */
@Composable
internal fun ActivateAccount(vm: AppViewModel) = EmptyState(
    AppIcons.Wallet, "Activate your account",
    "An account exists once it receives credits. Get some from the network's faucet, or from a friend.",
) { if (showFaucetButton(vm.faucetAvailable, nodesFound = vm.nodes.isNotEmpty())) FaucetButton(vm) }

/** The [wanted] tables this account does not have yet (none while that is not known). */
internal fun missingKits(have: Set<Kit>?, wanted: List<Kit>): List<Kit> = if (have == null) emptyList() else wanted.filter { it !in have }

/** A button for each table in [kits]: the app creates only those the user asks for. */
@Composable
internal fun KitsCard(vm: AppViewModel, kits: List<Kit>, title: String, text: String) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
            kits.forEach { k ->
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(kitLabel(k), style = MaterialTheme.typography.bodyLarge)
                        Text(kitPurpose(k), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(onClick = { vm.installKit(k) }, Modifier.testTag(kitTag(k)), enabled = vm.busy == null) { Text("Create") }
                }
            }
        }
    }
}

/** The test tag of a request's row, by its sender. */
internal fun requestTag(sender: Long) = "request-$sender"

@Composable
private fun RequestRow(vm: AppViewModel, r: Request) {
    Column(Modifier.fillMaxWidth().testTag(requestTag(r.sender)).padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(vm.nameOf(r.sender), r.sender, 46.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(vm.nameOf(r.sender), style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(8.dp))
                    Text(formatWhen(r.timeMs), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    requestLine(r), style = MaterialTheme.typography.bodyMedium,
                    color = if (r.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(Modifier.padding(start = 60.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val idle = vm.busy == null
            if (r.isInvitation) {
                Button(onClick = { vm.accept(r) }, enabled = idle) { Text("Join") }
                OutlinedButton(onClick = { vm.decline(r) }, enabled = idle) { Text("Decline") }
            } else {
                Button(onClick = { vm.accept(r) }, enabled = idle && r.error == null) { Text("Add contact") }
                OutlinedButton(onClick = { vm.dismiss(r) }, enabled = idle) { Text("Ignore") }
            }
            if (vm.contacts.none { it.accId == r.sender }) {
                TextButton(onClick = { vm.blockSender(r) }, enabled = idle) { Text("Block") }
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 76.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

/** What a request or invitation says, in a line. */
internal fun requestLine(r: Request): String = when {
    r.error != null -> "Could not be read: ${r.error}"
    r.isInvitation -> "Invites you to a ${r.roomNoun}" + if (r.text.isNotBlank()) ": “${r.text}”" else ""
    r.text.isBlank() -> "Wants to be your contact"
    else -> "Wants to be your contact: “${r.text}”"
}

/** The chat list's last line for room [r]: its last message [m] ([nameOf] its author in a group). */
internal fun chatPreview(r: RoomInfo, m: ChatMessage?, nameOf: (Long) -> String): String = when {
    r.gone -> "This chat was deleted, or you are no longer in it"
    m == null -> if (r.kind == "group") "${r.members.size} members" else "No messages yet"
    m.state == MsgState.DELETED -> "Deleted message"
    m.state == MsgState.UNREADABLE -> "Unreadable message"
    m.kind == RoomCrypto.KIND_DOC -> "A new version of the document"
    else -> (if (r.kind == "group" && !m.outgoing) nameOf(m.author) + ": " else "") +
        (if (m.state == MsgState.FAILED) "Not sent: " else "") + m.text
}

@Composable
internal fun ChatRowView(vm: AppViewModel, c: ChatRow) {
    val chat = LocalChatColors.current
    val r = c.room
    Row(
        Modifier.fillMaxWidth()
            .clickable { vm.open(if (r.kind == "doc") Route.Doc(r.owner, r.room) else Route.Room(r.owner, r.room)) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoomAvatar(vm, r, c.title, 52.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    c.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    formatWhen(c.activityMs), style = MaterialTheme.typography.labelMedium,
                    color = if (c.unread > 0) chat.unread else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (c.unread > 0) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val last = c.last
                if (last != null && last.outgoing && !r.gone) {
                    StateIcon(last.state, Modifier.size(16.dp))
                    Spacer(Modifier.width(3.dp))
                }
                Text(
                    chatPreview(r, last, vm::nameOf),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontStyle = if (r.gone || last?.state == MsgState.DELETED) FontStyle.Italic else FontStyle.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (c.unread > 0) {
                    Spacer(Modifier.width(8.dp))
                    Badge(containerColor = chat.unread, contentColor = MaterialTheme.colorScheme.onSecondary,
                        modifier = Modifier.widthIn(min = 22.dp).height(22.dp)) {
                        Text("${c.unread}", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

/** A direct chat shows the other account; a group or a document, its icon. */
@Composable
internal fun RoomAvatar(vm: AppViewModel, r: RoomInfo, title: String, size: androidx.compose.ui.unit.Dp) {
    val peer = if (r.kind == "direct") r.members.map { it.acc }.firstOrNull { it != vm.accId } else null
    when {
        peer != null -> Avatar(title, peer, size)
        r.kind == "doc" -> IconDisc(AppIcons.Doc, avatarColor(r.room), size)
        else -> IconDisc(AppIcons.Group, avatarColor(r.room), size)
    }
}

/** The state of a sent message: a clock while it goes to the node, one tick in the pool (the
 *  others' apps read it there), two ticks once in a block. */
@Composable
fun StateIcon(state: MsgState, modifier: Modifier = Modifier) {
    val chat = LocalChatColors.current
    when (state) {
        MsgState.SENDING -> Icon(AppIcons.Schedule, "Sending", tint = chat.meta, modifier = modifier)
        MsgState.POOLED -> Icon(AppIcons.Done, "Waiting for a block", tint = chat.meta, modifier = modifier)
        MsgState.SENT -> Icon(AppIcons.DoneAll, "In a block", tint = chat.tick, modifier = modifier)
        MsgState.FAILED -> Icon(Icons.Filled.Warning, "Not sent", tint = MaterialTheme.colorScheme.error, modifier = modifier)
        else -> {}
    }
}

// new chat ---------------------------------------------------------------------------------------

/** Accounts for a new room: the [picked] contacts and those typed in [typed] (numbers or keys,
 *  separated by commas, spaces or new lines). */
internal fun roomRefs(picked: Collection<Long>, typed: String): List<String> =
    (picked.map { it.toString() } + typed.split(',', ' ', '\n', ';').map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() })
        .distinct()

/**
 * A new chat: direct (one account: a contact, or a number or key with a name for it) or a group
 * (a name, contacts and other accounts). Each one with an inbox gets an invitation with the note.
 * Starting chats needs the rooms table: without it, the dialog offers to create it.
 */
@Composable
private fun NewChatDialog(vm: AppViewModel, close: () -> Unit) {
    var group by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(setOf<Long>()) }
    var note by remember { mutableStateOf("") }
    if (!vm.has(Kit.ROOMS)) {
        AlertDialog(
            onDismissRequest = close,
            icon = { IconDisc(AppIcons.Chat, MaterialTheme.colorScheme.primary) },
            title = { Text("New chat") },
            text = {
                Text(
                    "The chats you start live in your rooms table, which pays storage rent. Create it first; " +
                        "to write, you also need your posts table.",
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.installKit(Kit.ROOMS); close() }, enabled = vm.busy == null && vm.kits != null) {
                    Text("Create rooms table")
                }
            },
            dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        )
        return
    }
    val refs = if (group) roomRefs(picked, ref) else roomRefs(emptyList(), ref).take(1)
    AlertDialog(
        onDismissRequest = close,
        icon = { IconDisc(if (group) AppIcons.Group else AppIcons.Chat, MaterialTheme.colorScheme.primary) },
        title = { Text(if (group) "New group" else "New chat") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !group, onClick = { group = false }, label = { Text("Direct") })
                    FilterChip(selected = group, onClick = { group = true }, label = { Text("Group") })
                }
                OutlinedTextField(
                    name, { name = it.take(100) }, label = { Text(if (group) "Group name" else "Their name (for you)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                if (vm.contacts.isNotEmpty()) {
                    Text(if (group) "Members" else "A contact", style = MaterialTheme.typography.labelLarge)
                    ContactPicker(
                        vm.contacts, if (group) picked else setOfNotNull(ref.toLongOrNull()),
                        onToggle = { acc ->
                            if (group) {
                                picked = if (acc in picked) picked - acc else picked + acc
                            } else {
                                ref = acc.toString()
                                name = vm.contacts.firstOrNull { it.accId == acc }?.name ?: name
                            }
                        },
                    )
                }
                OutlinedTextField(
                    ref, { ref = it }, singleLine = !group,
                    label = { Text(if (group) "Other accounts (numbers or keys)" else "Account number or public key") },
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
                OutlinedTextField(
                    note, { note = it.take(500) }, label = { Text("Note with the invitation (optional)") },
                    modifier = Modifier.fillMaxWidth(), maxLines = 3,
                )
                Text(
                    "Messages are encrypted for the members' keys. Each writes in their own posts table; " +
                        "the chat lives in your rooms table.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { vm.newRoom(if (group) "group" else "direct", name, refs, note); close() },
                enabled = refs.isNotEmpty() && vm.busy == null && (!group || name.isNotBlank() || refs.size > 1),
            ) { Text(if (group) "Create group" else "Chat") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

/** Contacts to tick: [selected] are ticked; tapping one calls [onToggle]. */
@Composable
internal fun ContactPicker(contacts: List<Contact>, selected: Set<Long>, onToggle: (Long) -> Unit) {
    Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
        contacts.sortedBy { it.name.lowercase() }.forEach { c ->
            Row(
                Modifier.fillMaxWidth().clickable { onToggle(c.accId) }.padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = c.accId in selected, onCheckedChange = { onToggle(c.accId) })
                Avatar(c.name, c.accId, 28.dp)
                Spacer(Modifier.width(10.dp))
                Text(c.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("#${c.accId}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// contacts (on the Account tab) ------------------------------------------------------------------

@Composable
internal fun ContactRow(vm: AppViewModel, c: Contact) {
    var menu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    val chatWith = { vm.newRoom("direct", c.name, listOf(c.accId.toString())) }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = chatWith).padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(c.name, c.accId, 46.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                when (c.allowed) {
                    true -> { Spacer(Modifier.width(8.dp)); Pill("allowed", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer) }
                    false -> { Spacer(Modifier.width(8.dp)); Pill("blocked", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer) }
                    null -> {}
                }
            }
            Text(
                "#${c.accId} · ${short(c.pub)}", fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val about = vm.profiles[c.accId]?.optString("about")?.takeIf { it.isNotBlank() } ?: c.notes
            if (about.isNotEmpty()) {
                Text(
                    about.lineSequence().first(), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Message") }, leadingIcon = { Icon(AppIcons.Chat, null) },
                    enabled = vm.has(Kit.ROOMS) || vm.chats().any { it.room.kind == "direct" && c.accId in it.room.members.map { m -> m.acc } },
                    onClick = { menu = false; chatWith() })
                DropdownMenuItem(text = { Text("Name and notes") }, leadingIcon = { Icon(Icons.Filled.Edit, null) },
                    onClick = { menu = false; editing = true })
                if (vm.hasInbox == true) {
                    DropdownMenuItem(text = { Text("Allow to write to me") }, leadingIcon = { Icon(Icons.Filled.Check, null) },
                        onClick = { menu = false; vm.setAllowed(c, true) })
                    DropdownMenuItem(text = { Text("Block") }, leadingIcon = { Icon(AppIcons.Block, null) },
                        onClick = { menu = false; vm.setAllowed(c, false) })
                    if (c.allowed != null) {
                        DropdownMenuItem(text = { Text("Neither allow nor block") }, onClick = { menu = false; vm.setAllowed(c, null) })
                    }
                }
                DropdownMenuItem(text = { Text("Remove") }, onClick = { menu = false; vm.removeContact(c) })
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 76.dp), color = MaterialTheme.colorScheme.outlineVariant)
    if (editing) ContactDetailsDialog(vm, c) { editing = false }
}

/** A contact's name and notes, kept encrypted on the chain. */
@Composable
fun ContactDetailsDialog(vm: AppViewModel, c: Contact, close: () -> Unit) =
    EditDetailsDialog(
        "Account #${c.accId}", c.name, c.notes, "Only you can read them, on this phone and on the chain.",
        onSave = { name, notes -> vm.editContact(c, name, notes) }, close = close,
    )

@Composable
internal fun AddContactDialog(vm: AppViewModel, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = close,
        icon = { IconDisc(Icons.Filled.Person, MaterialTheme.colorScheme.primary) },
        title = { Text("New contact") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    ref, { ref = it.trim() }, label = { Text("Account number or public key") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.addContact(name, ref); close() }, enabled = ref.isNotEmpty()) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

// shared -----------------------------------------------------------------------------------------

/** Offer the faucet unless nodes were found and none of them runs one: offline, the app cannot tell,
 *  and the network may well have one (pressing the button then searches again). */
internal fun showFaucetButton(faucetAvailable: Boolean, nodesFound: Boolean): Boolean = faucetAvailable || !nodesFound

enum class StatusKind { UP, SEARCHING, DOWN }

@Composable
fun StatusDot(kind: StatusKind, modifier: Modifier = Modifier) {
    val color = when (kind) {
        StatusKind.UP -> androidx.compose.ui.graphics.Color(0xFF3DDC97)
        StatusKind.SEARCHING -> androidx.compose.ui.graphics.Color(0xFFF2B53C)
        StatusKind.DOWN -> androidx.compose.ui.graphics.Color(0xFFFF6B5E)
    }
    Surface(shape = CircleShape, color = color, modifier = modifier.size(8.dp)) {}
}

@Composable
fun FaucetButton(vm: AppViewModel, modifier: Modifier = Modifier) {
    Button(onClick = vm::requestFaucet, enabled = vm.busy == null, modifier = modifier) {
        Icon(AppIcons.Drop, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Get credits from the faucet")
    }
}

/** The test tag of the button that creates table [k] (one shows at a time: a tab's). */
internal fun kitTag(k: Kit) = "create-kit-${k.table}"

/** A table that exists: its name, what it is for, and a tick. */
@Composable
internal fun KitRow(vm: AppViewModel, k: Kit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(kitLabel(k), style = MaterialTheme.typography.bodyLarge)
            Text(kitPurpose(k), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        when {
            vm.kits == null -> Text("…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            vm.has(k) -> Icon(Icons.Filled.CheckCircle, "Created", tint = LocalChatColors.current.tick)
            else -> FilledTonalButton(onClick = { vm.installKit(k) }, Modifier.testTag(kitTag(k)), enabled = vm.busy == null) { Text("Create") }
        }
    }
}
