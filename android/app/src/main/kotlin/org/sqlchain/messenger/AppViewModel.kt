package org.sqlchain.messenger

import android.app.Application
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.sqlchain.core.Api
import org.sqlchain.core.ApiException
import org.sqlchain.core.Bip39
import org.sqlchain.core.EventStream
import org.sqlchain.core.Inbox
import org.sqlchain.core.InboxInfo
import org.sqlchain.core.Key
import org.sqlchain.core.MessageV1
import org.sqlchain.core.Network
import org.sqlchain.core.NodeFinder
import org.sqlchain.core.NodeInfo
import org.sqlchain.core.Pooled
import org.sqlchain.core.Received
import org.sqlchain.core.Secp256k1
import org.sqlchain.core.TxFailed
import org.sqlchain.core.Vault
import org.sqlchain.core.Wallet
import org.sqlchain.core.hexToBytes
import org.sqlchain.core.isHex
import org.sqlchain.core.probeNode
import org.sqlchain.core.rows
import org.sqlchain.core.seedUrl
import org.sqlchain.core.toHex
import org.sqlchain.messenger.ui.formatCredits
import java.util.concurrent.atomic.AtomicReference

sealed interface Route {
    data object Welcome : Route
    /** [faucet]: once the words are written down, ask a faucet for credits (a new account). */
    data class Backup(val mnemonic: String, val firstTime: Boolean, val faucet: Boolean = false) : Route
    data object Import : Route
    data object Home : Route
    data class Chat(val peerAcc: Long) : Route
}

/** What a conversation list row shows. */
data class Conversation(val peerAcc: Long, val title: String, val last: ChatMessage, val unread: Int)

/**
 * The app's state and everything it does with the chain. Chain calls run one at a time on
 * [chainThread], so nonces are used in order; the UI reads the Compose state below. One per
 * process ([MessengerApp]), for the screen and the background service alike: it syncs while
 * either wants it ([screenShown], [setBackground]).
 */
class AppViewModel(private val app: Application) {
    /** Its coroutines: on the main thread, for as long as the process lives. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val secrets = SecretStore(app)
    private val store = LocalStore(app)
    private val chainThread = ChainThread()
    private val notifier = Notifier(app)

    var route: Route by mutableStateOf(Route.Welcome); private set
    var key: Key? by mutableStateOf(null); private set
    /** "main", "test" or "custom" ([customAddress]). */
    var networkId: String by mutableStateOf(store.networkId); private set
    var customAddress: String by mutableStateOf(store.customAddress); private set
    /** The node in use ("" until one is found). */
    var nodeUrl: String by mutableStateOf(store.nodeUrl ?: ""); private set
    /** The nodes of this network that answered, best first. */
    var nodes: List<NodeInfo> by mutableStateOf(store.nodes); private set
    var searching: Boolean by mutableStateOf(false); private set
    /** How long the node in use took to answer, in ms. */
    var latencyMs: Long? by mutableStateOf(null); private set
    var status: JSONObject? by mutableStateOf(null); private set
    var account: JSONObject? by mutableStateOf(null); private set
    /** null: not known yet; false: this account has no inbox. */
    var hasInbox: Boolean? by mutableStateOf(null); private set
    var inboxOpen: Boolean by mutableStateOf(true); private set
    var contacts: List<Contact> by mutableStateOf(store.loadContacts()); private set
    var profile: Profile by mutableStateOf(store.profile); private set
    /** Whether the contacts and profile were read from the chain since the app started (VaultSync.kt). */
    var vaultLoaded: Boolean by mutableStateOf(false); private set
    var vaultSyncing: Boolean by mutableStateOf(false); private set
    /** Why the last read or write of the contacts on the chain failed. */
    var vaultError: String? by mutableStateOf(null); private set
    private var vaultRemoved: Set<String> by mutableStateOf(store.vaultRemoved)
    var messages: List<ChatMessage> by mutableStateOf(store.loadMessages()); private set
    var lastRead: Map<Long, Long> by mutableStateOf(store.lastRead); private set
    /** How often to check the node (InboxSync.kt), and when it last answered. */
    var checkEveryMs: Long by mutableStateOf(store.checkEveryMs); private set
    var lastOkMs: Long? by mutableStateOf(null); private set
    /** Whether the node tells the app what changes as it happens ([listen]): the app then asks
     *  it less often ([syncEveryMs]). */
    var live: Boolean by mutableStateOf(false); private set
    /** How often the app asks its node now. */
    val syncEveryMs: Long get() = syncEveryMs(checkEveryMs, live, onScreen)
    /** How long downloaded messages stay on the chain (InboxSync.kt). */
    var deleteAfterMs: Long by mutableStateOf(store.deleteAfterMs); private set
    var connectionError: String? by mutableStateOf(null); private set
    var busy: String? by mutableStateOf(null); private set
    /** A one-off message for the snackbar. */
    var notice: String? by mutableStateOf(null)
    /** Whether the app is on screen (MainActivity started). Off screen it syncs only while the
     *  background service runs (MessageService), and notifies of new messages. */
    var onScreen: Boolean by mutableStateOf(false); private set
    /** Notifications of new messages: on in the app (Account → Inbox), and allowed by Android. */
    var notificationsOn: Boolean by mutableStateOf(store.notifications); private set
    var notificationsAllowed: Boolean by mutableStateOf(notifier.allowed()); private set
    /** Whether the background service should run ([backgroundWanted]). */
    val backgroundWanted: Boolean get() = backgroundWanted(key != null, notificationsOn, notificationsAllowed)

