package org.sqlchain.messenger.ui

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.SnackbarHost
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.Contact
import org.sqlchain.messenger.MsgState
import org.sqlchain.messenger.Route

private enum class Tab(val label: String) { CHATS("Chats"), CONTACTS("Contacts"), ACCOUNT("Account") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: AppViewModel, snackbar: SnackbarHostState) {
    var tab by rememberSaveable { mutableStateOf(if (vm.account == null) Tab.ACCOUNT else Tab.CHATS) }
    var adding by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tab.label) },
                actions = {
                    vm.account?.let { Text(formatCredits(it.optLong("spendable")) + " cr", style = MaterialTheme.typography.labelLarge) }
                    IconButton(onClick = { vm.refresh(fetch = true) }) { Icon(Icons.Filled.Refresh, "Refresh") }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t, onClick = { tab = t }, label = { Text(t.label) },
                        icon = {
                            Icon(
                                when (t) {
                                    Tab.CHATS -> Icons.Filled.Email
                                    Tab.CONTACTS -> Icons.Filled.Person
                                    Tab.ACCOUNT -> Icons.Filled.AccountCircle
                                },
                                t.label,
                            )
                        },
                    )
                }
            }
        },
        floatingActionButton = {
            if (tab != Tab.ACCOUNT && vm.account != null) {
                FloatingActionButton(onClick = { adding = true }) { Icon(Icons.Filled.Add, "Add a contact") }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            vm.busy?.let {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(it, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 16.dp))
            }
            vm.connectionError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp, 8.dp))
            }
            when (tab) {
                Tab.CHATS -> ChatsTab(vm)
                Tab.CONTACTS -> ContactsTab(vm)
                Tab.ACCOUNT -> AccountTab(vm)
            }
        }
    }
    if (adding) AddContactDialog(vm) { adding = false }
}

