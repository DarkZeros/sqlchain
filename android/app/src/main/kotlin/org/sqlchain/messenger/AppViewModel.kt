package org.sqlchain.messenger

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.sqlchain.core.Api
import org.sqlchain.core.ApiException
import org.sqlchain.core.Bip39
import org.sqlchain.core.Inbox
import org.sqlchain.core.InboxInfo
import org.sqlchain.core.Key
import org.sqlchain.core.MessageV1
import org.sqlchain.core.Secp256k1
import org.sqlchain.core.TxFailed
import org.sqlchain.core.Wallet
import org.sqlchain.core.hexToBytes
import org.sqlchain.core.isHex
import org.sqlchain.core.rows
import org.sqlchain.core.toHex
import java.time.OffsetDateTime
import java.util.concurrent.Executors

sealed interface Route {
    data object Welcome : Route
    data class Backup(val mnemonic: String, val firstTime: Boolean) : Route
    data object Import : Route
    data object Home : Route
    data class Chat(val peerAcc: Long) : Route
}

/** What a conversation list row shows. */
data class Conversation(val peerAcc: Long, val title: String, val last: ChatMessage, val unread: Int)

/**
 * The app's state and everything it does with the chain. Chain calls run one at a time on
 * [chainThread], so nonces are used in order; the UI reads the Compose state below.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val secrets = SecretStore(app)
    private val store = LocalStore(app)
    private val chainThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    var route: Route by mutableStateOf(Route.Welcome); private set
    var key: Key? by mutableStateOf(null); private set
    var nodeUrl: String by mutableStateOf(store.nodeUrl); private set
    var status: JSONObject? by mutableStateOf(null); private set
    var account: JSONObject? by mutableStateOf(null); private set
    /** null: not known yet; false: this account has no inbox. */
    var hasInbox: Boolean? by mutableStateOf(null); private set
    var inboxOpen: Boolean by mutableStateOf(true); private set
    var contacts: List<Contact> by mutableStateOf(store.loadContacts()); private set
    var messages: List<ChatMessage> by mutableStateOf(store.loadMessages()); private set
    var lastRead: Map<Long, Long> by mutableStateOf(store.lastRead); private set
    var deleteAfterFetch: Boolean by mutableStateOf(store.deleteAfterFetch); private set
    var connectionError: String? by mutableStateOf(null); private set
    var busy: String? by mutableStateOf(null); private set
    /** A one-off message for the snackbar. */
    var notice: String? by mutableStateOf(null)

    private var wallet: Wallet? = null
    private var syncJob: Job? = null
    private var lastFullFetch = 0L
    /** A fetch is wanted (hint, refresh, timer) but not done yet. */
    private var pendingFetch = false
    /** The node must have this block before reading the inbox from it: a follower's state is up
     *  to a block behind, and the inbox it reads may not exist there yet (docs/ANDROID.md §5). */
    private var readAfterHeight = 0L

    init {
        runCatching { secrets.load() }.getOrNull()?.let { (m, i) ->
            key = Key.fromMnemonic(m, i)
            route = Route.Home
        }
    }

    val address: String get() = key?.pub?.toHex() ?: ""
    val accId: Long? get() = account?.optLong("id")?.takeIf { account?.has("id") == true }

    // keys -------------------------------------------------------------------------------------

    fun newKey() {
        route = Route.Backup(Bip39.generate(), firstTime = true)
    }

    fun showBackup() {
        secrets.load()?.let { route = Route.Backup(it.first, firstTime = false) }
    }

    fun startImport() {
        route = Route.Import
    }

    /** Store the key and start using it. Returns an error message, or null. */
    fun useMnemonic(mnemonic: String, index: Int): String? {
        val m = Bip39.normalize(mnemonic)
        if (!Bip39.isValid(m)) return "These are not valid recovery words (12 to 24 words, with a checksum)."
        if (index !in 0..1000) return "The account number must be between 0 and 1000."
        secrets.save(m, index)
        key = Key.fromMnemonic(m, index)
        resetChainState()
        route = Route.Home
        startSync()
        return null
    }

    fun forgetKey() {
        stopSync()
        secrets.clear()
        store.clear()
        key = null
        contacts = emptyList()
        messages = emptyList()
        lastRead = emptyMap()
        nodeUrl = store.nodeUrl
        resetChainState()
        route = Route.Welcome
    }

    private fun resetChainState() {
        wallet = null
        pendingFetch = false
        readAfterHeight = 0
        status = null
        account = null
        hasInbox = null
        store.lastInboxId = 0
        store.nextLogSeq = -1
    }

    // navigation -------------------------------------------------------------------------------

    fun open(route: Route) {
        this.route = route
        if (route is Route.Chat) markRead(route.peerAcc)
    }

    fun back(): Boolean = when (route) {
        is Route.Chat -> { route = Route.Home; true }
        is Route.Import -> { route = Route.Welcome; true }
        is Route.Backup -> { route = if (key == null) Route.Welcome else Route.Home; true }
        else -> false
    }

    private fun markRead(peer: Long) {
        val last = messages.filter { it.peerAcc == peer }.maxOfOrNull { it.localId } ?: return
        lastRead = lastRead + (peer to last)
        store.lastRead = lastRead
    }

    fun conversations(): List<Conversation> = messages.groupBy { it.peerAcc }.map { (peer, ms) ->
        val read = lastRead[peer] ?: 0
        Conversation(peer, titleOf(peer), ms.maxBy { it.localId }, ms.count { !it.outgoing && it.localId > read })
    }.sortedByDescending { it.last.localId }

    fun titleOf(peer: Long): String = contacts.firstOrNull { it.accId == peer }?.name ?: "Account #$peer"

    fun messagesWith(peer: Long): List<ChatMessage> = messages.filter { it.peerAcc == peer }.sortedBy { it.localId }

    // node -------------------------------------------------------------------------------------

    fun setNode(url: String) {
        val u = url.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            notice = "The node URL starts with http:// or https://"
            return
        }
        store.nodeUrl = u
        nodeUrl = u
        resetChainState()
        refresh(fetch = true)
    }

    fun changeDeleteAfterFetch(on: Boolean) {
        store.deleteAfterFetch = on
        deleteAfterFetch = on
    }

    private fun wallet(): Wallet {
        val k = key ?: throw IllegalStateException("no key")
        return wallet?.takeIf { it.api.url == nodeUrl && it.key === k } ?: Wallet(Api(nodeUrl), k).also { wallet = it }
    }

    fun startSync() {
        if (syncJob?.isActive == true || key == null) return
        syncJob = viewModelScope.launch {
            while (isActive) {
                refreshNow(fetch = false)
                delay(SYNC_EVERY_MS)
            }
        }
    }

    fun stopSync() {
        syncJob?.cancel()
        syncJob = null
    }

    fun refresh(fetch: Boolean = true) {
        viewModelScope.launch { refreshNow(fetch) }
    }

    /** Status and balance; the inbox if the log hints at new messages, if [fetch], or every few minutes. */
    private suspend fun refreshNow(fetch: Boolean) {
        if (key == null) return
        try {
            withContext(chainThread) {
                val w = wallet()
                val st = w.status()
                val acc = w.account()
                val id = acc?.getLong("id")
                var known = hasInbox
                var open = inboxOpen
                // A paid query when not on free reads: once, and again only on a manual refresh.
                if (id != null && (known == null || (known == false && fetch))) {
                    val info: InboxInfo? = Inbox(w).info(id)
                    known = info != null
                    open = info?.open ?: true
                }
                var newMessages = emptyList<ChatMessage>()
                if (id != null && known == true) {
                    val inbox = Inbox(w)
                    var due = fetch || System.currentTimeMillis() - lastFullFetch > FULL_FETCH_EVERY_MS
                    if (store.nextLogSeq < 0) {
                        store.nextLogSeq = st.getLong("last_seq") + 1
                        due = true
                    } else {
                        val (hinted, next) = inbox.hint(id, store.nextLogSeq)
                        store.nextLogSeq = next
                        due = due || hinted
                    }
                    pendingFetch = pendingFetch || due
                    val caughtUp = st.optLong("height", -1) >= readAfterHeight
                    if (pendingFetch && caughtUp) {
                        newMessages = fetchNew(inbox)
                        pendingFetch = false
                    }
                }
                withContext(kotlinx.coroutines.Dispatchers.Main) {
                    status = st
                    account = acc
                    hasInbox = if (id == null) null else known
                    inboxOpen = open
                    connectionError = null
                    if (newMessages.isNotEmpty()) addMessages(newMessages)
                }
            }
        } catch (e: Exception) {
            connectionError = describe(e)
        }
    }

    /** Download, decrypt and check new inbox rows; then delete them from the chain (rent). */
    private fun fetchNew(inbox: Inbox): List<ChatMessage> {
        val got = inbox.fetch(store.lastInboxId)
        lastFullFetch = System.currentTimeMillis()
        if (got.isEmpty()) return emptyList()
        var nextId = System.currentTimeMillis() * 1000
        val out = got.map { r ->
            val time = r.message?.sentMs?.takeIf { r.ok }
                ?: runCatching { OffsetDateTime.parse(r.sentAt.replace(' ', 'T')).toInstant().toEpochMilli() }
                    .getOrDefault(System.currentTimeMillis())
            ChatMessage(
                localId = nextId++, peerAcc = r.senderAcc, outgoing = false,
                text = if (r.ok) r.message!!.text else "",
                timeMs = time, state = if (r.ok) MsgState.RECEIVED else MsgState.UNREADABLE,
                height = r.height, error = r.problem,
            )
        }
        val maxId = got.maxOf { it.id }
        store.lastInboxId = maxId
        if (store.deleteAfterFetch) runCatching { inbox.delete(maxId) }
        // Remember the senders' keys, so a reply needs no lookup.
        got.filter { it.ok }.forEach { r -> rememberKey(r.senderAcc, r.senderPub!!.toHex()) }
        return out
    }

    private val knownKeys = mutableMapOf<Long, String>()

    private fun rememberKey(acc: Long, pub: String) {
        knownKeys[acc] = pub
    }

    private fun addMessages(new: List<ChatMessage>) {
        messages = messages + new
        store.saveMessages(messages)
        val route = route
        if (route is Route.Chat) markRead(route.peerAcc)
    }

    private fun updateMessage(localId: Long, f: (ChatMessage) -> ChatMessage) {
        messages = messages.map { if (it.localId == localId) f(it) else it }
        store.saveMessages(messages)
    }

    // inbox --------------------------------------------------------------------------------------

    fun installInbox() = act("Creating your inbox") { w ->
        readAfterHeight = Inbox(w).install().optLong("height")
        withMain { hasInbox = true; inboxOpen = true }
        "Your inbox is ready: others can write to account #${accId}."
    }

    fun changeInboxOpen(open: Boolean) = act(if (open) "Opening your inbox" else "Limiting your inbox to contacts") { w ->
        Inbox(w).setOpen(open)
        withMain { inboxOpen = open }
        if (open) "Anyone with credits can write to you." else "Only contacts you allow can write to you."
    }

    // contacts -----------------------------------------------------------------------------------

    /** Add a contact by public key (66 hex digits) or account number. */
    fun addContact(name: String, ref: String) = act("Looking up the account") { w ->
        val r = ref.trim().removePrefix("#")
        require(r.toLongOrNull() != null || (isHex(r, 33) && Secp256k1.isPublicKey(r.hexToBytes()))) {
            "Enter an account number or a public key (66 hex digits)."
        }
        val acc = w.api.account(r) ?: throw IllegalArgumentException("There is no such account on this chain yet.")
        val c = Contact(acc.getLong("id"), acc.getString("pub"), name.trim().ifEmpty { "Account #${acc.getLong("id")}" })
        val info = Inbox(w).info(c.accId)
        withMain {
            contacts = contacts.filter { it.accId != c.accId } + c
            store.saveContacts(contacts)
        }
        when {
            info == null -> "${c.name} has no inbox yet: they cannot receive messages."
            !info.open -> "${c.name} only accepts messages from their contacts."
            else -> "${c.name} added."
        }
    }

    fun renameContact(c: Contact, name: String) {
        contacts = contacts.map { if (it.accId == c.accId) it.copy(name = name.trim().ifEmpty { it.name }) else it }
        store.saveContacts(contacts)
    }

    /** Allow (true) or block (false) this account in your inbox, or neither (null). */
    fun setAllowed(c: Contact, allowed: Boolean?) = act("Updating your inbox") { w ->
        Inbox(w).setContact(c.accId, allowed)
        withMain {
            contacts = contacts.map { if (it.accId == c.accId) it.copy(allowed = allowed) else it }
            store.saveContacts(contacts)
        }
        when (allowed) {
            true -> "${c.name} may write to you even when your inbox is limited to contacts."
            false -> "${c.name} is blocked."
            null -> "${c.name} follows your inbox setting again."
        }
    }

    fun removeContact(c: Contact) {
        contacts = contacts.filter { it.accId != c.accId }
        store.saveContacts(contacts)
    }

    // messages -----------------------------------------------------------------------------------

    fun send(peer: Long, text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        val bytes = body.toByteArray().size
        if (bytes > MessageV1.MAX_CONTENT) {
            notice = "The message is $bytes bytes; the most is ${MessageV1.MAX_CONTENT}."
            return
        }
        val msg = ChatMessage(System.currentTimeMillis() * 1000, peer, true, body, System.currentTimeMillis(), MsgState.SENDING)
        messages = messages + msg
        store.saveMessages(messages)
        markRead(peer)
        viewModelScope.launch {
            try {
                // Signed and pooled on the chain thread (nonces in order) …
                val (w, pending) = withContext(chainThread) {
                    val w = wallet()
                    val pub = contacts.firstOrNull { it.accId == peer }?.pub ?: knownKeys[peer]
                        ?: w.api.account(peer.toString())?.getString("pub")?.also { rememberKey(peer, it) }
                        ?: throw IllegalArgumentException("Account #$peer does not exist.")
                    w to Inbox(w).send(peer, pub.hexToBytes(), body, msg.timeMs)
                }
                // … then "sending…" until a block includes it, without holding up the chain thread.
                val r = withContext(kotlinx.coroutines.Dispatchers.IO) { w.waitFor(pending.getString("tx_hash")) }
                when (r.optString("status")) {
                    "ok" -> updateMessage(msg.localId) {
                        it.copy(state = MsgState.SENT, height = r.optLong("height").takeIf { h -> h > 0 })
                    }
                    else -> updateMessage(msg.localId) { it.copy(state = MsgState.FAILED, error = humanError(r.optString("error"))) }
                }
            } catch (e: Exception) {
                updateMessage(msg.localId) { it.copy(state = MsgState.FAILED, error = describe(e)) }
            }
        }
    }

    fun deleteConversation(peer: Long) {
        messages = messages.filter { it.peerAcc != peer }
        store.saveMessages(messages)
        route = Route.Home
    }

    // credits ------------------------------------------------------------------------------------

    fun transfer(to: String, amount: Long) = act("Sending credits") { w ->
        val t = to.trim()
        val pub = when {
            isHex(t, 33) -> t.hexToBytes()
            t.removePrefix("#").toLongOrNull() != null ->
                w.api.account(t.removePrefix("#"))?.getString("pub")?.hexToBytes()
                    ?: throw IllegalArgumentException("There is no account ${t}.")
            else -> throw IllegalArgumentException("Enter a public key (66 hex digits) or an account number.")
        }
        require(Secp256k1.isPublicKey(pub)) { "That is not a valid public key." }
        require(amount > 0) { "The amount must be positive." }
        w.transfer(pub, amount, wait = true).rows()
        "Sent $amount credits."
    }

    // helpers ------------------------------------------------------------------------------------

    /** Run [f] on the chain thread with a busy indicator; show its result or error as a notice. */
    private fun act(what: String, f: suspend (Wallet) -> String) {
        if (busy != null) return
        busy = what
        viewModelScope.launch {
            notice = try {
                withContext(chainThread) { f(wallet()) }
            } catch (e: Exception) {
                describe(e)
            } finally {
                busy = null
            }
            refreshNow(fetch = false)
        }
    }

    private suspend fun withMain(f: () -> Unit) = withContext(kotlinx.coroutines.Dispatchers.Main) { f() }

    private fun describe(e: Exception): String = when (e) {
        is TxFailed -> humanError(e.message ?: "")
        is ApiException -> when (e.code) {
            "network" -> "Cannot reach the node at $nodeUrl."
            "SQ003" -> "This key has no account yet: someone has to send it credits."
            "SQ006", "SQ007" -> "Not enough credits."
            else -> e.message
        }
        is IllegalArgumentException -> e.message ?: "Invalid input."
        else -> e.message ?: e.toString()
    }

    private fun humanError(error: String): String = when {
        "may not write to this inbox" in error -> "This account does not accept your messages."
        "too many stored messages" in error -> "This inbox holds too many of your messages; wait until they are read."
        "send(bytea) does not exist" in error || "permission denied for schema" in error ||
            Regex("schema \"?schema_\\d+\"? does not exist").containsMatchIn(error) -> "This account has no inbox."
        else -> error
    }

    override fun onCleared() {
        chainThread.close()
    }

    companion object {
        const val SYNC_EVERY_MS = 10_000L
        /** Paid fetches without a hint: catches messages the log hint cannot see. */
        const val FULL_FETCH_EVERY_MS = 5 * 60_000L
    }
}
