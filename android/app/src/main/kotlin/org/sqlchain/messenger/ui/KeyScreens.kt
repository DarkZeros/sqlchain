package org.sqlchain.messenger.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.sqlchain.messenger.AppViewModel

/** The app's mark: a speech bubble holding three chained blocks. */
@Composable
fun Logo(size: androidx.compose.ui.unit.Dp, bubble: Color, blocks: Color) {
    Canvas(Modifier.size(size)) {
        val u = this.size.width / 100f
        val p = Path().apply {
            addRoundRect(androidx.compose.ui.geometry.RoundRect(10 * u, 14 * u, 90 * u, 70 * u, CornerRadius(14 * u)))
            moveTo(26 * u, 66 * u); lineTo(22 * u, 88 * u); lineTo(44 * u, 68 * u); close()
        }
        drawPath(p, bubble)
        for (i in 0..2) drawRoundRect(blocks, Offset((24 + i * 20) * u, 34 * u), Size(14 * u, 14 * u), CornerRadius(3 * u))
        drawRect(blocks, Offset(38 * u, 40 * u), Size(6 * u, 2.5f * u))
        drawRect(blocks, Offset(58 * u, 40 * u), Size(6 * u, 2.5f * u))
    }
}

/** The welcome screen's "Custom…" network chip (its label becomes the address). */
internal const val CUSTOM_NETWORK_TAG = "custom-network"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WelcomeScreen(vm: AppViewModel) {
    val cs = MaterialTheme.colorScheme
    var editing by remember { mutableStateOf(false) }
    if (editing) {
        var address by remember { mutableStateOf(vm.customAddress) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("Your own node") },
            text = {
                Column {
                    Text("The address of a node: a host name or IP address, with :port if it is not 2009.",
                        style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(address, { address = it.trim() }, singleLine = true, label = { Text("Node address") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(onClick = { editing = false; vm.selectNetwork("custom", address) }, enabled = address.isNotEmpty()) {
                    Text("Connect")
                }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
        )
    }
    Column(Modifier.fillMaxSize().background(cs.background).verticalScroll(rememberScrollState())) {
        // header ---------------------------------------------------------------------------------
        Box(
            Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(LocalChatColors.current.bar, cs.secondary)))
                .statusBarsPadding().padding(top = 40.dp, bottom = 36.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Logo(96.dp, Color.White, LocalChatColors.current.bar)
                Spacer(Modifier.height(16.dp))
                Text("SQLChain Messenger", style = MaterialTheme.typography.headlineMedium, color = Color.White)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Private messages, kept on a public chain", style = MaterialTheme.typography.bodyLarge,
                    color = Color.White.copy(alpha = 0.9f),
                )
            }
        }
        Column(Modifier.padding(24.dp).navigationBarsPadding()) {
            Text(
                "Your key stays on this phone. Messages are encrypted for their recipient and wait in your " +
                    "account's inbox on the chain until the app downloads them.",
                style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))
            Text("Network", style = MaterialTheme.typography.labelLarge, color = cs.primary)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for ((id, label) in listOf("main" to "Main", "test" to "Test")) {
                    FilterChip(
                        selected = vm.networkId == id, onClick = { vm.selectNetwork(id) }, label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = cs.secondaryContainer),
                    )
                }
                FilterChip(
                    selected = vm.networkId == "custom", onClick = { editing = true },
                    label = { Text(if (vm.networkId == "custom") short(vm.customAddress, 8) else "Custom…") },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = cs.secondaryContainer),
                    modifier = Modifier.testTag(CUSTOM_NETWORK_TAG),
                )
                Spacer(Modifier.weight(1f))
                StatusDot(
                    when {
                        vm.nodes.isNotEmpty() -> StatusKind.UP
                        vm.searching -> StatusKind.SEARCHING
                        else -> StatusKind.DOWN
                    },
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        vm.nodes.isNotEmpty() -> "${vm.nodes.size} node" + (if (vm.nodes.size == 1) "" else "s")
                        vm.searching -> "searching…"
                        else -> "offline"
                    },
                    style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = { vm.newKey(faucet = true) }, modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = cs.primary),
            ) {
                Icon(AppIcons.Drop, null, Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("Create account using faucet", style = MaterialTheme.typography.titleSmall)
            }
            Text(
                "A node of the network sends your new account its first credits, for free.",
                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = { vm.newKey() }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Text("Create a key only")
            }
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = vm::startImport, modifier = Modifier.fillMaxWidth()) { Text("I have recovery words") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyScaffold(title: String, back: (() -> Unit)?, content: @Composable () -> Unit) {
    val chat = LocalChatColors.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (back != null) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = chat.bar, titleContentColor = chat.onBar, navigationIconContentColor = chat.onBar,
                ),
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) { content() }
    }
}

/** Shows the recovery words: once when a key is created (with a confirmation), later from Account. */
@Composable
fun BackupScreen(vm: AppViewModel, mnemonic: String, firstTime: Boolean, faucet: Boolean = false) {
    var confirmed by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    KeyScaffold("Recovery words", back = { vm.back() }) {
        Card(colors = CardDefaults.cardColors(containerColor = cs.errorContainer)) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Filled.Warning, null, tint = cs.error, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    "These words are your account. Anyone who has them can read your messages and spend your " +
                        "credits; without them, a lost phone is a lost account. Write them down in order and keep " +
                        "them offline.",
                    style = MaterialTheme.typography.bodyMedium, color = cs.onErrorContainer,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        val words = mnemonic.split(" ")
        val half = (words.size + 1) / 2
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (col in 0..1) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (i in col * half until minOf(words.size, (col + 1) * half)) {
                        Surface(shape = RoundedCornerShape(10.dp), color = cs.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Text("${i + 1}", style = MaterialTheme.typography.labelLarge, color = cs.primary,
                                    modifier = Modifier.width(26.dp))
                                Text(words[i], fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        if (firstTime) {
            Row(
                Modifier.fillMaxWidth().toggleable(confirmed, role = Role.Checkbox) { confirmed = it },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = confirmed, onCheckedChange = null)
                Spacer(Modifier.width(12.dp))
                Text("I have written them down")
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { vm.useMnemonic(mnemonic, 0, faucet)?.let { vm.notice = it } },
                enabled = confirmed,
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) {
                if (faucet) {
                    Icon(AppIcons.Drop, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text("Continue and get credits")
                } else {
                    Text("Continue")
                }
            }
        } else {
            Button(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("Done") }
        }
    }
}

@Composable
fun ImportScreen(vm: AppViewModel) {
    var words by remember { mutableStateOf("") }
    var index by remember { mutableStateOf("0") }
    var error by remember { mutableStateOf<String?>(null) }
    KeyScaffold("Restore a key", back = { vm.back() }) {
        Text(
            "Enter your recovery words, separated by spaces.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = words, onValueChange = { words = it; error = null },
            label = { Text("Recovery words") }, minLines = 3, modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = index, onValueChange = { index = it.filter(Char::isDigit).take(4); error = null },
            label = { Text("Account number") },
            supportingText = { Text("0 unless you used other accounts of the same words (path m/44'/60'/0'/0/n)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { error = vm.useMnemonic(words, index.toIntOrNull() ?: 0) },
            modifier = Modifier.fillMaxWidth().height(50.dp),
        ) { Text("Restore") }
    }
}
