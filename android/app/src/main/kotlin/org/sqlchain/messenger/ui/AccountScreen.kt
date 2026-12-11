package org.sqlchain.messenger.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sqlchain.core.Kit
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.CHECK_INTERVALS
import org.sqlchain.messenger.DEFAULT_CHECK_EVERY_MS
import org.sqlchain.messenger.DEFAULT_DELETE_AFTER_MS
import org.sqlchain.messenger.DELETE_AT_PER_SENDER
import org.sqlchain.messenger.DELETE_DELAYS
import org.sqlchain.messenger.checkIntervalLabel
import org.sqlchain.messenger.deleteDelayLabel

/**
 * Who you are on the chain: your account, its tables, your inbox and notifications, your contacts
 * and your key. Credits are on the Wallet tab; the network opens from the top bar.
 */
@Composable
fun AccountTab(vm: AppViewModel) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var showQr by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var choosingDelay by remember { mutableStateOf(false) }
    var choosingCheck by remember { mutableStateOf(false) }
    val acc = vm.account
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // identity ------------------------------------------------------------------------------
        Column(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val id = vm.accId
            val name = vm.profile.name
            Avatar(name.ifEmpty { if (id != null) "Account #$id" else "Me" }, id ?: 0, 96.dp)
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.clickable { editing = true }.padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(name.ifEmpty { if (id != null) "Account #$id" else "Not activated yet" }, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.width(8.dp))
                Icon(Icons.Filled.Edit, "Edit your name and notes", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                listOfNotNull(if (name.isNotEmpty() && id != null) "Account #$id" else null, vm.networkLabel).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (vm.profile.notes.isNotEmpty()) {
                Text(
                    vm.profile.notes, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 6.dp).clickable { editing = true },
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = {
                    clipboard.setText(AnnotatedString(id?.toString() ?: vm.address))
                    vm.notice = if (id != null) "Account number copied" else "Address copied"
                }) {
                    Icon(AppIcons.Copy, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                    Text(if (id != null) "Copy #$id" else "Copy address")
                }
                FilledTonalButton(onClick = { showQr = true }) {
                    Icon(AppIcons.Qr, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("QR code")
                }
            }
        }

        if (acc == null) {
            Text(
                "Your account exists once it receives credits: see Wallet.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
        } else {
            // tables -----------------------------------------------------------------------------
            SectionTitle("Your tables")
            Text(
                "Each is a table in your account and pays storage rent from your credits: create only those you need.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Kit.entries.forEach { KitRow(vm, it) }

            if (vm.has(Kit.INBOX)) {
                SectionTitle("Inbox")
                SwitchRow(
                    AppIcons.Inbox, "Anyone can send me requests",
                    if (vm.inboxOpen) "Except accounts you block" else "Only contacts you allow",
                    vm.inboxOpen, vm::changeInboxOpen, enabled = vm.busy == null,
                )
                SettingRow(
                    Icons.Filled.Delete, "Delete downloaded requests from the chain",
                    deleteDelayLabel(vm.deleteAfterMs) +
                        if (vm.deleteAfterMs == 0L) "" else ". Until then your recovery words bring them back on another phone.",
                    onClick = { choosingDelay = true },
                )
            }

            SectionTitle("Updates")
            SettingRow(
                Icons.Filled.Refresh, "Check for new messages",
                (if (vm.live) "As they come, told by your node" else checkIntervalLabel(vm.checkEveryMs)) +
                    "; reading chats is a paid query when something changed",
                onClick = { choosingCheck = true },
            )
            // Android may not allow them (its permission, or its settings): there, they are allowed.
            val blocked = vm.notificationsOn && !vm.notificationsAllowed
            SwitchRow(
                Icons.Filled.Notifications, "Notifications",
                when {
                    !vm.notificationsOn -> "Off: new messages show when you open the app"
                    blocked -> "Android does not show them: tap to allow them"
                    else -> "New messages and requests, also when the app is closed: it stays connected to your node"
                },
                vm.notificationsOn, vm::changeNotifications,
                onClick = if (!blocked) null else {
                    {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        )
                    }
                },
            )

            // contacts ---------------------------------------------------------------------------
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) {
                SectionTitle(
                    if (vm.contacts.isEmpty()) "Contacts" else "${vm.contacts.size} contact" + if (vm.contacts.size == 1) "" else "s",
                    Modifier.weight(1f),
                )
                TextButton(onClick = { adding = true }) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add")
                }
            }
            if (vm.contacts.isEmpty()) {
                Text(
                    "Add someone with their account number or public key, or accept their request in Chats.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
            vm.contacts.sortedBy { it.name.lowercase() }.forEach { c -> ContactRow(vm, c) }
        }

        SectionTitle("Contacts and notes on the chain")
        SettingRow(
            AppIcons.Hub,
            when {
                vm.vaultSyncing -> "Reading from the chain…"
                vm.vaultWaiting > 0 && acc != null ->
                    "${vm.vaultWaiting} change" + (if (vm.vaultWaiting == 1) "" else "s") + " to store on the chain"
                else -> "Kept on the chain, encrypted"
            },
            when {
                acc == null -> "Stored once your account exists. Only your key can read them."
                vm.vaultError != null -> "Not stored: ${vm.vaultError}. Tap to try again."
                !vm.vaultLoaded -> "Only your key can read them. Tap to read them now."
                else -> "Your contacts, your name and notes: your recovery words bring them back on another phone."
            },
            onClick = if (acc != null) vm::syncVaultNow else null,
        )

        SectionTitle("Security")
        SettingRow(AppIcons.Key, "Recovery words", "Your key: the only way to restore this account", onClick = vm::showBackup)
        SettingRow(Icons.Filled.Lock, "Forget this key", "Delete the key, contacts and messages from this phone",
            onClick = { forget = true })
        Text(
            vm.address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(24.dp),
        )
    }
    if (showQr) {
        AlertDialog(
            onDismissRequest = { showQr = false },
            title = { Text("Your public key") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val qr = remember(vm.address) { qrCode(vm.address) }
                    Image(qr, "QR code of your public key", Modifier.size(240.dp))
                    Spacer(Modifier.height(8.dp))
                    Text(vm.address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                }
            },
            confirmButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(vm.address)); showQr = false }) { Text("Copy") } },
            dismissButton = { TextButton(onClick = { showQr = false }) { Text("Close") } },
        )
    }
    if (adding) AddContactDialog(vm) { adding = false }
    if (choosingCheck) {
        ChoiceDialog(
            "Check for new messages",
            "How often the app asks its node for the latest block and the pool: free. When a chat or your inbox " +
                "changed, it reads it (a paid query), and every 5 minutes anyway. A node that tells the app of " +
                "changes as they come is asked once a minute at most.",
            CHECK_INTERVALS, vm.checkEveryMs, { checkIntervalLabel(it) + if (it == DEFAULT_CHECK_EVERY_MS) " (default)" else "" },
            vm::changeCheckEvery,
        ) { choosingCheck = false }
    }
    if (choosingDelay) {
        ChoiceDialog(
            "Delete downloaded requests",
            "Requests and invitations stay in your inbox on the chain, paying storage rent, until the app deletes " +
                "them: one transaction for all those due. It deletes sooner when $DELETE_AT_PER_SENDER of one " +
                "sender are stored, so that the inbox still takes theirs.",
            DELETE_DELAYS, vm.deleteAfterMs, { deleteDelayLabel(it) + if (it == DEFAULT_DELETE_AFTER_MS) " (default)" else "" },
            vm::changeDeleteAfter,
        ) { choosingDelay = false }
    }
    if (editing) {
        EditDetailsDialog(
            "About you (private)", vm.profile.name, vm.profile.notes,
            "Your name here, and notes for yourself. Only your key reads them; what others see is on the Data tab.",
            onSave = vm::editProfile, close = { editing = false },
        )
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

/** One of [options], with radio buttons: choosing closes it. */
@Composable
internal fun <T> ChoiceDialog(title: String, help: String, options: List<T>, selected: T, label: (T) -> String,
                              choose: (T) -> Unit, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = {
            Column {
                Text(help, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                options.forEach { o ->
                    Row(
                        Modifier.fillMaxWidth().clickable { choose(o); close() }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = o == selected, onClick = { choose(o); close() })
                        Text(label(o))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close") } },
    )
}

@Composable
internal fun SettingRow(
    icon: ImageVector, title: String, subtitle: String?, onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else modifier)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(28.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

/** A setting turned on and off: a tap anywhere on the row toggles it, and TalkBack reads the row
 *  as one switch. With [onClick], a tap on the row does that instead; the switch still toggles. */
@Composable
internal fun SwitchRow(
    icon: ImageVector, title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit,
    enabled: Boolean = true, onClick: (() -> Unit)? = null,
) = SettingRow(
    icon, title, subtitle, onClick,
    Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
) { Switch(checked = checked, onCheckedChange = if (onClick == null) null else onChange, enabled = enabled) }