    private var wallet: Wallet? = null
    /** Whether the background service runs. */
    private var inBackground = false
    private var syncJob: Job? = null
    private var listenJob: Job? = null
    /** The open GET /events, if any: closed to stop listening (its reads block). */
    private val eventStream = AtomicReference<EventStream?>(null)
    /** The node told of a change: the sync loop asks now, not at its next tick. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var searchJob: Job? = null
    /** Searches started; the latest is the one [searching] shows. */
    private var searches = 0
    private var failures = 0
    private var lastSearch = 0L
    private var lastFullFetch = 0L
    private var lastVaultSync = 0L
    private var vaultJob: Job? = null
    private var deleteJob: Job? = null
    /** A fetch is wanted (hint, refresh, timer) but not done yet. */
    private var pendingFetch = false
    /** The node must have this block before reading the inbox from it: a follower's state is up
     *  to a block behind, and the inbox it reads may not exist there yet (docs/ANDROID.md §6). */
    private var readAfterHeight = 0L

    init {
        runCatching { secrets.load() }.getOrNull()?.let { (m, i) ->
            key = Key.fromMnemonic(m, i)
            route = Route.Home
        }
        if (nodeUrl.isEmpty()) findNodes()
    }

    val address: String get() = key?.pub?.toHex() ?: ""
    val network: Network? get() = Network.byId(networkId)
    val networkLabel: String get() = network?.label ?: "Custom network"
    /** Whether a node of this network runs a faucet (as far as the app knows). */
    val faucetAvailable: Boolean get() = status?.has("faucet") == true || nodes.any { it.faucet }
    val accId: Long? get() = account?.optLong("id")?.takeIf { account?.has("id") == true }
    /** Credits a new transaction can use: spendable (credits less the rent due) less what the
     *  account's transactions waiting for a block will pay. Older nodes give only spendable. */
    val available: Long? get() = account?.let { it.optLong("available", it.optLong("spendable")) }
    /** Credits promised to transactions waiting for a block. */
    val pendingCredits: Long get() = account?.optLong("pending") ?: 0
    /** The chain's target time between blocks. */
    val blockRateMs: Long? get() = status?.optJSONObject("config")?.optLong("block_rate_ms")?.takeIf { it > 0 }

    // keys -------------------------------------------------------------------------------------

    fun newKey(faucet: Boolean = false) {
        route = Route.Backup(Bip39.generate(), firstTime = true, faucet = faucet)
    }

    fun showBackup() {
        secrets.load()?.let { route = Route.Backup(it.first, firstTime = false) }
    }

    fun startImport() {
        route = Route.Import
    }

    /** Store the key and start using it; with [faucet], ask a faucet for credits for it. Returns
     *  an error message, or null. */
    fun useMnemonic(mnemonic: String, index: Int, faucet: Boolean = false): String? {
        val m = Bip39.normalize(mnemonic)
        if (!Bip39.isValid(m)) return "These are not valid recovery words (12 to 24 words, with a checksum)."
        if (index !in 0..1000) return "The account number must be between 0 and 1000."
        secrets.save(m, index)
        key = Key.fromMnemonic(m, index)
        resetChainState()
        route = Route.Home
        updateSync()
        updateBackground()
        if (faucet) requestFaucet()
        return null
    }

    /** Forget the key and everything of it, on this phone: as a fresh install. */
    fun forgetKey() {
        stopSync()
        searchJob?.cancel()
        vaultJob?.cancel()
        deleteJob?.cancel()
        secrets.clear()
        store.clear()
        key = null
        notifier.cancelAll()
        updateBackground()
        knownKeys.clear()
        failures = 0
        lastFullFetch = 0
        connectionError = null
        notice = null
        checkEveryMs = store.checkEveryMs
        deleteAfterMs = store.deleteAfterMs
        notificationsOn = store.notifications
        contacts = emptyList()
        profile = Profile()
        vaultRemoved = emptySet()
        messages = emptyList()
        lastRead = emptyMap()
        networkId = store.networkId
        customAddress = store.customAddress
        nodeUrl = ""
        nodes = emptyList()
        resetChainState()
        route = Route.Welcome
    }

