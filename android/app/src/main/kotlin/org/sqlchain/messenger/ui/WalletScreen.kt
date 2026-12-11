package org.sqlchain.messenger.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.sqlchain.messenger.AppViewModel

/** The account's credits: what it has, what its storage costs, sending and receiving. */
@Composable
fun WalletTab(vm: AppViewModel) {
    val clipboard = LocalClipboardManager.current
    var showQr by remember { mutableStateOf(false) }
    val acc = vm.account
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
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
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Teal),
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
                        "${formatCredits(rent.perBlock)} per block for ${formatBytes(acc.optLong("storage_bytes"))} stored " +
                            "in your tables, until the credits run out: then the account and its data are deleted.",
                        style = MaterialTheme.typography.bodySmall, color = soft,
                    )
                }
            }
        }
        if (acc != null && vm.faucetAvailable) {
            FaucetButton(vm, Modifier.padding(horizontal = 16.dp))
        }

        if (acc != null) {
            SectionTitle("Send credits")
            SendCredits(vm)
        }

        SectionTitle("Receive")
        Text(
            "Credits are sent to your address (your public key). Sending to a new address creates its account.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Text(
            vm.address, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            FilledTonalButton(onClick = { clipboard.setText(AnnotatedString(vm.address)); vm.notice = "Address copied" }) {
                Icon(AppIcons.Copy, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Copy address")
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = { showQr = !showQr }) {
                Icon(AppIcons.Qr, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(if (showQr) "Hide QR code" else "QR code")
            }
        }
        if (showQr) {
            Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val qr = remember(vm.address) { qrCode(vm.address) }
                Image(qr, "QR code of your address", Modifier.size(240.dp))
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun CardFigure(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.85f))
        Text(value, style = MaterialTheme.typography.titleMedium, color = Color.White)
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
}
