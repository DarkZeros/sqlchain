package org.sqlchain.messenger.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.CHECK_INTERVALS
import org.sqlchain.messenger.DEFAULT_CHECK_EVERY_MS
import org.sqlchain.messenger.DEFAULT_DELETE_AFTER_MS
import org.sqlchain.messenger.DELETE_AT_PER_SENDER
import org.sqlchain.messenger.DELETE_DELAYS
import org.sqlchain.messenger.checkIntervalLabel
import org.sqlchain.messenger.deleteDelayLabel

/** Who you are on the chain: your address, your credits, your inbox, and your key. */
@Composable
fun AccountTab(vm: AppViewModel) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var showQr by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var choosingDelay by remember { mutableStateOf(false) }
    var choosingCheck by remember { mutableStateOf(false) }
    val acc = vm.account
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // profile -------------------------------------------------------------------------------
        Column(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val id = acc?.optLong("id")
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
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 6.dp).clickable { editing = true },
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { clipboard.setText(AnnotatedString(vm.address)); vm.notice = "Address copied" }) {
                    Icon(AppIcons.Copy, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Copy address")
                }
                FilledTonalButton(onClick = { showQr = true }) {
                    Icon(AppIcons.Qr, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("QR code")
                }
            }
        }

        // credits --------------------------------------------------------------------------------
        // The same teal card in light and dark themes, white text on it.
        Card(
            Modifier.fillMaxWidth().padding(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color.Transparent, contentColor = Color.White),
            shape = RoundedCornerShape(20.dp),
        ) {
            Column(Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(Teal, Mint))).padding(20.dp)) {
                Text("Available", style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.85f))
                if (acc == null) {
                    Text("0 cr", style = MaterialTheme.typography.headlineMedium, color = Color.White)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Your account is created when it first receives credits: from the network's faucet, or from " +
                            "someone who scans your QR code.",
                        style = MaterialTheme.typography.bodyMedium, color = Color.White,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = vm::requestFaucet, enabled = vm.busy == null,
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = Color.White, contentColor = Teal,
                        ),
                    ) {
                        Icon(AppIcons.Drop, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Create account using faucet")
                    }
                } else {
                    val available = vm.available ?: 0
                    val soft = Color.White.copy(alpha = 0.85f)
                    Text(formatCredits(available), style = MaterialTheme.typography.headlineMedium, color = Color.White)
                    Text(
                        "${formatCount(available)} credits" +
                            if (vm.pendingCredits > 0) " · ${formatCredits(vm.pendingCredits)} waiting for a block" else "",
                        style = MaterialTheme.typography.bodySmall, color = soft,
                    )
                    Spacer(Modifier.height(14.dp))
                    val rent = rentOf(available, acc.optLong("rent_per_block"), vm.blockRateMs)
                    Row(Modifier.fillMaxWidth()) {
                        CardFigure(
                            "Storage rent",
                            rent.perDay?.let { "${formatCredits(it)} a day" } ?: "${formatCredits(rent.perBlock)} a block",
                            Modifier.weight(1f),
                        )
                        CardFigure("Lasts", rent.lasts ?: "–", Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${formatCredits(rent.perBlock)} per block for ${formatBytes(acc.optLong("storage_bytes"))} stored, " +
                            "until the credits run out: then the account and its data are deleted.",
                        style = MaterialTheme.typography.bodySmall, color = soft,
                    )
                }
            }
        }

        if (acc != null) {
            SectionTitle("Inbox")
            when (vm.hasInbox) {
                null -> SettingRow(AppIcons.Inbox, "Checking your inbox…", null)
                false -> {
                    SettingRow(AppIcons.Inbox, "No inbox yet", "Others cannot write to you until you create one.")
                    Button(onClick = vm::installInbox, enabled = vm.busy == null, modifier = Modifier.padding(start = 72.dp)) {
                        Text("Create my inbox")
                    }
                }
                true -> {
                    SwitchRow(
                        AppIcons.Chat, "Anyone can write to me",
                        if (vm.inboxOpen) "Except accounts you block" else "Only contacts you allow",
                        vm.inboxOpen, vm::changeInboxOpen, enabled = vm.busy == null,
                    )
                    SettingRow(
                        Icons.Filled.Refresh, "Check for new messages",
                        (if (vm.live) "As they come, told by your node" else checkIntervalLabel(vm.checkEveryMs)) +
                            ", free; then a paid download when there are some",
                        onClick = { choosingCheck = true },
                    )
                    // Android may not allow them (its permission, or its settings): there, they are allowed.
                    val blocked = vm.notificationsOn && !vm.notificationsAllowed
                    SwitchRow(
                        Icons.Filled.Notifications, "Notifications",
                        when {
                            !vm.notificationsOn -> "Off: new messages show when you open the app"
                            blocked -> "Android does not show them: tap to allow them"
                            else -> "New messages, also when the app is closed: it stays connected to your node"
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
                    SettingRow(
                        Icons.Filled.Delete, "Delete downloaded messages from the chain",
                        deleteDelayLabel(vm.deleteAfterMs) +
                            if (vm.deleteAfterMs == 0L) "" else ". Until then your recovery words bring them back on another phone.",
                        onClick = { choosingDelay = true },
                    )
                }
            }
            SectionTitle("Send credits")
            SendCredits(vm)
        }

        SectionTitle("Contacts and notes")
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
            title = { Text("Your address") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val qr = remember(vm.address) { qrCode(vm.address) }
                    Image(qr, "QR code of your address", Modifier.size(240.dp))
                    Spacer(Modifier.height(8.dp))
                    Text(vm.address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                }
            },
            confirmButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(vm.address)); showQr = false }) { Text("Copy") } },
            dismissButton = { TextButton(onClick = { showQr = false }) { Text("Close") } },
        )
    }
    if (choosingCheck) {
        ChoiceDialog(
            "Check for new messages",
            "How often the app asks its node for the latest block, and reads its log for messages to you: free. " +
                "It downloads them when there are some, and every 5 minutes anyway (a paid query). " +
                "Only while the app is open. A node that tells the app of new messages and blocks as they come " +
                "is asked once a minute at most.",
            CHECK_INTERVALS, vm.checkEveryMs, { checkIntervalLabel(it) + if (it == DEFAULT_CHECK_EVERY_MS) " (default)" else "" },
            vm::changeCheckEvery,
        ) { choosingCheck = false }
    }
    if (choosingDelay) {
        ChoiceDialog(
            "Delete downloaded messages",
            "Messages stay in your inbox on the chain, paying storage rent, until the app deletes them: " +
                "one transaction for all those due. It deletes sooner when $DELETE_AT_PER_SENDER messages " +
                "from one sender are stored, so that the inbox still takes theirs.",
            DELETE_DELAYS, vm.deleteAfterMs, { deleteDelayLabel(it) + if (it == DEFAULT_DELETE_AFTER_MS) " (default)" else "" },
            vm::changeDeleteAfter,
        ) { choosingDelay = false }
    }
    if (editing) {
        EditDetailsDialog(
            "About you", vm.profile.name, vm.profile.notes,
            "Your name here, and notes for yourself. Others do not see them.",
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

@Composable
private fun CardFigure(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.85f))
        Text(value, style = MaterialTheme.typography.titleMedium, color = Color.White)
    }
}

