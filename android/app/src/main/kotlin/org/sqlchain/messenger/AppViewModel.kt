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
import org.sqlchain.core.Document
import org.sqlchain.core.EventStream
import org.sqlchain.core.Inbox
import org.sqlchain.core.Key
import org.sqlchain.core.Kit
import org.sqlchain.core.MessageV1
import org.sqlchain.core.Network
import org.sqlchain.core.NodeFinder
import org.sqlchain.core.NodeInfo
import org.sqlchain.core.Pooled
import org.sqlchain.core.PooledPost
import org.sqlchain.core.Received
import org.sqlchain.core.RoomCrypto
import org.sqlchain.core.RoomEntry
import org.sqlchain.core.RoomRef
import org.sqlchain.core.RoomSql
import org.sqlchain.core.RoomState
import org.sqlchain.core.Rooms
import org.sqlchain.core.Secp256k1
import org.sqlchain.core.Shared
import org.sqlchain.core.Sharing
import org.sqlchain.core.TxFailed
import org.sqlchain.core.Vault
import org.sqlchain.core.Wallet
import org.sqlchain.core.bytes
import org.sqlchain.core.hexToBytes
import org.sqlchain.core.isHex
import org.sqlchain.core.readOnly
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
    /** A chat: room ([owner], [room]). */
    data class Room(val owner: Long, val room: Long) : Route {
        val key: String get() = roomKey(owner, room)
    }
    /** A shared document: a room of kind doc. */
    data class Doc(val owner: Long, val room: Long) : Route {
        val key: String get() = roomKey(owner, room)
    }
    /** The network and its nodes: opened from the connection icon at the top. */
    data object Network : Route
}

/** Something a contact shares with this account: one of [owner]'s items. */
data class SharedItem(val owner: Long, val item: Sharing.Item)