@Composable
private fun ChatsTab(vm: AppViewModel) {
    val convs = vm.conversations()
    if (convs.isEmpty()) {
        Empty(
            if (vm.hasInbox != true) "Create your inbox in Account to receive messages."
            else "No messages yet. Add a contact with + to write to someone."
        )
        return
    }
    LazyColumn {
        items(convs, key = { it.peerAcc }) { c ->
            ListItem(
                headlineContent = { Text(c.title) },
                supportingContent = {
                    Text(
                        when (c.last.state) {
                            MsgState.UNREADABLE -> "⚠ unreadable message"
                            else -> (if (c.last.outgoing) "You: " else "") + c.last.text
                        },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
                trailingContent = {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(formatTime(c.last.timeMs), style = MaterialTheme.typography.labelSmall)
                        if (c.unread > 0) Badge { Text("${c.unread}") }
                    }
                },
                modifier = Modifier.clickable { vm.open(Route.Chat(c.peerAcc)) },
            )
            HorizontalDivider()
        }
    }
}

@Composable
private fun ContactsTab(vm: AppViewModel) {
    if (vm.contacts.isEmpty()) {
        Empty("No contacts. Add one with + using their account number or public key.")
        return
    }
    LazyColumn {
        items(vm.contacts, key = { it.accId }) { c -> ContactRow(vm, c) }
    }
}

@Composable
private fun ContactRow(vm: AppViewModel, c: Contact) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(c.name) },
        supportingContent = {
            Text(
                "#${c.accId} · ${short(c.pub)}" + when (c.allowed) {
                    true -> " · allowed"
                    false -> " · blocked"
                    null -> ""
                },
                fontFamily = FontFamily.Monospace,
            )
        },
        trailingContent = {
            Box {
                TextButton(onClick = { menu = true }) { Text("…") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Write") }, onClick = { menu = false; vm.open(Route.Chat(c.accId)) })
                    DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; renaming = true })
                    if (vm.hasInbox == true) {
                        DropdownMenuItem(text = { Text("Allow to write to me") }, onClick = { menu = false; vm.setAllowed(c, true) })
                        DropdownMenuItem(text = { Text("Block") }, onClick = { menu = false; vm.setAllowed(c, false) })
                        if (c.allowed != null) {
                            DropdownMenuItem(text = { Text("Neither allow nor block") }, onClick = { menu = false; vm.setAllowed(c, null) })
                        }
                    }
                    DropdownMenuItem(text = { Text("Remove") }, onClick = { menu = false; vm.removeContact(c) })
                }
            }
        },
        modifier = Modifier.clickable { vm.open(Route.Chat(c.accId)) },
    )
    HorizontalDivider()
    if (renaming) {
        var name by remember { mutableStateOf(c.name) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true) },
            confirmButton = { TextButton(onClick = { vm.renameContact(c, name); renaming = false }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun AddContactDialog(vm: AppViewModel, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Add a contact") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    ref, { ref = it.trim() }, label = { Text("Account number or public key") },
                    singleLine = true, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.addContact(name, ref); close() }, enabled = ref.isNotEmpty()) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

@Composable
private fun AccountTab(vm: AppViewModel) {
    val clipboard = LocalClipboardManager.current
    var url by remember(vm.nodeUrl) { mutableStateOf(vm.nodeUrl) }
    var forget by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Your address", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val qr = remember(vm.address) { qrCode(vm.address) }
                Image(qr, "QR code of your address", Modifier.size(200.dp))
                Spacer(Modifier.height(8.dp))
                Text(vm.address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { clipboard.setText(AnnotatedString(vm.address)) }) { Text("Copy") }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                val acc = vm.account
                if (acc == null) {
                    Text("Not activated", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "An account exists once someone sends credits to your address. Share the QR code " +
                            "or the address with someone who has credits, or use a faucet on test networks.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text("Account #${acc.getLong("id")}", style = MaterialTheme.typography.titleMedium)
                    Text("Credits: ${formatCredits(acc.optLong("credits"))}, spendable now: ${formatCredits(acc.optLong("spendable"))}")
                    Text("Storage rent: ${formatCredits(acc.optLong("rent_per_block"))} per block", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    when (vm.hasInbox) {
                        null -> Text("Checking your inbox…")
                        false -> {
                            Text("You have no inbox yet: others cannot write to you.")
                            Button(onClick = vm::installInbox, enabled = vm.busy == null) { Text("Create my inbox") }
                        }
                        true -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Anyone can write to me")
                                    Text(
                                        if (vm.inboxOpen) "Blocked accounts excepted" else "Only contacts I allow",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Switch(checked = vm.inboxOpen, onCheckedChange = vm::changeInboxOpen, enabled = vm.busy == null)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Delete from the chain after download")
                                    Text("Stops the storage rent; costs one transaction", style = MaterialTheme.typography.bodySmall)
                                }
                                Switch(checked = vm.deleteAfterFetch, onCheckedChange = vm::changeDeleteAfterFetch)
                            }
                        }
                    }
                }
            }
        }

        if (vm.account != null) SendCreditsCard(vm)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Node", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    url, { url = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val st = vm.status
                    Text(
                        if (st == null) "Not connected"
                        else "${st.optString("role")} · block ${st.optLong("open_height")} · chain ${short(st.optString("chain_id"), 4)}",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { vm.setNode(url) }, enabled = url != vm.nodeUrl) { Text("Use") }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::showBackup) { Text("Show recovery words") }
            OutlinedButton(onClick = { forget = true }) { Text("Forget this key") }
        }
        Spacer(Modifier.height(24.dp))
    }
    if (forget) {
        AlertDialog(
            onDismissRequest = { forget = false },
            title = { Text("Forget this key?") },
            text = { Text("The key, contacts and messages are deleted from this phone. Without the recovery words the account is lost.") },
            confirmButton = { TextButton(onClick = { forget = false; vm.forgetKey() }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { forget = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SendCreditsCard(vm: AppViewModel) {
    var to by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("Send credits", style = MaterialTheme.typography.titleMedium)
            Text("This also activates a new account.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                to, { to = it.trim() }, label = { Text("Public key or account number") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    amount, { amount = it.filter(Char::isDigit).take(18) }, label = { Text("Credits") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { vm.transfer(to, amount.toLongOrNull() ?: 0); amount = "" },
                    enabled = to.isNotEmpty() && (amount.toLongOrNull() ?: 0) > 0 && vm.busy == null,
                ) { Text("Send") }
            }
        }
    }
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}
