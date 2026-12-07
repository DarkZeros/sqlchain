package org.sqlchain.messenger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.sqlchain.core.MessageV1
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.ChatMessage
import org.sqlchain.messenger.MsgState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(vm: AppViewModel, peer: Long, snackbar: SnackbarHostState) {
    val msgs = vm.messagesWith(peer)
    val list = rememberLazyListState()
    var draft by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(msgs.size) { if (msgs.isNotEmpty()) list.animateScrollToItem(msgs.size - 1) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(vm.titleOf(peer))
                        Text("account #$peer", style = MaterialTheme.typography.labelSmall)
                    }
                },
                navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { vm.refresh(fetch = true) }) { Icon(Icons.Filled.Refresh, "Check for messages") }
                    IconButton(onClick = { deleting = true }) { Icon(Icons.Filled.Delete, "Delete the conversation") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp),
                state = list,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(msgs, key = { it.localId }) { Bubble(it) }
            }
            val bytes = draft.toByteArray().size
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    draft, { draft = it }, modifier = Modifier.weight(1f), maxLines = 5,
                    placeholder = { Text("Message") },
                    supportingText = if (bytes > MessageV1.MAX_CONTENT * 3 / 4) {
                        { Text("$bytes / ${MessageV1.MAX_CONTENT} bytes") }
                    } else null,
                    isError = bytes > MessageV1.MAX_CONTENT,
                )
                IconButton(
                    onClick = { vm.send(peer, draft); draft = "" },
                    enabled = draft.isNotBlank() && bytes <= MessageV1.MAX_CONTENT && vm.account != null,
                ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
        }
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete this conversation?") },
            text = { Text("Only from this phone. Messages already downloaded are no longer on the chain.") },
            confirmButton = { TextButton(onClick = { deleting = false; vm.deleteConversation(peer) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Bubble(m: ChatMessage) {
    val mine = m.outgoing
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = when {
                m.state == MsgState.UNREADABLE || m.state == MsgState.FAILED -> MaterialTheme.colorScheme.errorContainer
                mine -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Column(Modifier.padding(10.dp)) {
                if (m.state == MsgState.UNREADABLE) {
                    Text("⚠ This message cannot be shown: ${m.error ?: "unknown problem"}")
                } else {
                    Text(m.text)
                }
                val state = when (m.state) {
                    MsgState.SENDING -> "sending…"
                    MsgState.SENT -> m.height?.let { "in block $it" } ?: "sent"
                    MsgState.FAILED -> "not sent: ${m.error ?: "error"}"
                    MsgState.RECEIVED, MsgState.UNREADABLE -> m.height?.let { "block $it" } ?: ""
                }
                Text(
                    formatTime(m.timeMs) + if (state.isEmpty()) "" else " · $state",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}