    private fun resetChainState() {
        wallet = null
        eventStream.get()?.close()
        pendingFetch = false
        readAfterHeight = 0
        status = null
        account = null
        hasInbox = null
        latencyMs = null
        vaultLoaded = false
        vaultError = null
        lastVaultSync = 0
        store.lastInboxId = 0
        store.nextLogSeq = -1
        store.downloaded = emptyList()
        lastOkMs = null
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
        notifier.cancel(peer)
        val last = messages.filter { it.peerAcc == peer }.maxOfOrNull { it.localId } ?: return
        lastRead = lastRead + (peer to last)
        store.lastRead = lastRead
    }

    /** The conversation with [peer], from its notification. */
    fun openChat(peer: Long) {
        if (key != null) open(Route.Chat(peer))
    }

    fun conversations(): List<Conversation> = messages.groupBy { it.peerAcc }.map { (peer, ms) ->
        val read = lastRead[peer] ?: 0
        Conversation(peer, titleOf(peer), ms.maxBy { it.localId }, ms.count { !it.outgoing && it.localId > read })
    }.sortedByDescending { it.last.localId }

    fun titleOf(peer: Long): String = contacts.firstOrNull { it.accId == peer }?.name ?: "Account #$peer"

    fun messagesWith(peer: Long): List<ChatMessage> = messages.filter { it.peerAcc == peer }.sortedBy { it.localId }

    // node -------------------------------------------------------------------------------------

    /** Use the main or test network, or a node at [address] ("custom"). Each has its own
     *  contacts and messages; the key is the same. */
    fun selectNetwork(id: String, address: String? = null) {
        val addr = address?.trim()?.takeIf { it.isNotEmpty() } ?: customAddress
        if (id == networkId && (id != "custom" || addr == customAddress)) {
            findNodes()
            return
        }
        store.networkId = id
        if (id == "custom") store.customAddress = addr
        networkId = id
        customAddress = store.customAddress
        // Another space: its own contacts, messages and cursors (not reset: they are this network's).
        wallet = null
        pendingFetch = false
        readAfterHeight = 0
        status = null
        account = null
        hasInbox = null
        latencyMs = null
        contacts = store.loadContacts()
        profile = store.profile
        vaultRemoved = store.vaultRemoved
        vaultLoaded = false
        vaultError = null
        lastVaultSync = 0
        messages = store.loadMessages()
        lastRead = store.lastRead
        nodes = store.nodes
        nodeUrl = store.nodeUrl ?: ""
        findNodes(switchTo = true, restart = true)
    }