/**
 * The app's state and everything it does with the chain. Chain calls run one at a time on
 * [chainThread], so nonces are used in order; the UI reads the Compose state below. One per
 * process ([MessengerApp]), for the screen and the background service alike: it syncs while
 * either wants it ([screenShown], [setBackground]).
 *
 * Messaging v1.1 (docs/MESSAGING.md): chats are rooms (RoomSync.kt), the inbox brings requests
 * and invitations (InboxSync.kt), the profile has three levels, and notes and documents are
 * shared from the account's own tables. Each table is created when the user asks ([installKit]).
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
    /** The kits (tables) this account has; null: not known yet. */
    var kits: Set<Kit>? by mutableStateOf(null); private set
    var inboxOpen: Boolean by mutableStateOf(true); private set
    var contacts: List<Contact> by mutableStateOf(store.loadContacts()); private set
    /** The private level of the profile: a name and notes, only in the vault. */
    var profile: Profile by mutableStateOf(store.profile); private set
    /** The public and contacts levels of the profile, in the profile kit. */
    var sharedProfile: SharedProfile by mutableStateOf(store.sharedProfile); private set
    /** Whether the contacts and profile were read from the chain since the app started (VaultSync.kt). */
    var vaultLoaded: Boolean by mutableStateOf(false); private set
    var vaultSyncing: Boolean by mutableStateOf(false); private set
    /** Why the last read or write of the contacts on the chain failed. */
    var vaultError: String? by mutableStateOf(null); private set
    private var vaultRemoved: Set<String> by mutableStateOf(store.vaultRemoved)
    var rooms: List<RoomInfo> by mutableStateOf(store.loadRooms()); private set
    var messages: List<ChatMessage> by mutableStateOf(store.loadMessages()); private set
    var requests: List<Request> by mutableStateOf(store.loadRequests()); private set
    var lastRead: Map<String, Long> by mutableStateOf(store.lastRead); private set
    /** This account's notes, documents and links. */
    var items: List<MyItem> by mutableStateOf(store.loadItems()); private set
    /** What contacts share with this account: their items, and their profiles as it may read them. */
    var sharedWithMe: List<SharedItem> by mutableStateOf(emptyList()); private set
    var profiles: Map<Long, JSONObject> by mutableStateOf(emptyMap()); private set
    var dataLoading: Boolean by mutableStateOf(false); private set
    /** How often to check the node (InboxSync.kt), and when it last answered. */
    var checkEveryMs: Long by mutableStateOf(store.checkEveryMs); private set
    var lastOkMs: Long? by mutableStateOf(null); private set
    /** Whether the node tells the app what changes as it happens ([listen]): the app then asks
     *  it less often ([syncEveryMs]). */
    var live: Boolean by mutableStateOf(false); private set
    /** How often the app asks its node now. */
    val syncEveryMs: Long get() = syncEveryMs(checkEveryMs, live, onScreen)
    /** How long downloaded requests stay on the chain (InboxSync.kt). */
    var deleteAfterMs: Long by mutableStateOf(store.deleteAfterMs); private set
    var connectionError: String? by mutableStateOf(null); private set
    var busy: String? by mutableStateOf(null); private set
    /** A one-off message for the snackbar. */
    var notice: String? by mutableStateOf(null)
    /** Whether the app is on screen (MainActivity started). Off screen it syncs only while the
     *  background service runs (MessageService), and notifies of new messages. */
    var onScreen: Boolean by mutableStateOf(false); private set
    /** Notifications of new messages: on in the app (Account), and allowed by Android. */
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
    private var cleanUpJob: Job? = null
    private val dataLoad = Coalesced(scope) { readData() }
    /** A fetch is wanted (hint, refresh, timer) but not done yet. */
    private var pendingFetch = false
    /** The node must have this block before reading the inbox from it: a follower's state is up
     *  to a block behind, and the inbox it reads may not exist there yet (docs/ANDROID.md §6). */
    private var readAfterHeight = 0L

    // Rooms, in memory: their states and keys (read again after a restart), when they were last
    // listed, the owners without the rooms kit, and what an event said changed.
    private val states = java.util.concurrent.ConcurrentHashMap<String, Pair<RoomState, Map<Int, ByteArray>>>()
    private var lastRoomsCheck = 0L
    private var lastWithoutReset = 0L
    private val ownersWithout: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var roomsDue = true
    @Volatile private var poolDue = true
    /** Rooms whose new key an admin's app has made ("key@epoch"): once each. */
    private val rekeyed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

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
    /** null: not known yet; false: this account has no inbox. */
    val hasInbox: Boolean? get() = kits?.contains(Kit.INBOX)
    fun has(kit: Kit): Boolean = kits?.contains(kit) == true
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
        cleanUpJob?.cancel()
        dataLoad.cancel()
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
        networkId = store.networkId
        customAddress = store.customAddress
        nodeUrl = ""
        nodes = emptyList()
        loadSpace()
        resetChainState()
        route = Route.Welcome
    }

    /** This network's data, as this phone keeps it. */
    private fun loadSpace() {
        contacts = store.loadContacts()
        profile = store.profile
        sharedProfile = store.sharedProfile
        vaultRemoved = store.vaultRemoved
        rooms = store.loadRooms()
        messages = store.loadMessages()
        requests = store.loadRequests()
        items = store.loadItems()
        lastRead = store.lastRead
        sharedWithMe = emptyList()
        profiles = emptyMap()
    }

    private fun resetChainState() {
        wallet = null
        eventStream.get()?.close()
        pendingFetch = false
        readAfterHeight = 0
        status = null
        account = null
        kits = null
        latencyMs = null
        vaultLoaded = false
        vaultError = null
        lastVaultSync = 0
        store.lastInboxId = 0
        store.nextLogSeq = -1
        store.downloaded = emptyList()
        lastOkMs = null
        forgetRoomState()
    }

    private fun forgetRoomState() {
        states.clear()
        ownersWithout.clear()
        rekeyed.clear()
        lastRoomsCheck = 0
        roomsDue = true
        poolDue = true
    }

    // navigation -------------------------------------------------------------------------------

    fun open(route: Route) {
        this.route = route
        when (route) {
            is Route.Room -> { markRead(route.key); openedRoom(route.owner, route.room) }
            is Route.Doc -> { markRead(route.key); openedRoom(route.owner, route.room) }
            else -> {}
        }
    }

    fun back(): Boolean = when (route) {
        is Route.Room, is Route.Doc, Route.Network -> { route = Route.Home; true }
        is Route.Import -> { route = Route.Welcome; true }
        is Route.Backup -> { route = if (key == null) Route.Welcome else Route.Home; true }
        else -> false
    }

    private fun markRead(key: String) {
        notifier.cancel(key)
        val last = messages.filter { it.roomKey == key }.maxOfOrNull { it.localId } ?: return
        if ((lastRead[key] ?: 0) >= last) return
        lastRead = lastRead + (key to last)
        store.lastRead = lastRead
    }

    /** A room, from its notification. */
    fun openRoom(owner: Long, room: Long) {
        if (key == null) return
        val r = rooms.firstOrNull { it.owner == owner && it.room == room }
        open(if (r?.kind == "doc") Route.Doc(owner, room) else Route.Room(owner, room))
    }

    /** The requests, from their notification: the chat list shows them. */
    fun openRequests() {
        if (key != null) route = Route.Home
        notifier.cancelRequests()
    }

    fun room(owner: Long, room: Long): RoomInfo? = rooms.firstOrNull { it.owner == owner && it.room == room }

    /** What room ([owner], [room]) is, in words: "document" or "chat". */
    private fun noun(owner: Long, room: Long): String = if (room(owner, room)?.kind == "doc") "document" else "chat"

    /** What the app calls account [acc]: its contact name, else the name its profile shows this
     *  account, else its number. */
    fun nameOf(acc: Long): String {
        if (acc == accId) return "You"
        return contacts.firstOrNull { it.accId == acc }?.name
            ?: profiles[acc]?.optString("name")?.takeIf { it.isNotBlank() }
            ?: "Account #$acc"
    }

    fun titleOf(r: RoomInfo): String = roomTitle(r, accId) { nameOf(it) }

    fun chats(): List<ChatRow> = chatRows(rooms, messages, lastRead, ::titleOf)
    fun docs(): List<ChatRow> = chatRows(rooms, messages, lastRead, ::titleOf, kinds = setOf("doc"))

    fun messagesIn(key: String): List<ChatMessage> = messages.filter { it.roomKey == key }.sortedBy { it.localId }

    /** Requests not answered yet, newest first. */
    fun pendingRequests(): List<Request> = requests.filter { !it.answered }.sortedByDescending { it.timeMs }

    // node -------------------------------------------------------------------------------------

    /** Use the main or test network, or a node at [address] ("custom"). Each has its own
     *  contacts, rooms and messages; the key is the same. */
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
        // Another space: its own data and cursors (not reset: they are this network's).
        wallet = null
        pendingFetch = false
        readAfterHeight = 0
        status = null
        account = null
        kits = null
        latencyMs = null
        vaultLoaded = false
        vaultError = null
        lastVaultSync = 0
        loadSpace()
        forgetRoomState()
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
                val found = withContext(Dispatchers.IO) {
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
            when (val r = route) {
                is Route.Room -> markRead(r.key)
                is Route.Doc -> markRead(r.key)
                else -> {}
            }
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

    /** Ask Android for its permission to notify? Once, when the account can receive something:
     *  it has an inbox or is in a room (Android 13 on). */
    val askForNotifications: Boolean
        get() = Build.VERSION.SDK_INT >= 33 && key != null && (hasInbox == true || rooms.isNotEmpty()) && notificationsOn &&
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

    /** What the event stream follows now: requests to the inbox and posts to the rooms coming
     *  into the pool, and changes to the room tables of the owners the app asks (RoomSync.kt). */
    private fun followed(id: Long): Pair<List<String>, List<String>> {
        val contains = eventContains(id, hasInbox == true, rooms) { k -> messages.filter { it.roomKey == k }.maxOfOrNull { it.timeMs } ?: 0 }
        val tables = eventTables(ownersToCheck(id, has(Kit.ROOMS), contacts, rooms, requests, emptySet()))
        return contains to tables
    }

    /**
     * While the app syncs, a connection to the node that tells it what changes as it happens
     * (GET /events): a request to this account or a post to one of its rooms coming into the pool
     * ("pool"), an owner's room tables written by a block ("rows"), a new block. Each one wakes
     * the sync loop, which reads what changed as usual. Opened again after a pause when lost
     * ([listenRetryMs]), and at once for another node, account, ping ([listenPingS]: the app came
     * on screen or left it) or set of places to follow (a new room or contact). Without it the
     * app asks every [checkEveryMs].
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
            val follows = onMain { followed(id) }
            var stream: EventStream? = null
            var refollow = false
            val pause = try {
                stream = Api(url).events(kind = "exec", contains = follows.first, pingS = ping, tables = follows.second)
                // Set before the check: stopSync() either closes it or has cancelled this already.
                eventStream.set(stream)
                while (currentCoroutineContext().isActive && url == nodeUrl && id == accId && ping == listenPingS(onScreen)) {
                    val e = stream.next() ?: break
                    when (e.event) {
                        "hello" -> {
                            failures = 0
                            roomsDue = true
                            poolDue = true
                            withMain { live = true }
                        }
                        "pool" -> poolDue = true
                        "rows" -> roomsDue = true
                    }
                    wake.trySend(Unit)
                    // Follow a new room or contact: listen again with them.
                    if (onMain { followed(id) } != follows) {
                        refollow = true
                        break
                    }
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
            if (refollow || ping != listenPingS(onScreen)) continue    // listening again at once: still live
            withMain { live = false }
            delay(pause)
        }
    }

    fun refresh(fetch: Boolean = true) {
        if (fetch) {
            roomsDue = true
            poolDue = true
        }
        scope.launch { refreshNow(fetch) }
    }

    /** Status and balance; the inbox if the log hints at new requests, if [fetch], or every few
     *  minutes; the rooms when an event or [fetch] says so, or every few minutes; the contacts on
     *  the chain once, on [fetch], and while changes wait to be stored. */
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
        // Once a day, the writer's own clean-up: its posts of rooms it is no longer in.
        if (has(Kit.POSTS) && System.currentTimeMillis() - store.lastCleanUpMs > CLEAN_UP_EVERY_MS) cleanUpPosts()
    }

    /** What one sync read of the rooms: their list, and for those read, state, keys, name and
     *  history. */
    private class RoomRead(val ref: RoomRef, val state: RoomState?, val keys: Map<Int, ByteArray>, val name: String?,
                           val entries: List<RoomEntry>, val gone: Boolean, val rekey: Boolean = false)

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
                var ks = kits
                var open = inboxOpen
                // Which tables the account has: a free read (a paid query when the node has no
                // free reads), once, and again on a manual refresh.
                if (id != null && (ks == null || fetch)) {
                    ks = Kit.installed(w, id)
                    if (Kit.INBOX in ks && (kits?.contains(Kit.INBOX) != true || fetch)) open = Inbox(w).info(id)?.open ?: true
                }
                val now = System.currentTimeMillis()

                // inbox: requests and invitations ------------------------------------------------
                var got = emptyList<Received>()
                var pooled: List<Pooled>? = null
                val settled = mutableMapOf<String, JSONObject?>()
                if (id != null && ks?.contains(Kit.INBOX) == true) {
                    val inbox = Inbox(w)
                    var due = fetch || timedFetchDue(onScreen, now - lastFullFetch)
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
                        lastFullFetch = now
                        pendingFetch = false
                        got.filter { it.ok }.forEach { r -> rememberKey(r.senderAcc, r.senderPub!!.toHex()) }
                    }
                    // Requests still in the pool, shown before their block (a free read). The
                    // pool is an extra: a failure here does not fail the refresh.
                    pooled = runCatching { inbox.pooled(id) }.getOrNull()
                    pooled?.let { p ->
                        val listed = p.mapTo(HashSet()) { it.txHash }
                        val gone = requests.filter { it.state == MsgState.POOLED }.mapNotNull { it.txHash }.filter { it !in listed }
                        for (h in gone) settled[h] = (settle(w, h) { pendingFetch = true } ?: continue).entry
                    }
                }

                // rooms ---------------------------------------------------------------------------
                val reads = mutableListOf<RoomRead>()
                var answered: Map<Long, List<RoomRef>>? = null
                val pooledPosts = mutableMapOf<String, List<PooledPost>>()
                val settledPosts = mutableMapOf<String, JSONObject?>()
                if (id != null) {
                    val r = Rooms(w)
                    val roomsDueNow = fetch || roomsDue || lastRoomsCheck == 0L || timedFetchDue(onScreen, now - lastRoomsCheck)
                    if (roomsDueNow) {
                        roomsDue = false
                        if (fetch || now - lastWithoutReset > WITHOUT_ROOMS_RETRY_MS) {
                            ownersWithout.clear()
                            lastWithoutReset = now
                        }
                        val owners = ownersToCheck(id, Kit.ROOMS in (ks ?: emptySet()), contacts, rooms, requests, ownersWithout)
                        answered = r.roomsOf(owners, ownersWithout)
                        lastRoomsCheck = now
                        val update = updateRooms(rooms, answered, now)
                        // Read the rooms that changed, and those whose state this process has not
                        // read yet (after a start): their keys and members check pooled posts.
                        val refs = update.toRead + update.rooms.filter { !it.gone && !states.containsKey(it.key) && update.toRead.none { t -> roomKey(t.owner, t.room) == it.key } }
                            .mapNotNull { k -> answered.values.flatten().firstOrNull { it.owner == k.owner && it.room == k.room } }
                        // One room that cannot be read (a damaged key copy, a node error) does not
                        // stop the others. It has no state in memory, so the next check (an
                        // event, a refresh, every few minutes: not every tick, as a failed query
                        // is paid too) reads it again. The network's failures stop the refresh.
                        for (ref in refs) {
                            try {
                                reads += readRoom(r, id, ref, update.rooms.firstOrNull { it.owner == ref.owner && it.room == ref.room })
                            } catch (e: ApiException) {
                                if (e.code == "network") throw e
                            } catch (e: Exception) {
                                // Skipped this time.
                            }
                        }
                    }
                    // Posts in the pool: all rooms when an event or a check says so, else only
                    // the one on screen. Free reads; failures leave them for the next time.
                    val open = (route as? Route.Room)?.key ?: (route as? Route.Doc)?.key
                    val pool = poolDue || roomsDueNow
                    poolDue = false
                    val recent = states.keys.sortedByDescending { k -> messages.filter { it.roomKey == k }.maxOfOrNull { it.timeMs } ?: 0 }
                        .take(MAX_POOL_ROOMS).toSet()
                    for ((k, sk) in states.entries.toList()) {
                        if (if (pool) k !in recent && k != open else k != open) continue
                        runCatching { r.pooled(sk.first, sk.second) }.getOrNull()?.let { pooledPosts[k] = it }
                    }
                    val listed = pooledPosts.values.flatten().mapTo(HashSet()) { it.txHash }
                    val waiting = messages.filter { !it.outgoing && it.state == MsgState.POOLED && it.roomKey in pooledPosts }
                        .mapNotNull { it.txHash }.filter { it !in listed }
                    for (h in waiting) settledPosts[h] = (settle(w, h) { roomsDue = true } ?: continue).entry
                }

                withMain {
                    status = st
                    latencyMs = ms
                    lastOkMs = System.currentTimeMillis()
                    failures = 0
                    account = acc
                    kits = if (id == null) null else ks
                    inboxOpen = open
                    connectionError = null
                    if (got.isNotEmpty()) received(got)
                    if (settled.isNotEmpty()) replaceRequests(settled.entries.fold(requests) { rs, (h, e) -> settlePooled(rs, h, e) })
                    pooled?.let { pooledIn(it) }
                    if (id != null) roomsIn(id, answered, reads, pooledPosts, settledPosts)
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

    /** Where a pooled transaction went: [entry], its log entry once in a block; null, dropped. */
    private class Where(val entry: JSONObject?)

    /** What became of pooled transaction [txHash] that the pool no longer lists ([inBlock] is
     *  called when a block has it), or null while it is still pooled (not ready now). */
    private fun settle(w: Wallet, txHash: String, inBlock: () -> Unit): Where? {
        val where = try {
            w.api.txStatus(txHash)
        } catch (e: ApiException) {
            if (e.code == "not_found") return Where(null) else throw e
        }
        return when (where.optString("in")) {
            "block" -> Where(where.getJSONObject("entry")).also { inBlock() }
            else -> null
        }
    }

    /** Read room [ref]: its state (unless the one in memory has its epoch and this account's
     *  role), and its history after what was downloaded ([known]). A room this account is no
     *  longer in reads as gone. */
    private fun readRoom(r: Rooms, me: Long, ref: RoomRef, known: RoomInfo?): RoomRead {
        val k = roomKey(ref.owner, ref.room)
        val cached = states[k]?.takeIf { (s, _) -> s.epoch == ref.epoch && s.role == ref.role }
        val (state, keys) = cached ?: try {
            val s = r.state(ref.owner, ref.room)
            s to s.keys(r.wallet.key, me)
        } catch (e: TxFailed) {
            val m = e.message ?: ""
            if ("is not a member" in m || "does not exist" in m) return RoomRead(ref, null, emptyMap(), null, emptyList(), gone = true)
            throw e
        }
        states[k] = state to keys
        val name = r.name(state, keys)
        val after = known?.readSeq ?: 0
        val entries = if (ref.lastSeq > after) r.read(state, keys, after) else emptyList()
        // Members joined or left without a new key (MESSAGING.md §3.5): an admin's app makes one.
        val rekey = state.rekeyNeeded && state.isAdmin && rekeyed.add("$k@${state.epoch}")
        return RoomRead(ref, state, keys, name, entries, gone = false, rekey = rekey)
    }

    /** The rooms' changes, on the main thread: the list, what was read, posts from the pool. */
    private fun roomsIn(me: Long, answered: Map<Long, List<RoomRef>>?, reads: List<RoomRead>,
                        pooled: Map<String, List<PooledPost>>, settled: Map<String, JSONObject?>) {
        var rs = rooms
        var ms = messages
        val now = System.currentTimeMillis()
        var goneNow = emptyList<String>()
        if (answered != null) {
            val u = updateRooms(rs, answered, now)
            rs = u.rooms
            goneNow = u.gone
        }
        for (read in reads) {
            val k = roomKey(read.ref.owner, read.ref.room)
            val i = rs.indexOfFirst { it.key == k }
            if (i < 0) continue
            if (read.gone || read.state == null) {
                if (!rs[i].gone) goneNow = goneNow + k
                rs = rs.toMutableList().also { it[i] = it[i].copy(gone = true) }
                states.remove(k)
                continue
            }
            val maxSeq = read.entries.maxOfOrNull { it.seq } ?: rs[i].readSeq
            rs = rs.toMutableList().also { it[i] = applyState(it[i], read.state, read.name).copy(readSeq = maxOf(rs[i].readSeq, maxSeq)) }
            if (read.entries.isNotEmpty()) ms = mergeEntries(ms, read.ref.owner, read.ref.room, me, read.entries, nextLocalId(ms), now)
            if (read.rekey) rekeyRoom(read.ref.owner, read.ref.room)
        }
        for ((k, ps) in pooled) {
            val (o, r) = k.split('/').let { it[0].toLong() to it[1].toLong() }
            ms = mergePooledPosts(ms, o, r, me, ps, nextLocalId(ms))
        }
        ms = settled.entries.fold(ms) { acc, (h, e) -> settlePooledPost(acc, h, e) }
        for (k in goneNow) states.remove(k)
        if (rs != rooms) replaceRooms(rs)
        if (ms != messages) replaceMessages(ms)
        // Gone rooms: this account's posts there go too (the writer's own clean-up).
        if (goneNow.isNotEmpty() && has(Kit.POSTS)) cleanUpPosts()
    }

    /** A room was opened: read it now (its members' profiles too, for their names). */
    private fun openedRoom(owner: Long, room: Long) {
        // Its state again: a new name, roles changed, keep no older state than the screen shows.
        states.remove(roomKey(owner, room))
        roomsDue = true
        poolDue = true
        wake.trySend(Unit)
        room(owner, room)?.members?.map { it.acc }?.filter { m -> m != accId && contacts.none { it.accId == m } && m !in profiles }
            ?.takeIf { it.isNotEmpty() }?.let { loadProfiles(it) }
    }

    /** Downloaded inbox rows (decrypted and checked): saved as requests first, then the cursor
     *  moves past them. A download cut short is repeated, not lost; they are deleted from the
     *  chain later ([deleteDownloaded]). */
    private fun received(got: List<Received>) {
        val now = System.currentTimeMillis()
        val merged = mergeReceived(got, requests, nextRequestId(), now)
        if (merged != requests) replaceRequests(merged)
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

    /** Delete this account's posts of rooms it is no longer in: deleted by their owner, or it was
     *  removed or left (Rooms.cleanUp: one statement per room). The rooms do not do it: each
     *  writer keeps, and pays for, its own posts (docs/MESSAGING.md §3.5). */
    private fun cleanUpPosts() {
        if (cleanUpJob?.isActive == true) return
        val space = store.space
        cleanUpJob = scope.launch {
            try {
                chainThread.run { Rooms(wallet()).cleanUp(wait = false) }
                if (store.space == space) store.lastCleanUpMs = System.currentTimeMillis()
            } catch (e: Exception) {
                // Next time.
            }
        }
    }

    private val knownKeys = mutableMapOf<Long, String>()

    private fun rememberKey(acc: Long, pub: String) {
        knownKeys[acc] = pub
    }

    /** Requests read from the pool: shown at once, unless the inbox would refuse them in their
     *  block or the key is not the one kept for that contact (mergePooled). */
    private fun pooledIn(pooled: List<Pooled>) {
        val merged = mergePooled(pooled, requests, nextRequestId()) { p ->
            val kept = contacts.firstOrNull { it.accId == p.senderAcc }?.pub
            (kept == null || kept.equals(p.senderPub.toHex(), ignoreCase = true)) && inboxAccepts(p.senderAcc, contacts, inboxOpen)
        }
        if (merged === requests) return
        pooled.forEach { rememberKey(it.senderAcc, it.senderPub.toHex()) }
        replaceRequests(merged)
    }

    /** A local id after every message's: ids order a room. */
    private fun nextLocalId(ms: List<ChatMessage> = messages): Long =
        maxOf(System.currentTimeMillis() * 1000, (ms.maxOfOrNull { it.localId } ?: 0) + 1)

    private fun nextRequestId(): Long = maxOf(System.currentTimeMillis() * 1000, (requests.maxOfOrNull { it.localId } ?: 0) + 1)

    private fun replaceRooms(rs: List<RoomInfo>) {
        // Once each: the chat list keys its rows by room (a room twice would crash it).
        val once = rs.distinctBy { it.key }
        rooms = once
        store.saveRooms(once)
    }

    private fun replaceMessages(ms: List<ChatMessage>) {
        val before = messages
        messages = ms
        store.saveMessages(messages)
        val route = route
        if (onScreen) when (route) {
            is Route.Room -> markRead(route.key)
            is Route.Doc -> markRead(route.key)
            else -> {}
        }
        if (notificationsOn) {
            val unread = { k: String -> unreadIn(messages, k, lastRead[k] ?: 0) }
            roomsToNotify(before, messages, onScreen, route).forEach { k ->
                val r = rooms.firstOrNull { it.key == k } ?: return@forEach
                notifier.room(r.owner, r.room, titleOf(r), r.kind != "direct", unread(k), ::nameOf)
            }
            notifier.prune(unread)
        }
    }

    private fun replaceRequests(rs: List<Request>) {
        val before = requests
        requests = rs
        store.saveRequests(rs)
        if (notificationsOn) {
            val new = requestsToNotify(before, rs, onScreen, route)
            if (new.isNotEmpty()) notifier.requests(pendingRequests(), ::nameOf)
        }
        if (rs.none { !it.answered }) notifier.cancelRequests()
    }

    private fun updateMessage(localId: Long, f: (ChatMessage) -> ChatMessage) {
        messages = messages.map { if (it.localId == localId) f(it) else it }
        store.saveMessages(messages)
    }

    // tables -------------------------------------------------------------------------------------

    /** Create one of the account's tables (docs/MESSAGING.md, "Kits"): only those the user asks
     *  for, each with its own button. Its rent is paid every block from then on. */
    fun installKit(kit: Kit) = act("Creating your ${kitLabel(kit).lowercase()}") { w ->
        val e = chainThread.included(w, w.exec(kit.sql, wait = false))
        if (kit == Kit.INBOX) readAfterHeight = e.optLong("height")
        withMain {
            kits = (kits ?: emptySet()) + kit
            if (kit == Kit.INBOX) inboxOpen = true
            if (kit == Kit.ROOMS) roomsDue = true
        }
        when (kit) {
            Kit.INBOX -> "Your inbox is ready: others can send requests and invitations to account #${accId}."
            Kit.POSTS -> "Your posts table is ready: you can write in chats."
            Kit.ROOMS -> "Your rooms table is ready: you can start chats and shared documents."
            Kit.PROFILE -> "Your profile table is ready."
            Kit.DATA -> "Your data table is ready: you can keep and share notes."
        }
    }

    fun changeInboxOpen(open: Boolean) = act(if (open) "Opening your inbox" else "Limiting your inbox to contacts") { w ->
        chainThread.included(w, Inbox(w).setOpen(open, wait = false))
        withMain { inboxOpen = open }
        if (open) "Anyone with credits can send you requests." else "Only contacts you allow can send you requests."
    }

    // contacts -----------------------------------------------------------------------------------

    /** Account [ref] (a number, "#number" or a public key): its id and key. */
    private fun resolve(w: Wallet, ref: String): Pair<Long, ByteArray> {
        val r = ref.trim().removePrefix("#")
        require(r.toLongOrNull() != null || isHex(r, 33)) { "Enter an account number or a public key (66 hex digits)." }
        // Credits can go to any address (Secp256k1.isAddress), but messages are encrypted for the key.
        require(r.toLongOrNull() != null || Secp256k1.isPublicKey(r.hexToBytes())) {
            "Messages cannot be encrypted for this key: it is not a point of the curve."
        }
        val acc = w.api.account(r) ?: throw IllegalArgumentException("There is no account $ref on this chain yet.")
        return acc.getLong("id") to acc.getString("pub").hexToBytes()
    }

    /** Look the account up and save it as a contact. */
    fun addContact(name: String, ref: String) = act("Looking up the account") { w ->
        val (id, pub) = resolve(w, ref)
        require(id != accId) { "That is your own account." }
        val n = name.trim().ifEmpty { "Account #$id" }
        withMain { saveContact(id, pub.toHex(), n) }
        "$n added."
    }

    /** Add or rename a contact, here and (encrypted) on the chain. A contact already known keeps
     *  its name unless [name] is given. */
    private fun saveContact(acc: Long, pub: String, name: String?) {
        val old = contacts.firstOrNull { it.accId == acc }
        if (old != null && (name == null || name == old.name) && old.pub.equals(pub, ignoreCase = true)) return
        val c = Contact(acc, pub, name ?: old?.name ?: profiles[acc]?.optString("name")?.takeIf { it.isNotBlank() } ?: "Account #$acc",
            old?.allowed, old?.notes ?: "", System.currentTimeMillis())
        contacts = contacts.filter { it.accId != acc } + c
        store.saveContacts(contacts)
        setRemoved(vaultRemoved - c.recordName)
        storeOnChain(mapOf(c.recordName to c.record()))
        roomsDue = true                               // their rooms are asked for from now on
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

    /** The private level of the profile: a name and notes, here and (encrypted) in the vault. */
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
            if (m.contacts.map { it.accId }.toSet() != contacts.map { it.accId }.toSet()) roomsDue = true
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

    // requests -----------------------------------------------------------------------------------

    private fun answered(r: Request) = replaceRequests(requests.map { if (it.localId == r.localId) it.copy(answered = true) else it })

    /**
     * Accept [r]: its sender becomes a contact; an invitation opens its room, once the room's
     * owner says this account is in it (an invitation is only a pointer: the room decides).
     */
    fun accept(r: Request) = act(if (r.isInvitation) "Joining the ${r.roomNoun}" else "Adding the contact") { w ->
        val me = Rooms(w).myAcc()
        withMain { saveContact(r.sender, r.senderPub, null) }
        if (!r.isInvitation) {
            withMain { answered(r) }
            return@act "${nameOf(r.sender)} is now a contact."
        }
        val owner = r.owner!!
        val room = r.room!!
        val rr = Rooms(w)
        val s = try {
            rr.state(owner, room)
        } catch (e: TxFailed) {
            withMain { answered(r) }
            return@act "This invitation is no longer valid: you are not in that ${r.roomNoun}."
        }
        val keys = s.keys(w.key, me)
        val name = rr.name(s, keys)
        states[roomKey(owner, room)] = s to keys
        withMain {
            val info = applyState(room(owner, room) ?: RoomInfo(owner, room, s.kind, sinceMs = System.currentTimeMillis()), s, name)
            replaceRooms(rooms.filter { it.key != info.key } + info)
            answered(r)
            roomsDue = true
            open(if (info.kind == "doc") Route.Doc(owner, room) else Route.Room(owner, room))
        }
        "You joined ${titleOf(room(owner, room) ?: RoomInfo(owner, room, s.kind, name = name))}."
    }

    /** Decline [r]: an invitation's room is left (best effort), a request is only dismissed. */
    fun decline(r: Request) = act("Declining") { w ->
        if (r.isInvitation) {
            try {
                chainThread.included(w, Rooms(w).leave(r.owner!!, r.room!!))
            } catch (e: TxFailed) {
                // Not in it (any more): nothing to leave.
            }
        }
        withMain { answered(r) }
        "Declined."
    }

    /** Block [r]'s sender in the inbox, and dismiss it. */
    fun blockSender(r: Request) = act("Blocking") { w ->
        chainThread.included(w, Inbox(w).setContact(r.sender, false, wait = false))
        withMain {
            if (contacts.none { it.accId == r.sender }) saveContact(r.sender, r.senderPub, null)
            contacts = contacts.map { if (it.accId == r.sender) it.copy(allowed = false) else it }
            store.saveContacts(contacts)
            answered(r)
        }
        "${nameOf(r.sender)} can no longer write to your inbox."
    }

    fun dismiss(r: Request) = answered(r)

    // chats and documents ------------------------------------------------------------------------

    /**
     * Start a room of [kind] (direct, group or doc) with the accounts in [refs] (numbers or keys):
     * it is created in this account's rooms table, and each of them that has an inbox gets an
     * invitation with [note]. A direct chat with someone already chatted with opens that one; its
     * [name] is the contact's name, a group's or a document's is the room's (encrypted for its
     * members).
     */
    fun newRoom(kind: String, name: String, refs: List<String>, note: String = "") =
        act(if (kind == "doc") "Creating the document" else "Starting the chat") { w ->
            require(has(Kit.ROOMS)) { "Create your rooms table first: Account → Your tables." }
            val r = Rooms(w)
            val me = r.myAcc()
            val people = refs.map { it.trim() }.filter { it.isNotEmpty() }.distinct().map { resolve(w, it) }
                .filter { it.first != me }.distinctBy { it.first }
            when (kind) {
                "direct" -> require(people.size == 1) { "A direct chat is with one other account." }
                "group" -> require(people.isNotEmpty()) { "Add at least one account to the group." }
            }
            if (kind == "direct") {
                val (peer, pub) = people.single()
                withMain { saveContact(peer, pub.toHex(), name.trim().ifEmpty { null }) }
                directRoomWith(rooms, me, peer)?.let { d ->
                    withMain { open(Route.Room(d.owner, d.room)) }
                    return@act "You already have a chat with ${nameOf(peer)}."
                }
            }
            val roomName = if (kind == "direct") null else name.trim().ifEmpty { null }
            val (room, pending) = r.create(kind, people.toMap(), roomName, wait = false)
            chainThread.included(w, pending)
            val info = RoomInfo(me, room, kind, "owner", 1, roomName,
                listOf(Member(me, "owner")) + people.map { Member(it.first, "member") }, sinceMs = System.currentTimeMillis())
            withMain {
                replaceRooms(withRoom(rooms, info))
                roomsDue = true
                open(if (kind == "doc") Route.Doc(me, room) else Route.Room(me, room))
            }
            val missed = invite(w, me, room, people, note, doc = kind == "doc")
            when {
                missed.isEmpty() -> if (people.isEmpty()) "Ready." else "Invitation sent."
                else -> missed.joinToString(", ") { nameOf(it) } + (if (missed.size == 1) " has" else " have") +
                    " no inbox: they see it once they add you as a contact."
            }
        }

    /** Tell [people] of room ([owner], [room]), a document if [doc], through their inboxes.
     *  Returns those without one. */
    private fun invite(w: Wallet, owner: Long, room: Long, people: List<Pair<Long, ByteArray>>, note: String,
                       doc: Boolean): List<Long> {
        val missed = mutableListOf<Long>()
        val inbox = Inbox(w)
        for ((acc, pub) in people) {
            if (runCatching { inbox.info(acc) }.getOrNull() == null) {
                missed += acc
                continue
            }
            // Pooled, not waited for: the invitation is a courtesy; membership is the room's.
            runCatching { inbox.invite(acc, pub, owner, room, note.trim(), doc = doc) }.onFailure { missed += acc }
        }
        return missed
    }

    /** The room's state and keys: the ones in memory, else read now (a paid query). */
    private fun stateOf(w: Wallet, owner: Long, room: Long, fresh: Boolean = false): Pair<RoomState, Map<Int, ByteArray>> {
        val k = roomKey(owner, room)
        if (!fresh) states[k]?.let { return it }
        val s = Rooms(w).state(owner, room)
        return (s to s.keys(w.key, Rooms(w).myAcc())).also { states[k] = it }
    }

    /** Write [text] in room ([owner], [room]): kept here at once, sent as a post (one tick in
     *  the pool, two once in a block). */
    fun send(owner: Long, room: Long, text: String) {
        val body = text.trim()
        if (body.isNotEmpty()) send(owner, room, body.toByteArray(Charsets.UTF_8), RoomCrypto.KIND_TEXT)
    }

    /** Save [doc] as the new version of shared document ([owner], [room]): a post of kind doc. */
    fun saveVersion(owner: Long, room: Long, doc: Document) =
        send(owner, room, versionContent(doc), RoomCrypto.KIND_DOC)

    private fun send(owner: Long, room: Long, content: ByteArray, kind: Int) {
        val me = accId ?: return
        if (content.size > RoomCrypto.MAX_CONTENT) {
            notice = "That is ${content.size} bytes; the most is ${RoomCrypto.MAX_CONTENT}."
            return
        }
        val (text, doc) = postFields(kind, content) ?: return
        val msg = ChatMessage(nextLocalId(), owner, room, me, true, text, System.currentTimeMillis(), MsgState.SENDING,
            kind = kind, doc = doc)
        messages = messages + msg
        store.saveMessages(messages)
        markRead(msg.roomKey)
        scope.launch {
            try {
                if (!has(Kit.POSTS)) throw IllegalArgumentException("Create your posts table first: Account → Your tables.")
                // Signed and pooled on the chain thread (nonces in order) …
                val (w, sent) = chainThread.run {
                    val w = wallet()
                    val (s, keys) = stateOf(w, owner, room)
                    w to Rooms(w).post(s, keys, content, kind, msg.timeMs)
                }
                val (post, pending) = sent
                // … in the pool, where the others' apps read it already (one tick) if the dry run
                // took it; then two ticks once a block includes it.
                val txHash = pending.getString("tx_hash")
                val takes = pending.optJSONObject("dry_run")?.optString("status") == "ok"
                updateMessage(msg.localId) { it.copy(post = post, txHash = txHash, state = if (takes) MsgState.POOLED else it.state) }
                val r = withContext(Dispatchers.IO) { w.waitFor(txHash) }
                when (r.optString("status")) {
                    "ok" -> updateMessage(msg.localId) { it.copy(state = MsgState.SENT, height = r.optLong("height").takeIf { h -> h > 0 }) }
                    else -> failed(msg, humanError(r.optString("error")))
                }
                roomsDue = true
            } catch (e: Exception) {
                failed(msg, describe(e))
            }
        }
    }

    /** A post that did not make it: the room's key may have changed meanwhile (read it again). */
    private fun failed(msg: ChatMessage, error: String) {
        updateMessage(msg.localId) { it.copy(state = MsgState.FAILED, error = error) }
        // A document shows its last saved version, not the failed one: say so.
        if (msg.kind == RoomCrypto.KIND_DOC) notice = "The new version was not saved: $error"
        states.remove(msg.roomKey)
        roomsDue = true
    }

    /** Send a message that failed again, as a new post. */
    fun retry(m: ChatMessage) {
        if (m.state != MsgState.FAILED || !m.outgoing) return
        messages = messages.filter { it.localId != m.localId }
        store.saveMessages(messages)
        val content = if (m.kind == RoomCrypto.KIND_DOC) m.document?.let(::versionContent) ?: return
        else m.text.toByteArray(Charsets.UTF_8)
        send(m.owner, m.room, content, m.kind)
    }

    /** Add [ref] to the room (admins): the room gets a new key for all, and they an invitation. */
    fun addMember(owner: Long, room: Long, ref: String) = act("Adding to the ${noun(owner, room)}") { w ->
        val (acc, pub) = resolve(w, ref)
        val (s, keys) = stateOf(w, owner, room, fresh = true)
        require(s.isAdmin) { "Only the ${noun(owner, room)}'s admins can add people." }
        require(s.members.none { it.acc == acc }) { "${nameOf(acc)} is in it already." }
        chainThread.included(w, Rooms(w).add(s, keys, acc, pub))
        val missed = invite(w, owner, room, listOf(acc to pub), "", doc = s.kind == "doc")
        withMain { states.remove(roomKey(owner, room)); roomsDue = true }
        "${nameOf(acc)} added." + if (missed.isNotEmpty()) " They have no inbox: they see it once they add you as a contact." else ""
    }

    /** Remove [acc] from the room (admins): the room gets a new key for those who stay. What they
     *  read before stays read; their own posts stay in their table until their app deletes them. */
    fun removeMember(owner: Long, room: Long, acc: Long) = act("Removing from the ${noun(owner, room)}") { w ->
        val (s, keys) = stateOf(w, owner, room, fresh = true)
        require(s.isAdmin) { "Only the ${noun(owner, room)}'s admins can remove people." }
        chainThread.included(w, Rooms(w).remove(s, keys, acc))
        withMain { states.remove(roomKey(owner, room)); roomsDue = true }
        "${nameOf(acc)} removed."
    }

    /** Make [acc] an admin, or a member again (the owner only). */
    fun setMemberRole(owner: Long, room: Long, acc: Long, admin: Boolean) = act("Changing the role") { w ->
        require(owner == accId) { "Only the ${noun(owner, room)}'s owner can choose its admins." }
        chainThread.included(w, Rooms(w).setRole(room, acc, if (admin) "admin" else "member"))
        withMain { states.remove(roomKey(owner, room)); roomsDue = true }
        if (admin) "${nameOf(acc)} is an admin: they can add and remove people." else "${nameOf(acc)} is a member."
    }

    fun renameRoom(owner: Long, room: Long, name: String) = act("Renaming") { w ->
        val (s, keys) = stateOf(w, owner, room, fresh = true)
        require(s.isAdmin) { "Only the ${noun(owner, room)}'s admins can rename it." }
        chainThread.included(w, Rooms(w).rename(s, keys, name.trim()))
        withMain {
            room(owner, room)?.let { r -> replaceRooms(rooms.map { if (it.key == r.key) it.copy(name = name.trim()) else it }) }
            states.remove(roomKey(owner, room))
        }
        "Renamed."
    }

    /** Leave the room, and delete this account's posts of it from its own table. */
    fun leaveRoom(owner: Long, room: Long) = act("Leaving") { w ->
        chainThread.included(w, Rooms(w).leave(owner, room))
        deleteOwnPosts(w, owner, room)
        withMain { goneHere(owner, room) }
        "You left. Your messages of it are deleted from your table."
    }

    /** Delete the room (the owner). Each member's app deletes its own posts of it when it sees the
     *  room gone (docs/MESSAGING.md §3.5): the room has no right to their tables. */
    fun deleteRoom(owner: Long, room: Long) = act("Deleting the ${noun(owner, room)}") { w ->
        require(owner == accId) { "Only the ${noun(owner, room)}'s owner can delete it." }
        chainThread.included(w, Rooms(w).delete(room))
        deleteOwnPosts(w, owner, room)
        withMain { goneHere(owner, room) }
        "Deleted. Each member's app deletes their own messages of it."
    }

    private suspend fun deleteOwnPosts(w: Wallet, owner: Long, room: Long) {
        if (!has(Kit.POSTS)) return
        runCatching { chainThread.included(w, w.exec(RoomSql.deleteRoomPosts(owner, room))) }
    }

    private fun goneHere(owner: Long, room: Long) {
        val k = roomKey(owner, room)
        replaceRooms(rooms.map { if (it.key == k) it.copy(gone = true) else it })
        states.remove(k)
        route = Route.Home
    }

    /** Forget a room on this phone, with its messages (one that is gone). */
    fun forgetRoom(owner: Long, room: Long) {
        val k = roomKey(owner, room)
        notifier.cancel(k)
        replaceRooms(rooms.filter { it.key != k })
        messages = messages.filter { it.roomKey != k }
        store.saveMessages(messages)
        lastRead = lastRead - k
        store.lastRead = lastRead
        route = Route.Home
    }

    /** A new key for exactly the members, made by an admin's app when the state says one is due
     *  (a member left: MESSAGING.md §3.5). In the background; once per epoch. */
    private fun rekeyRoom(owner: Long, room: Long) {
        scope.launch {
            try {
                val (w, pending) = chainThread.run {
                    val w = wallet()
                    val (s, keys) = stateOf(w, owner, room, fresh = true)
                    if (!s.rekeyNeeded || !s.isAdmin) return@run null
                    w to Rooms(w).rekey(s, keys)
                } ?: return@launch
                chainThread.included(w, pending)
                states.remove(roomKey(owner, room))
                roomsDue = true
            } catch (e: Exception) {
                // Another admin may have done it, or the node failed: the next read says, and
                // this app tries again if one is still due.
                val k = roomKey(owner, room)
                rekeyed.removeAll { it.startsWith("$k@") }
            }
        }
    }

    // profile and data -------------------------------------------------------------------------------

    /** The levels of this account's own profile on the chain: (public, contacts level, its
     *  epoch, the contacts that hold its key), or null if it has none. */
    private fun ownProfile(w: Wallet, me: Long): SharedProfile? {
        var public = JSONObject()
        var level1: Pair<Int, ByteArray>? = null
        val lookups = HashSet<String>()
        for (r in w.readOnly(Sharing.profileReadSql(me))) {
            val b = r.bytes(3) ?: continue
            if (r.optString(0) == "p") {
                if (r.getInt(1) == 0) public = runCatching { JSONObject(String(b, Charsets.UTF_8)) }.getOrDefault(JSONObject())
                else level1 = r.getInt(2) to b
            } else if (b.size >= 16) lookups += b.copyOfRange(0, 16).toHex()
        }
        val (epoch, body) = level1 ?: (0 to null)
        if (public.length() == 0 && body == null) return null
        val c = body?.let { runCatching { Sharing.openProfile(Sharing.profileKey(w.key, epoch), me, epoch, it) }.getOrNull() } ?: JSONObject()
        val readers = contacts.filter { ct ->
            runCatching { Sharing.profileShare(w.key, ct.pub.hexToBytes(), epoch).first.toHex() in lookups }.getOrDefault(false)
        }.map { it.accId }
        return SharedProfile(public.optString("name"), public.optString("about"), c.optString("name"), c.optString("about"),
            readers, epoch, onChain = true)
    }

    /** This account's items on the chain, with the contacts each is shared with. */
    private fun ownItems(w: Wallet, me: Long): List<MyItem> {
        val rows = mutableListOf<Triple<ByteArray, Int, ByteArray>>()
        val lookups = HashSet<String>()
        for (r in w.readOnly(Sharing.itemsReadSql(me))) {
            val id = r.bytes(1) ?: continue
            if (r.optString(0) == "i") r.bytes(3)?.let { rows += Triple(id, r.getInt(2), it) } else lookups += id.toHex()
        }
        return Sharing.myItems(w.key, me, rows).map { it ->
            val readers = contacts.filter { ct ->
                runCatching { Sharing.itemShare(w.key, ct.pub.hexToBytes(), it.id, it.version).first.toHex() in lookups }.getOrDefault(false)
            }.map { it.accId }
            MyItem.of(it, readers)
        }
    }

    /** Read the Data tab's contents from the chain (free reads): this account's profile and
     *  items, and what its contacts share with it. Asked while a read runs (the contacts came, a
     *  table was made), it reads again after. */
    fun loadData() {
        if (accId != null) dataLoad.request()
    }

    private suspend fun readData() {
        val me = accId ?: return
        dataLoading = true
        try {
            val cs = contacts
            val got = chainThread.run {
                val w = wallet()
                val sh = Shared(w)
                val own = if (has(Kit.PROFILE)) ownProfile(w, me) else null
                val mine = if (has(Kit.DATA)) ownItems(w, me) else null
                val shared = cs.flatMap { c ->
                    runCatching { sh.itemsOf(c.accId, c.pub.hexToBytes()).map { SharedItem(c.accId, it) } }.getOrDefault(emptyList())
                }
                val profs = cs.mapNotNull { c ->
                    runCatching { sh.profileOf(c.accId, c.pub.hexToBytes()) }.getOrNull()?.takeIf { it.length() > 0 }?.let { c.accId to it }
                }.toMap()
                listOf(own, mine, shared, profs)
            }
            @Suppress("UNCHECKED_CAST")
            run {
                (got[0] as SharedProfile?)?.let { if (sharedProfile.onChain) keepSharedProfile(it) }
                (got[1] as List<MyItem>?)?.let { chain ->
                    val pending = items.filter { !it.onChain && chain.none { c -> c.id == it.id && c.version >= it.version } }
                    keepItems(chain.filter { c -> pending.none { it.id == c.id } } + pending)
                }
                sharedWithMe = got[2] as List<SharedItem>
                profiles = profiles + (got[3] as Map<Long, JSONObject>)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notice = describe(e)
        } finally {
            dataLoading = false
        }
    }

    /** Read the profiles of accounts that are not contacts, for their names (free reads). */
    private fun loadProfiles(accs: List<Long>) {
        scope.launch {
            val got = runCatching {
                chainThread.run {
                    val w = wallet()
                    accs.mapNotNull { a ->
                        runCatching {
                            val pub = w.api.account(a.toString())?.getString("pub")?.hexToBytes() ?: return@runCatching null
                            Shared(w).profileOf(a, pub).takeIf { it.length() > 0 }?.let { a to it }
                        }.getOrNull()
                    }.toMap()
                }
            }.getOrDefault(emptyMap())
            if (got.isNotEmpty()) profiles = profiles + got
        }
    }

    private fun keepSharedProfile(p: SharedProfile) {
        sharedProfile = p
        store.sharedProfile = p
    }

    private fun keepItems(xs: List<MyItem>) {
        items = xs
        store.saveItems(xs)
    }

    private fun pubsOf(accs: Collection<Long>): List<ByteArray> = accs.mapNotNull { a -> contacts.firstOrNull { it.accId == a }?.pub?.hexToBytes() }

    /**
     * Write the public and contacts levels of the profile: [readers] (contacts) get the contacts
     * level's key. Always a new epoch, after the chain's: a contact left out reads only what it
     * read before (docs/MESSAGING.md §4).
     */
    fun saveSharedProfile(publicName: String, publicAbout: String, contactsName: String, contactsAbout: String,
                          readers: List<Long>) = act("Saving your profile") { w ->
        require(has(Kit.PROFILE)) { "Create your profile table first: Account → Your tables." }
        val me = Rooms(w).myAcc()
        val chainEpoch = ownProfile(w, me)?.epoch ?: 0
        val p = SharedProfile(publicName.trim(), publicAbout.trim(), contactsName.trim(), contactsAbout.trim(),
            readers.filter { r -> contacts.any { it.accId == r } }, maxOf(chainEpoch, sharedProfile.epoch) + 1, onChain = false)
        withMain { keepSharedProfile(p) }
        chainThread.included(w, Shared(w).writeProfile(me, p.publicJson(), p.contactsJson(), p.epoch, pubsOf(p.readers)))
        withMain { keepSharedProfile(p.copy(onChain = true)) }
        "Profile saved: public for everyone" + if (p.readers.isEmpty()) "." else ", the rest for ${p.readers.size} contact" +
            (if (p.readers.size == 1) "." else "s.")
    }

    /** Store a document ([doc]: text, a picture or a file) or a link ([url]), a new version of
     *  [old] if given, shared read-only with [readers] (contacts). Those left out of a new version
     *  cannot read it. */
    fun saveItem(old: MyItem?, kind: String, title: String, doc: Document?, url: String, readers: List<Long>) =
        act("Saving") { w ->
            require(has(Kit.DATA)) { "Create your data table first: Account → Your tables." }
            val me = Rooms(w).myAcc()
            val id = old?.id ?: Sharing.newItemId().toHex()
            val item = MyItem.of(id, (old?.version ?: 0) + 1, kind, title.trim(), doc, url.trim(),
                readers.filter { r -> contacts.any { it.accId == r } }, System.currentTimeMillis(), onChain = false)
            withMain { keepItems(items.filter { it.id != id } + item) }
            val oldShares = old?.let { listOf(it.version to pubsOf(it.readers)) } ?: emptyList()
            chainThread.included(w, Shared(w).putItem(me, id.hexToBytes(), item.version, item.content(), pubsOf(item.readers),
                oldShares, data = item.data()))
            withMain { keepItems(items.map { if (it.id == id && it.version == item.version) it.copy(onChain = true) else it }) }
            "Saved" + if (item.readers.isEmpty()) "." else ", shared with ${item.readers.size}."
        }

    fun deleteItem(item: MyItem) = act("Deleting") { w ->
        chainThread.included(w, Shared(w).deleteItem(item.id.hexToBytes(), listOf(item.version to pubsOf(item.readers))))
        withMain { keepItems(items.filter { it.id != item.id }) }
        "Deleted."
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

    /** A busy action: on the chain thread, except while it waits for a block
     *  ([ChainThread.included]); its result or error shows as a notice. */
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

    private suspend fun withMain(f: () -> Unit) = withContext(Dispatchers.Main) { f() }
    private suspend fun <T> onMain(f: () -> T): T = withContext(Dispatchers.Main) { f() }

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
        "may not write to this inbox" in error -> "This account does not accept your requests."
        "too many stored messages" in error -> "This inbox holds too many of your requests; wait until they are read."
        "is not a member" in error -> "You are not in this chat (any more)."
        "epoch" in error && "key" in error -> "The chat has a new key: try again."
        "send(bytea) does not exist" in error || "permission denied for schema" in error ||
            Regex("schema \"?schema_\\d+\"? does not exist").containsMatchIn(error) -> "This account does not have that table."
        else -> error
    }

    companion object {
        /** Look for (better) nodes again when the app comes back after this long. */
        const val RESEARCH_EVERY_MS = 10 * 60_000L
        /** Read the contacts on the chain again after a failure. */
        const val VAULT_RETRY_MS = 60_000L
        /** The writer's clean-up of posts of rooms it is no longer in, at most this often. */
        const val CLEAN_UP_EVERY_MS = 24 * 3_600_000L
        /** Owners without the rooms kit are asked again after this long. */
        const val WITHOUT_ROOMS_RETRY_MS = 30 * 60_000L
        /** Rooms whose pool the app reads when told of a post: the most recent. */
        const val MAX_POOL_ROOMS = 20
    }
}

/** What the app calls each table (kit). */
fun kitLabel(k: Kit): String = when (k) {
    Kit.INBOX -> "Inbox"
    Kit.POSTS -> "Posts table"
    Kit.ROOMS -> "Rooms table"
    Kit.PROFILE -> "Profile table"
    Kit.DATA -> "Data table"
}

/** What each table is for, in a line. */
fun kitPurpose(k: Kit): String = when (k) {
    Kit.INBOX -> "Others send you contact requests and invitations"
    Kit.POSTS -> "Your messages, in every chat: you need it to write"
    Kit.ROOMS -> "The chats and shared documents you start"
    Kit.PROFILE -> "Your name and about: public, and for chosen contacts"
    Kit.DATA -> "Your notes, documents and links, shared read-only"
}
