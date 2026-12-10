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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.Contact
import org.sqlchain.messenger.Conversation
import org.sqlchain.messenger.MsgState
import org.sqlchain.messenger.Route

enum class Tab(val label: String) { CHATS("Chats"), CONTACTS("Contacts"), NETWORK("Network"), ACCOUNT("Account") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    var tab by rememberSaveable { mutableStateOf(Tab.CHATS) }
    var adding by remember { mutableStateOf(false) }
    val chat = LocalChatColors.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(if (tab == Tab.CHATS) "SQLChain" else tab.label)
                        NetworkLine(vm)
                    }
                },
                actions = {
                    vm.account?.let {
                        Pill(
                            formatCredits(vm.available ?: 0), chat.onBar.copy(alpha = 0.16f), chat.onBar,
                            Modifier.padding(end = 4.dp),
                        )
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
                val unread = vm.conversations().sumOf { it.unread }
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t, onClick = { tab = t }, label = { Text(t.label) },
                        icon = {
                            BadgedBox(badge = {
                                if (t == Tab.CHATS && unread > 0) Badge(containerColor = chat.unread) { Text("$unread") }
                                if (t == Tab.NETWORK && vm.connectionError != null) Badge()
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
            if ((tab == Tab.CHATS || tab == Tab.CONTACTS) && vm.account != null) {
                FloatingActionButton(
                    onClick = { adding = true }, containerColor = chat.unread, contentColor = MaterialTheme.colorScheme.onSecondary,
                ) { Icon(if (tab == Tab.CHATS) AppIcons.Chat else Icons.Filled.Add, "New chat") }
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
            if (tab != Tab.NETWORK) vm.connectionError?.let { ConnectionBanner(it) { tab = Tab.NETWORK } }
            when (tab) {
                Tab.CHATS -> ChatsTab(vm) { adding = true }
                Tab.CONTACTS -> ContactsTab(vm) { adding = true }
                Tab.NETWORK -> NetworkTab(vm)
                Tab.ACCOUNT -> AccountTab(vm)
            }
        }
    }
    // From Chats (the FAB there or the empty list), a new contact opens its conversation.
    if (adding) AddContactDialog(vm, openChat = tab == Tab.CHATS) { adding = false }
}

private fun Tab.icon(): ImageVector = when (this) {
    Tab.CHATS -> AppIcons.Chat
    Tab.CONTACTS -> Icons.Filled.Person
    Tab.NETWORK -> AppIcons.Hub
    Tab.ACCOUNT -> Icons.Filled.AccountCircle
}

/** "● Test network · online" under the title, or "… · last connected 25 s ago". */
@Composable
private fun NetworkLine(vm: AppViewModel) {
    val chat = LocalChatColors.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val failed = vm.connectionError != null
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(
            when {
                failed -> StatusKind.DOWN
                isOnline(vm.lastOkMs, false, vm.checkEveryMs, now) -> StatusKind.UP
                else -> StatusKind.SEARCHING
            },
        )
        Spacer(Modifier.width(6.dp))
        Text(
            vm.networkLabel + " · " + connectionLabel(vm.lastOkMs, failed, vm.checkEveryMs, now),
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
private fun ChatsTab(vm: AppViewModel, add: () -> Unit) {
    val convs = vm.conversations()
    if (convs.isEmpty()) {
        when {
            vm.account == null -> EmptyState(
                AppIcons.Wallet, "Activate your account",
                "An account exists once it receives credits. Get some from the network's faucet, or from a friend.",
            ) { if (showFaucetButton(vm.faucetAvailable, nodesFound = vm.nodes.isNotEmpty())) FaucetButton(vm) }
            vm.hasInbox != true -> EmptyState(
                AppIcons.Inbox, "Create your inbox", "Others can write to you once your account has an inbox.",
            ) { Button(onClick = vm::installInbox, enabled = vm.busy == null) { Text("Create my inbox") } }
            else -> EmptyState(
                AppIcons.Chat, "No messages yet", "Start a conversation with an account number or a public key.",
            ) { Button(onClick = add) { Text("New chat") } }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(convs, key = { it.peerAcc }) { c -> ConversationRow(vm, c) }
    }
}

@Composable
private fun ConversationRow(vm: AppViewModel, c: Conversation) {
    val chat = LocalChatColors.current
    Row(
        Modifier.fillMaxWidth().clickable { vm.open(Route.Chat(c.peerAcc)) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(c.title, c.peerAcc, 52.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    c.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    formatWhen(c.last.timeMs), style = MaterialTheme.typography.labelMedium,
                    color = if (c.unread > 0) chat.unread else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (c.unread > 0) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (c.last.outgoing) {
                    StateIcon(c.last.state, Modifier.size(16.dp))
                    Spacer(Modifier.width(3.dp))
                }
                Text(
                    when (c.last.state) {
                        MsgState.UNREADABLE -> "Unreadable message"
                        MsgState.FAILED -> "Not sent: " + c.last.text
                        else -> c.last.text
                    },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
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

/** The state of a sent message: a clock while it goes to the node, one tick in the pool (the
 *  recipient's app reads it there), two ticks once in a block. */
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

// contacts ---------------------------------------------------------------------------------------

@Composable
private fun ContactsTab(vm: AppViewModel, add: () -> Unit) {
    if (vm.contacts.isEmpty()) {
        EmptyState(
            Icons.Filled.Person, "No contacts",
            "Add someone with their account number or public key. Your own is in Account.",
        ) { if (vm.account != null) Button(onClick = add) { Text("Add a contact") } }
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { SectionTitle("${vm.contacts.size} contact" + if (vm.contacts.size == 1) "" else "s") }
        items(vm.contacts.sortedBy { it.name.lowercase() }, key = { it.accId }) { c -> ContactRow(vm, c) }
    }
}

@Composable
private fun ContactRow(vm: AppViewModel, c: Contact) {
    var menu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable { vm.open(Route.Chat(c.accId)) }.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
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
            if (c.notes.isNotEmpty()) {
                Text(
                    c.notes.lineSequence().first(), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Message") }, leadingIcon = { Icon(AppIcons.Chat, null) },
                    onClick = { menu = false; vm.open(Route.Chat(c.accId)) })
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
private fun AddContactDialog(vm: AppViewModel, openChat: Boolean, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = close,
        icon = { IconDisc(Icons.Filled.Person, MaterialTheme.colorScheme.primary) },
        title = { Text(if (openChat) "New chat" else "New contact") },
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
            TextButton(onClick = { vm.addContact(name, ref, openChat); close() }, enabled = ref.isNotEmpty()) {
                Text(if (openChat) "Chat" else "Add")
            }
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