    /** Ask the seeds (or the custom address) for the network's nodes, probe them, and use the
     *  best if [switchTo] or if no node is in use. A search already running is kept, unless
     *  [restart]: then it is cancelled, as it was for another network or address. */
    fun findNodes(switchTo: Boolean = false, restart: Boolean = false) {
        if (searchJob?.isActive == true) {
            if (!restart) return
            searchJob?.cancel()          // its results are dropped when its probes return
        }
        lastSearch = System.currentTimeMillis()
        val search = ++searches
        searchJob = scope.launch {
            searching = true
            try {
                val net = network
                val start = when (net) {
                    null -> listOf(seedUrl(customAddress, Network.MAIN.port))
                    else -> net.seedUrls()
                } + listOfNotNull(nodeUrl.takeIf { it.isNotEmpty() }) + nodes.map { it.url }
                val found = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    NodeFinder().find(start.distinct(), net, store.chainId)
                }
                if (found.isNotEmpty()) {
                    nodes = found
                    store.nodes = found
                    if (switchTo || nodeUrl.isEmpty() || found.none { it.url == nodeUrl } || failures > 0) {
                        useNode(found.first().url, quiet = true)
                    }
                } else if (nodeUrl.isEmpty()) {
                    connectionError = when (net) {
                        null -> "No SQLChain node answers at ${seedUrl(customAddress, Network.MAIN.port)}."
                        else -> "No node of the ${net.label.lowercase()} answers. Check your connection."
                    }
                }
            } finally {
                if (search == searches) searching = false
            }
        }
    }

    /** Use the node at [url] (of this network). */
    fun useNode(url: String, quiet: Boolean = false) {
        if (url == nodeUrl && wallet != null) return
        store.nodeUrl = url
        nodeUrl = url
        wallet = null
        eventStream.get()?.close()
        failures = 0
        connectionError = null
        if (!quiet) notice = "Using $url"
        refresh(fetch = false)
    }

    fun changeCheckEvery(ms: Long) {
        store.checkEveryMs = ms
        checkEveryMs = ms
        // Not after the rest of a longer wait.
        if (syncJob?.isActive == true) {
            stopSync()
            startSync()
        }
    }

    fun changeDeleteAfter(ms: Long) {
        store.deleteAfterMs = ms
        deleteAfterMs = ms
        refresh(fetch = false)
    }

    private fun wallet(): Wallet {
        val k = key ?: throw IllegalStateException("no key")
        if (nodeUrl.isEmpty()) throw ApiException(0, "network", "no node yet")
        return wallet?.takeIf { it.api.url == nodeUrl && it.key === k } ?: Wallet(Api(nodeUrl), k).also { wallet = it }
    }

    /** The app comes on screen, or leaves it. On screen it syncs; off screen only while the
     *  background service runs, then less often ([syncEveryMs]) and with fewer pings from the
     *  node ([listenPingS]). */
    fun screenShown(on: Boolean) {
        if (on == onScreen) return
        onScreen = on
        if (on) {
            (route as? Route.Chat)?.let { markRead(it.peerAcc) }
            notificationsAllowed = notifier.allowed()       // perhaps changed in Android's settings
            updateBackground()
            if (syncJob?.isActive == true) searchIfDue()    // kept on by the background service
        }
        updateSync()
        // Kept on by the background service: listen again with the other ping, and check now.
        if (inBackground) eventStream.get()?.close()
        wake.trySend(Unit)
    }

    /** The background service starts, or stops (MessageService). */
    fun setBackground(on: Boolean) {
        inBackground = on
        updateSync()
    }

    private fun updateSync() {
        if (onScreen || inBackground) startSync() else stopSync()
    }

    /** Start or stop the background service, as [backgroundWanted]. */
    private fun updateBackground() = MessageService.update(app, backgroundWanted)

    fun changeNotifications(on: Boolean) {
        store.notifications = on
        notificationsOn = on
        if (!on) notifier.cancelAll()
        updateBackground()
    }

    /** Ask Android for its permission to notify? Once, when the inbox exists (Android 13 on). */
    val askForNotifications: Boolean
        get() = Build.VERSION.SDK_INT >= 33 && key != null && hasInbox == true && notificationsOn &&
            !notificationsAllowed && !store.askedNotifications

    /** The permission request is shown ([askForNotifications]): not again. */
    fun askingForNotifications() {
        store.askedNotifications = true
    }

    /** Android's answer to the permission request. */
    fun notificationsAnswered() {
        notificationsAllowed = notifier.allowed()
        updateBackground()
    }

    private fun startSync() {
        if (syncJob?.isActive == true || key == null) return
        searchIfDue()
        syncJob = scope.launch {
            while (isActive) {
                refreshNow(fetch = false)
                withTimeoutOrNull(syncEveryMs) { wake.receive() }
            }
        }
        listenJob = scope.launch(Dispatchers.IO) { listen() }
    }

    /** Look for nodes again: without one, and every [RESEARCH_EVERY_MS] when the app starts
     *  syncing or comes on screen. */
    private fun searchIfDue() {
        if (key != null && (nodeUrl.isEmpty() || System.currentTimeMillis() - lastSearch > RESEARCH_EVERY_MS)) findNodes()
    }

    private fun stopSync() {
        syncJob?.cancel()
        syncJob = null
        listenJob?.cancel()
        listenJob = null
        eventStream.get()?.close()
        live = false
    }

    /**
     * While the app syncs, a connection to the node that tells it what changes as it happens
     * (GET /events): a message to this account coming into the pool, a new block. Each one wakes
     * the sync loop, which reads what changed as usual. Opened again after a pause when lost
     * ([listenRetryMs]), and at once for another node, account or ping ([listenPingS]: the app
     * came on screen or left it). Without it the app asks every [checkEveryMs].
     */
    private suspend fun listen() {
        var failures = 0
        var lastUrl = ""
        while (currentCoroutineContext().isActive) {
            val url = nodeUrl
            val id = accId
            if (key == null || url.isEmpty() || id == null) {
                delay(1_000)
                continue
            }
            if (url != lastUrl) {
                failures = 0
                lastUrl = url
            }
            val ping = listenPingS(onScreen)
            var stream: EventStream? = null
            val pause = try {
                stream = Api(url).events(kind = "exec", contains = listOf(Inbox.sendCall(id)), pingS = ping)
                // Set before the check: stopSync() either closes it or has cancelled this already.
                eventStream.set(stream)
                while (currentCoroutineContext().isActive && url == nodeUrl && id == accId && ping == listenPingS(onScreen)) {
                    val e = stream.next() ?: break
                    if (e.event == "hello") {
                        failures = 0
                        withMain { live = true }
                    }
                    wake.trySend(Unit)
                }
                1_000L
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {                           // also a malformed event: not a crash
                listenRetryMs(failures++, unsupported = e is ApiException && e.status == 404)
            } finally {
                stream?.close()
                eventStream.compareAndSet(stream, null)        // not a newer listener's
            }
            if (ping != listenPingS(onScreen)) continue        // closed for the other ping: still live
            withMain { live = false }
            delay(pause)
        }
    }

    fun refresh(fetch: Boolean = true) {
        scope.launch { refreshNow(fetch) }
    }

    /** Status and balance; the inbox if the log hints at new messages, if [fetch], or every few
     *  minutes; the contacts on the chain once, on [fetch], and while changes wait to be stored. */
    private suspend fun refreshNow(fetch: Boolean) {
        if (key == null || nodeUrl.isEmpty()) return
        refreshChain(fetch)
        if (accId == null || connectionError != null) return
        // Their own coroutines: what they write waits for a block, which can take minutes, and
        // must not hold up the next refresh.
        // Not at every tick: a query that fails at the node is still paid for.
        val since = System.currentTimeMillis() - lastVaultSync
        val due = fetch || (!vaultLoaded && since > VAULT_RETRY_MS) || (vaultWaiting > 0 && since > FULL_FETCH_EVERY_MS)
        if (due && vaultJob?.isActive != true) vaultJob = scope.launch { syncVault() }
        if (hasInbox == true && deleteJob?.isActive != true) {
            deletionDue(store.downloaded, deleteAfterMs, System.currentTimeMillis())?.let { upTo ->
                deleteJob = scope.launch { deleteDownloaded(upTo) }
            }
        }
    }

    private suspend fun refreshChain(fetch: Boolean) {
        try {
            chainThread.run {
                val w = wallet()
                val t0 = System.nanoTime()
                val st = w.status()
                val ms = (System.nanoTime() - t0) / 1_000_000
                val chain = store.chainId
                if (chain != null && st.optString("chain_id") != chain) {
                    throw ApiException(0, "chain", "${w.api.url} is on another chain")
                }
                if (chain == null) store.chainId = st.optString("chain_id")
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
                var got = emptyList<Received>()
                var pooled: List<Pooled>? = null
                val settled = mutableMapOf<String, JSONObject?>()
                if (id != null && known == true) {
                    val inbox = Inbox(w)
                    var due = fetch || timedFetchDue(onScreen, System.currentTimeMillis() - lastFullFetch)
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
                        got = inbox.fetch(store.lastInboxId)
                        lastFullFetch = System.currentTimeMillis()
                        pendingFetch = false
                        // Remember the senders' keys, so a reply needs no lookup.
                        got.filter { it.ok }.forEach { r -> rememberKey(r.senderAcc, r.senderPub!!.toHex()) }
                    }
                    // Messages still in the pool, shown before their block (a free read; a node
                    // older than GET /mempool?full lists none). The pool is an extra: a failure
                    // here does not fail the refresh.
                    pooled = runCatching { inbox.pooled(id) }.getOrNull()
                    pooled?.let { p ->
                        val listed = p.mapTo(HashSet()) { it.txHash }
                        val gone = messages.filter { !it.outgoing && it.state == MsgState.POOLED }
                            .mapNotNull { it.txHash }.filter { it !in listed }
                        for (h in gone) {
                            val where = try {
                                w.api.txStatus(h)
                            } catch (e: ApiException) {
                                if (e.code == "not_found") null else throw e
                            }
                            when (where?.optString("in")) {
                                null -> settled[h] = null                        // dropped
                                "block" -> {                                     // the fetch brings its inbox row
                                    settled[h] = where.getJSONObject("entry")
                                    pendingFetch = true
                                }
                                else -> {}                                       // still pooled, not ready now
                            }
                        }
                    }
                }
                withContext(kotlinx.coroutines.Dispatchers.Main) {
                    status = st
                    latencyMs = ms
                    lastOkMs = System.currentTimeMillis()
                    failures = 0
                    account = acc
                    hasInbox = if (id == null) null else known
                    inboxOpen = open
                    connectionError = null
                    if (got.isNotEmpty()) received(got)
                    if (settled.isNotEmpty()) replaceMessages(settled.entries.fold(messages) { ms, (h, e) -> settlePooled(ms, h, e) })
                    pooled?.let { pooledIn(it) }
                }
            }
        } catch (e: Exception) {
            connectionError = describe(e)
            // The node is down or on another chain: after two failures, find another.
            if (e is ApiException && (e.code == "network" || e.code == "chain")) {
                failures++
                if (e.code == "chain") nodes = nodes.filter { it.url != nodeUrl }
                if (failures >= 2 || e.code == "chain") findNodes()
            }
        }
    }

    /** Downloaded inbox rows (decrypted and checked): saved as messages first, then the cursor
     *  moves past them. A download cut short is repeated, not lost; they are deleted from the
     *  chain later ([deleteDownloaded]). */
    private fun received(got: List<Received>) {
        val now = System.currentTimeMillis()
        val merged = mergeReceived(got, messages, nextLocalId(), now)
        if (merged != messages) replaceMessages(merged)
        store.lastInboxId = maxOf(store.lastInboxId, got.maxOf { it.id })
        val known = store.downloaded.map { it.id }.toSet()
        store.downloaded = store.downloaded + got.filter { it.id !in known }.map { Downloaded(it.id, it.senderAcc, now) }
    }

    /** Delete downloaded rows up to [upTo] from the chain (their rent stops). Tried again at a
     *  later refresh if it fails. */
    private suspend fun deleteDownloaded(upTo: Long) {
        val space = store.space
        try {
            val (w, pending) = chainThread.run { wallet().let { it to Inbox(it).delete(upTo, wait = false) } }
            chainThread.included(w, pending)
            // Unless another network was chosen meanwhile: its rows are not these.
            if (store.space == space) store.downloaded = store.downloaded.filter { it.id > upTo }
        } catch (e: Exception) {
            // The next refresh tries again.
        }
    }

    private val knownKeys = mutableMapOf<Long, String>()

    private fun rememberKey(acc: Long, pub: String) {
        knownKeys[acc] = pub
    }

    /** Messages read from the pool: shown at once, unless the inbox would refuse them in their
     *  block or the key is not the one kept for that contact (mergePooled). */
    private fun pooledIn(pooled: List<Pooled>) {
        val merged = mergePooled(pooled, messages, nextLocalId()) { p ->
            val kept = contacts.firstOrNull { it.accId == p.senderAcc }?.pub
            (kept == null || kept.equals(p.senderPub.toHex(), ignoreCase = true)) && inboxAccepts(p.senderAcc, contacts, inboxOpen)
        }
        if (merged === messages) return
        merged.filter { it.state == MsgState.POOLED && !it.outgoing }.forEach { m ->
            pooled.firstOrNull { it.txHash == m.txHash }?.let { rememberKey(it.senderAcc, it.senderPub.toHex()) }
        }
        replaceMessages(merged)
    }

    /** A local id after every message's: ids order a conversation. */
    private fun nextLocalId(): Long = maxOf(System.currentTimeMillis() * 1000, (messages.maxOfOrNull { it.localId } ?: 0) + 1)

    private fun replaceMessages(ms: List<ChatMessage>) {
        val before = messages
        messages = ms
        store.saveMessages(messages)
        val route = route
        if (onScreen && route is Route.Chat) markRead(route.peerAcc)
        if (notificationsOn) {
            val unread = { peer: Long -> unreadIn(messages, peer, lastRead[peer] ?: 0) }
            conversationsToNotify(before, messages, onScreen, route).forEach { notifier.conversation(it, titleOf(it), unread(it)) }
            notifier.prune(unread)
        }
    }

    private fun updateMessage(localId: Long, f: (ChatMessage) -> ChatMessage) {
        messages = messages.map { if (it.localId == localId) f(it) else it }
        store.saveMessages(messages)
    }

    // inbox --------------------------------------------------------------------------------------

    fun installInbox() = act("Creating your inbox") { w ->
        readAfterHeight = chainThread.included(w, Inbox(w).install(wait = false)).optLong("height")
        withMain { hasInbox = true; inboxOpen = true }
        "Your inbox is ready: others can write to account #${accId}."
    }

    fun changeInboxOpen(open: Boolean) = act(if (open) "Opening your inbox" else "Limiting your inbox to contacts") { w ->
        chainThread.included(w, Inbox(w).setOpen(open, wait = false))
        withMain { inboxOpen = open }
        if (open) "Anyone with credits can write to you." else "Only contacts you allow can write to you."
    }

    // contacts -----------------------------------------------------------------------------------

    /** Look the account up and save it as a contact; with [openChat], open the conversation with it. */
    fun addContact(name: String, ref: String, openChat: Boolean = false) = act("Looking up the account") { w ->
        val r = ref.trim().removePrefix("#")
        require(r.toLongOrNull() != null || isHex(r, 33)) { "Enter an account number or a public key (66 hex digits)." }
        // Credits can go to any address (Secp256k1.isAddress), but messages are encrypted for the key.
        require(r.toLongOrNull() != null || Secp256k1.isPublicKey(r.hexToBytes())) {
            "Messages cannot be encrypted for this key: it is not a point of the curve."
        }
        val acc = w.api.account(r) ?: throw IllegalArgumentException("There is no such account on this chain yet.")
        val id = acc.getLong("id")
        val old = contacts.firstOrNull { it.accId == id }
        val c = Contact(id, acc.getString("pub"), name.trim().ifEmpty { "Account #$id" }, old?.allowed, old?.notes ?: "",
            System.currentTimeMillis())
        val info = Inbox(w).info(c.accId)
        withMain {
            contacts = contacts.filter { it.accId != c.accId } + c
            store.saveContacts(contacts)
            setRemoved(vaultRemoved - c.recordName)
            storeOnChain(mapOf(c.recordName to c.record()))
            if (openChat) open(Route.Chat(c.accId))
        }
        when {
            info == null -> "${c.name} has no inbox yet: they cannot receive messages."
            !info.open -> "${c.name} only accepts messages from their contacts."
            else -> "${c.name} added."
        }
    }

    /** A new name and notes for [c], here and (encrypted) on the chain. */
    fun editContact(c: Contact, name: String, notes: String) {
        val cur = contacts.firstOrNull { it.accId == c.accId } ?: return
        val new = cur.copy(name = name.trim().ifEmpty { cur.name }, notes = notes.trim())
        if (new.name == cur.name && new.notes == cur.notes) return
        val updated = new.copy(updatedMs = System.currentTimeMillis(), onChain = false)
        contacts = contacts.map { if (it.accId == c.accId) updated else it }
        store.saveContacts(contacts)
        storeOnChain(mapOf(updated.recordName to updated.record()))
    }

    /** A name and notes for your own account, here and (encrypted) on the chain. */
    fun editProfile(name: String, notes: String) {
        if (name.trim() == profile.name && notes.trim() == profile.notes) return
        profile = Profile(name.trim(), notes.trim(), System.currentTimeMillis())
        store.profile = profile
        storeOnChain(mapOf(PROFILE to profile.record()))
    }

    /** Allow (true) or block (false) this account in your inbox, or neither (null). */
    fun setAllowed(c: Contact, allowed: Boolean?) = act("Updating your inbox") { w ->
        chainThread.included(w, Inbox(w).setContact(c.accId, allowed, wait = false))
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
        setRemoved(vaultRemoved + c.recordName)
        storeOnChain(remove = setOf(c.recordName))
    }

    // contacts and profile on the chain (VaultSync.kt) -------------------------------------------

    /** Changes on this phone that the chain does not have yet. */
    val vaultWaiting: Int
        get() = contacts.count { !it.onChain } + vaultRemoved.size + if (profile.updatedMs > 0 && !profile.onChain) 1 else 0

    /** Read the chain's copy now and store what this phone has newer (Account → Contacts and notes). */
    fun syncVaultNow() {
        if (vaultJob?.isActive != true) vaultJob = scope.launch { syncVault() }
    }

    private fun setRemoved(names: Set<String>) {
        vaultRemoved = names
        store.vaultRemoved = names
    }

    /** Read the records, merge them with the phone's, and store what the phone has newer. */
    private suspend fun syncVault() {
        if (vaultSyncing) return
        vaultSyncing = true
        lastVaultSync = System.currentTimeMillis()
        try {
            val (w, loaded) = try {
                chainThread.run { wallet().let { it to Vault(it).load() } }
            } finally {
                vaultSyncing = false
            }
            val records = loaded.first
            val m = mergeVault(contacts, profile, vaultRemoved, records)
            contacts = m.contacts
            store.saveContacts(contacts)
            profile = m.profile
            store.profile = profile
            setRemoved(vaultRemoved.filter { it in records }.toSet())
            vaultLoaded = true
            vaultError = if (loaded.second > 0) "${loaded.second} records on the chain could not be read" else null
            store(w, m.put, m.remove)
        } catch (e: Exception) {
            vaultError = describe(e)
        }
    }

    /** Write [put] and [remove] through to the chain, if the account exists (otherwise the next
     *  sync stores them). */
    private fun storeOnChain(put: Map<String, JSONObject> = emptyMap(), remove: Set<String> = emptySet()) {
        if (account == null) return
        scope.launch {
            try {
                store(chainThread.run { wallet() }, put, remove)
                vaultError = null
            } catch (e: Exception) {
                vaultError = describe(e)
                notice = "Saved on this phone, not on the chain yet: ${vaultError}"
            }
        }
    }

    private suspend fun store(w: Wallet, put: Map<String, JSONObject>, remove: Set<String>) {
        if (put.isEmpty() && remove.isEmpty()) return
        val pending = chainThread.run { Vault(w).write(put, remove, wait = false) }
        pending.forEach { chainThread.included(w, it) }
        // Only the versions written: not a change made meanwhile.
        contacts = contacts.map { c -> if (put[c.recordName]?.optLong("updated") == c.updatedMs) c.copy(onChain = true) else c }
        store.saveContacts(contacts)
        if (put[PROFILE]?.optLong("updated") == profile.updatedMs) {
            profile = profile.copy(onChain = true)
            store.profile = profile
        }
        setRemoved(vaultRemoved - remove)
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
        val msg = ChatMessage(nextLocalId(), peer, true, body, System.currentTimeMillis(), MsgState.SENDING)
        messages = messages + msg
        store.saveMessages(messages)
        markRead(peer)
        scope.launch {
            try {
                // Signed and pooled on the chain thread (nonces in order) …
                val (w, pending) = chainThread.run {
                    val w = wallet()
                    val pub = contacts.firstOrNull { it.accId == peer }?.pub ?: knownKeys[peer]
                        ?: w.api.account(peer.toString())?.getString("pub")?.also { rememberKey(peer, it) }
                        ?: throw IllegalArgumentException("Account #$peer does not exist.")
                    w to Inbox(w).send(peer, pub.hexToBytes(), body, msg.timeMs)
                }
                // … in the pool, where the recipient's app reads it already (one tick) if the dry
                // run delivered it; then two ticks once a block includes it, without holding up
                // the chain thread.
                val txHash = pending.getString("tx_hash")
                val delivers = pending.optJSONObject("dry_run")?.optString("status") == "ok"
                updateMessage(msg.localId) { it.copy(state = if (delivers) MsgState.POOLED else it.state, txHash = txHash) }
                val r = withContext(kotlinx.coroutines.Dispatchers.IO) { w.waitFor(txHash) }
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
        notifier.cancel(peer)
        messages = messages.filter { it.peerAcc != peer }
        store.saveMessages(messages)
        route = Route.Home
    }

    // credits ------------------------------------------------------------------------------------

    /**
     * Credits from a faucet (sqlchaind/faucet.py): the node in use if it runs one, else another
     * node of the network that does. Creates the account. Waits until a block includes it.
     */
    fun requestFaucet() {
        scope.launch {
            if (nodeUrl.isEmpty()) {
                busy = "Looking for a node"
                findNodes()
                searchJob?.join()
                busy = null
            }
            faucetNow()
        }
    }

    private fun faucetNow() = act("Getting credits from the faucet") { w ->
        val candidates = (listOf(w.api.url) + nodes.filter { it.faucet }.map { it.url }).distinct()
        var last: Exception? = null
        for (url in candidates) {
            val api = if (url == w.api.url) w.api else Api(url)
            val r = try {
                api.faucet(address)
            } catch (e: ApiException) {
                last = e
                if (e.code == "no_faucet" || e.code == "network") continue
                throw e
            }
            withMain { busy = "Waiting for a block to include your credits" }
            chainThread.included { Wallet(api, w.key).waitFor(r.getString("tx_hash")) }
            return@act "${formatCredits(r.optLong("amount"))} received. Welcome!"
        }
        throw when (val e = last) {
            is ApiException -> if (e.code == "no_faucet") IllegalArgumentException("No node of this network runs a faucet.") else e
            else -> IllegalArgumentException("No node of this network runs a faucet.")
        }
    }

    fun transfer(to: String, amount: Long) = act("Sending credits") { w ->
        val t = to.trim()
        val pub = when {
            isHex(t, 33) -> t.hexToBytes()
            t.removePrefix("#").toLongOrNull() != null ->
                w.api.account(t.removePrefix("#"))?.getString("pub")?.hexToBytes()
                    ?: throw IllegalArgumentException("There is no account ${t}.")
            else -> throw IllegalArgumentException("Enter a public key (66 hex digits) or an account number.")
        }
        require(Secp256k1.isAddress(pub)) { "A public key starts with 02 or 03." }
        require(amount > 0) { "The amount must be positive." }
        chainThread.included(w, w.transfer(pub, amount))
        "Sent ${formatCredits(amount)}."
    }

    // helpers ------------------------------------------------------------------------------------

    /** Run [f] on the chain thread with a busy indicator; show its result or error as a notice. */
    /** A busy action: on the chain thread, except while it waits for a block
     *  ([ChainThread.included]). */
    private fun act(what: String, f: suspend (Wallet) -> String) {
        if (busy != null) return
        busy = what
        scope.launch {
            notice = try {
                chainThread.run { f(wallet()) }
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
            "network" -> if (nodeUrl.isEmpty()) "Looking for a node…" else "Cannot reach the node at $nodeUrl."
            "chain" -> e.message
            "rate_limited" -> e.message
            "faucet_empty" -> "The faucet has run out of credits for now. Try again later."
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

    companion object {
        /** Look for (better) nodes again when the app comes back after this long. */
        const val RESEARCH_EVERY_MS = 10 * 60_000L
        /** Read the contacts on the chain again after a failure. */
        const val VAULT_RETRY_MS = 60_000L
    }
}
