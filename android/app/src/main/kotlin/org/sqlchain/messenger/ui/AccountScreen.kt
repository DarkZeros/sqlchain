package org.sqlchain.messenger.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.sqlchain.messenger.AppViewModel

/** Who you are on the chain: your address, your credits, your inbox, and your key. */
@Composable
fun AccountTab(vm: AppViewModel) {
    val clipboard = LocalClipboardManager.current
    var showQr by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    val acc = vm.account
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // profile -------------------------------------------------------------------------------
        Column(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val id = acc?.optLong("id")
            Avatar(if (id != null) "Account #$id" else "Me", id ?: 0, 96.dp)
            Spacer(Modifier.height(12.dp))
            Text(if (id != null) "Account #$id" else "Not activated yet", style = MaterialTheme.typography.headlineSmall)
            Text(vm.networkLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                Text("Balance", style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.85f))
                if (acc == null) {
                    Text("0 credits", style = MaterialTheme.typography.headlineMedium, color = Color.White)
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
                    Text(
                        formatCredits(acc.optLong("spendable")) + " credits",
                        style = MaterialTheme.typography.headlineMedium, color = Color.White,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Storage rent: ${formatCredits(acc.optLong("rent_per_block"))} per block",
                        style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.85f),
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
                    SettingRow(
                        AppIcons.Chat, "Anyone can write to me",
                        if (vm.inboxOpen) "Except accounts you block" else "Only contacts you allow",
                    ) { Switch(checked = vm.inboxOpen, onCheckedChange = vm::changeInboxOpen, enabled = vm.busy == null) }
                    SettingRow(
                        Icons.Filled.Delete, "Delete from the chain after download",
                        "Stops the storage rent; costs one transaction",
                    ) { Switch(checked = vm.deleteAfterFetch, onCheckedChange = vm::changeDeleteAfterFetch) }
                }
            }
            SectionTitle("Send credits")
            SendCredits(vm)
        }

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
private fun SettingRow(
    icon: ImageVector, title: String, subtitle: String?, onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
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