/** One of [options], with radio buttons: choosing closes it. */
@Composable
private fun <T> ChoiceDialog(title: String, help: String, options: List<T>, selected: T, label: (T) -> String,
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
private fun SettingRow(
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
private fun SwitchRow(
    icon: ImageVector, title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit,
    enabled: Boolean = true, onClick: (() -> Unit)? = null,
) = SettingRow(
    icon, title, subtitle, onClick,
    Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
) { Switch(checked = checked, onCheckedChange = if (onClick == null) null else onChange, enabled = enabled) }

@Composable
private fun SendCredits(vm: AppViewModel) {
    var to by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            to, { to = it.trim() }, label = { Text("Public key or account number") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            supportingText = { Text("Sending to a new key creates its account.") },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                amount, { amount = it.filter(Char::isDigit).take(18) }, label = { Text("Credits") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
                supportingText = {
                    Text(amount.toLongOrNull()?.let { formatCredits(it) } ?: "${formatCredits(vm.available ?: 0)} available")
                },
            )
            Spacer(Modifier.width(12.dp))
            Button(
                onClick = { vm.transfer(to, amount.toLongOrNull() ?: 0); amount = "" },
                enabled = to.isNotEmpty() && (amount.toLongOrNull() ?: 0) > 0 && vm.busy == null,
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Send")
            }
        }
    }
    HorizontalDivider(Modifier.padding(top = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
}
