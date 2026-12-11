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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sqlchain.core.Network
import org.sqlchain.core.NodeInfo
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.checkIntervalLabel

/** The network screen, opened from the connection line or icon at the top of the home screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkScreen(vm: AppViewModel, snackbar: androidx.compose.material3.SnackbarHostState) {
    val chat = LocalChatColors.current
    androidx.compose.material3.Scaffold(
        topBar = {
            androidx.compose.material3.TopAppBar(
                title = { Text("Network") },
                navigationIcon = {
                    androidx.compose.material3.IconButton(onClick = { vm.back() }) {
                        Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                    containerColor = chat.bar, titleContentColor = chat.onBar, navigationIconContentColor = chat.onBar,
                ),
            )
        },
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbar) },
    ) { pad -> Column(Modifier.padding(pad)) { NetworkTab(vm) } }
}

/**
 * Which network the app is on (main, test, or a node at an address the person enters), the node
 * it uses, and the other nodes of the network it found, with how fast they answer.
 */
@Composable
fun NetworkTab(vm: AppViewModel) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SectionTitle("Which network")
        NetworkPicker(vm, Modifier.padding(horizontal = 16.dp))
        SectionTitle("Connection")
        ConnectionCard(vm)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) {
            SectionTitle("Nodes found", Modifier.weight(1f))
            if (vm.searching) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
            } else {
                TextButton(onClick = { vm.findNodes() }) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Search")
                }
            }
        }
        if (vm.nodes.isEmpty()) {
            Text(
                if (vm.searching) "Asking the network for its nodes…" else "No nodes yet.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
        }
        vm.nodes.forEach { n -> NodeRow(n, current = n.url == vm.nodeUrl) { vm.useNode(n.url) } }
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Filled.Info, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                "The app starts from ${Network.SEED_HOST}, learns the other nodes from it, and moves to another " +
                    "node when the one it uses stops answering.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NetworkPicker(vm: AppViewModel, modifier: Modifier = Modifier) {
    val choices = listOf("main" to "Main", "test" to "Test", "custom" to "Custom")
    var custom by remember(vm.customAddress) { mutableStateOf(vm.customAddress) }
    var showCustom by remember(vm.networkId) { mutableStateOf(vm.networkId == "custom") }
    Column(modifier) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            choices.forEachIndexed { i, (id, label) ->
                SegmentedButton(
                    selected = if (showCustom) id == "custom" else id == vm.networkId,
                    onClick = { if (id == "custom") showCustom = true else { showCustom = false; vm.selectNetwork(id) } },
                    shape = SegmentedButtonDefaults.itemShape(i, choices.size),
                ) { Text(label) }
            }
        }
        if (showCustom) {
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                custom, { custom = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text("Node address") },
                placeholder = { Text("192.168.1.20 or node.example.org:2010") },
                supportingText = { Text("An IP address or host name; the port is ${Network.MAIN.port} unless you give one.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { if (custom.isNotEmpty()) vm.selectNetwork("custom", custom) }),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            )
            Button(
                onClick = { vm.selectNetwork("custom", custom) }, enabled = custom.isNotEmpty(),
                modifier = Modifier.align(Alignment.End),
            ) { Text("Connect") }
        } else {
            Spacer(Modifier.height(8.dp))
            Text(
                when (vm.networkId) {
                    "main" -> "The SQLChain network: accounts and messages here are meant to last."
                    else -> "For trying things out: credits from its faucet, and the chain may be reset."
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ConnectionCard(vm: AppViewModel) {
    val st = vm.status
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(
                    when {
                        vm.connectionError != null -> StatusKind.DOWN
                        st == null -> StatusKind.SEARCHING
                        else -> StatusKind.UP
                    },
                    Modifier.size(10.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    when {
                        vm.connectionError != null -> "Not connected"
                        st == null -> if (vm.searching) "Looking for nodes…" else "Connecting…"
                        else -> "Connected to the ${vm.networkLabel.lowercase()}"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            vm.connectionError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (vm.nodeUrl.isNotEmpty()) Detail("Node", vm.nodeUrl, mono = true)
            if (st != null) {
                Detail("Block", formatCount(st.optLong("height")) + (vm.latencyMs?.let { " · answers in $it ms" } ?: ""))
                Detail("Peers", "${st.optInt("peers")} nodes")
                Detail("Updates", if (vm.live) "as they happen: the node tells the app"
                    else checkIntervalLabel(vm.checkEveryMs).lowercase() + ": the app asks the node")
                Detail("Chain", short(st.optString("chain_id"), 8), mono = true)
                Detail("Faucet", if (st.has("faucet")) "this node gives ${formatCredits(st.getJSONObject("faucet").optLong("amount"))} to new accounts"
                    else if (vm.nodes.any { it.faucet }) "on another node of this network" else "none found")
            }
        }
    }
}

@Composable
private fun Detail(label: String, value: String, mono: Boolean = false) {
    Row {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(64.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = if (mono) FontFamily.Monospace else null,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun NodeRow(n: NodeInfo, current: Boolean, use: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = use).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconDisc(AppIcons.Hub, if (current) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline, 36.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(n.url.removePrefix("http://").removePrefix("https://"), style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "block ${formatCount(n.height)} · ${n.latencyMs} ms · ${n.peers} peers" + if (n.faucet) " · faucet" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (current) Icon(Icons.Filled.CheckCircle, "In use", tint = MaterialTheme.colorScheme.secondary)
    }
    HorizontalDivider(Modifier.padding(start = 70.dp), color = MaterialTheme.colorScheme.outlineVariant)
}
