package org.sqlchain.messenger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.sqlchain.core.MessageV1
import org.sqlchain.messenger.AppViewModel
import org.sqlchain.messenger.ChatMessage
import org.sqlchain.messenger.MsgState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(vm: AppViewModel, peer: Long, snackbar: SnackbarHostState) {
    val chat = LocalChatColors.current
    val msgs = vm.messagesWith(peer)
    val list = rememberLazyListState()
    var draft by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    val contact = vm.contacts.firstOrNull { it.accId == peer }
    val items = remember(msgs) { chatItems(msgs) }
    // The list is laid out from the bottom, like a messenger: it stays on the newest message when
    // the keyboard opens, and a new message scrolls it back down (item 0 is the newest).
    LaunchedEffect(items.size) { list.animateScrollToItem(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(vm.titleOf(peer), peer, 38.dp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(vm.titleOf(peer), style = MaterialTheme.typography.titleMedium, maxLines = 1)
                            Text("account #$peer · end-to-end encrypted", style = MaterialTheme.typography.labelMedium,
                                color = chat.onBar.copy(alpha = 0.8f), maxLines = 1)
                        }
                    }
                },
                navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (contact != null) {
                            DropdownMenuItem(text = { Text("Name and notes") }, onClick = { menu = false; details = true })
                        }
                        DropdownMenuItem(text = { Text("Check for messages") }, onClick = { menu = false; vm.refresh(fetch = true) })
                        DropdownMenuItem(text = { Text("Delete conversation") }, onClick = { menu = false; deleting = true })
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = chat.bar, titleContentColor = chat.onBar,
                    navigationIconContentColor = chat.onBar, actionIconContentColor = chat.onBar,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().wallpaper(chat.wallpaper, chat.doodle).navigationBarsPadding().imePadding(),
        ) {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = list,
                reverseLayout = true,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.Bottom),
            ) {
                items(items.size, key = { items[it].key }) {
                    when (val r = items[it]) {
                        is ChatItem.Message -> Bubble(r.m, first = r.first)
                        is ChatItem.Day -> DayChip(r.timeMs)
                        ChatItem.Note -> EncryptionNote()
                    }
                }
            }
            Composer(
                draft, { draft = it },
                canSend = vm.account != null,
                send = { vm.send(peer, draft); draft = "" },
            )
        }
    }
    if (details && contact != null) ContactDetailsDialog(vm, contact) { details = false }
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

/** What the chat list shows, bottom-up: the newest message first (the list's item 0), a day chip
 *  above each day's first message, and the encryption note at the top. */
internal sealed interface ChatItem {
    val key: Any

    /** [first]: the first of a run of messages from the same side, drawn with a tail. */
    data class Message(val m: ChatMessage, val first: Boolean) : ChatItem {
        override val key: Any get() = m.localId
    }

    data class Day(val timeMs: Long) : ChatItem {
        override val key: Any get() = "day-${dayOf(timeMs)}"
    }

    data object Note : ChatItem {
        override val key: Any get() = "note"
    }
}

/** [msgs], oldest first, as the chat list shows them (see [ChatItem]). */
internal fun chatItems(msgs: List<ChatMessage>): List<ChatItem> {
    val out = ArrayList<ChatItem>(msgs.size * 2 + 1)
    for (i in msgs.indices.reversed()) {
        val m = msgs[i]
        val prev = msgs.getOrNull(i - 1)
        val newDay = prev == null || dayOf(prev.timeMs) != dayOf(m.timeMs)
        out.add(ChatItem.Message(m, first = newDay || prev!!.outgoing != m.outgoing))
        if (newDay) out.add(ChatItem.Day(m.timeMs))
    }
    out.add(ChatItem.Note)
    return out
}

@Composable
private fun EncryptionNote() {
    Box(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                Spacer(Modifier.width(8.dp))
                Text(
                    "Messages are encrypted for the recipient's key. Only you two can read them.",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun DayChip(timeMs: Long) {
    val chat = LocalChatColors.current
    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(8.dp), color = chat.chip, shadowElevation = 1.dp) {
            Text(formatDay(timeMs), style = MaterialTheme.typography.labelMedium, color = chat.meta,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
        }
    }
}

@Composable
private fun Bubble(m: ChatMessage, first: Boolean) {
    val chat = LocalChatColors.current
    val mine = m.outgoing
    val r = 14.dp
    val shape = when {
        !first -> RoundedCornerShape(r)
        mine -> RoundedCornerShape(r, 4.dp, r, r)
        else -> RoundedCornerShape(4.dp, r, r, r)
    }
    val color = when (m.state) {
        MsgState.FAILED, MsgState.UNREADABLE -> MaterialTheme.colorScheme.errorContainer
        else -> if (mine) chat.bubbleOut else chat.bubbleIn
    }
    Box(
        Modifier.fillMaxWidth().padding(top = if (first) 6.dp else 0.dp),
        contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Surface(shape = shape, color = color, shadowElevation = 0.5.dp, modifier = Modifier.widthIn(min = 80.dp, max = 310.dp)) {
            Column(Modifier.padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 4.dp)) {
                when (m.state) {
                    MsgState.UNREADABLE -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Warning, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(6.dp))
                        Text("This message cannot be shown: ${m.error ?: "unknown problem"}",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                    else -> Text(m.text, style = MaterialTheme.typography.bodyLarge, color = chat.onBubble)
                }
                if (m.state == MsgState.FAILED) {
                    Text("Not sent: ${m.error ?: "error"}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error)
                }
                Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatClock(m.timeMs), style = MaterialTheme.typography.labelSmall, color = chat.meta)
                    if (mine) {
                        Spacer(Modifier.width(4.dp))
                        StateIcon(m.state, Modifier.size(15.dp))
                    } else if (m.state == MsgState.POOLED) {
                        // Read from the pool: no block has it yet.
                        Spacer(Modifier.width(4.dp))
                        Icon(AppIcons.Schedule, "Not in a block yet", Modifier.size(13.dp), tint = chat.meta)
                    }
                }
            }
        }
    }
}

@Composable
private fun Composer(draft: String, onChange: (String) -> Unit, canSend: Boolean, send: () -> Unit) {
    val chat = LocalChatColors.current
    val bytes = draft.toByteArray().size
    val tooLong = bytes > MessageV1.MAX_CONTENT
    Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.Bottom) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp,
            modifier = Modifier.weight(1f)) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                Box {
                    if (draft.isEmpty()) {
                        Text("Message", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    BasicTextField(
                        draft, onChange, maxLines = 6,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 24.dp),
                    )
                }
                if (bytes > MessageV1.MAX_CONTENT * 3 / 4) {
                    Text("$bytes / ${MessageV1.MAX_CONTENT} bytes", style = MaterialTheme.typography.labelSmall,
                        color = if (tooLong) MaterialTheme.colorScheme.error else chat.meta)
                }
            }
        }
        Spacer(Modifier.width(6.dp))
        val enabled = draft.isNotBlank() && !tooLong && canSend
        FloatingActionButton(
            onClick = { if (enabled) send() },
            shape = CircleShape,
            containerColor = if (enabled) chat.unread else MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = if (enabled) androidx.compose.ui.graphics.Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            elevation = FloatingActionButtonDefaults.elevation(1.dp, 1.dp, 1.dp, 1.dp),
            modifier = Modifier.size(50.dp),
        ) { Icon(Icons.AutoMirrored.Filled.Send, "Send", Modifier.padding(start = 3.dp)) }
    }
}
