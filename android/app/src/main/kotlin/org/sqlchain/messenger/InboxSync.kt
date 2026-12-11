package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Message
import org.sqlchain.core.MessageV1
import org.sqlchain.core.Pooled
import org.sqlchain.core.Received
import org.sqlchain.core.toHex
import java.time.OffsetDateTime

/*
 * The inbox (docs/MESSAGING.md §1) brings requests and invitations, not conversations: those are
 * rooms (RoomSync.kt). Receiving (docs/ANDROID.md §6): requests are read from the pool first,
 * before their block, and completed by their inbox row once a block has them. Downloaded inbox rows are saved on the phone
 * before the cursor moves past them, and deleted from the chain only later: after the delay chosen
 * in Account → Inbox. Until then the recovery words bring them back on another phone.
 */

const val NEVER = -1L

/** How often the app asks its node for the status and for new messages (a free read of the log;
 *  a paid fetch when the log shows one, and every 5 minutes anyway). */
val CHECK_INTERVALS = listOf(5_000L, 10_000L, 30_000L, 60_000L, 300_000L)
const val DEFAULT_CHECK_EVERY_MS = 10_000L

fun checkIntervalLabel(ms: Long): String = when {
    ms == 60_000L -> "Every minute"
    ms % 60_000L == 0L -> "Every ${ms / 60_000} minutes"
    else -> "Every ${ms / 1000} s"
}

/** While the node tells the app what changes as it happens (GET /events, "live"), the app asks
 *  at most once a minute: an event has it ask at once. */
const val LIVE_CHECK_EVERY_MS = 60_000L

/** Off screen, while the background service runs (MessageService), the app asks at most this
 *  often: an event has it ask at once, and without events (an older node) a message waits until
 *  then. */
const val BACKGROUND_CHECK_EVERY_MS = 5 * 60_000L

fun syncEveryMs(checkEveryMs: Long, live: Boolean, onScreen: Boolean = true): Long = when {
    !onScreen -> maxOf(checkEveryMs, BACKGROUND_CHECK_EVERY_MS)
    live -> maxOf(checkEveryMs, LIVE_CHECK_EVERY_MS)
    else -> checkEveryMs
}

/** Paid downloads without a hint from the log, to catch messages the hint cannot see: this often,
 *  and only on screen. Off screen the app downloads when the log or an event says so. */
const val FULL_FETCH_EVERY_MS = 5 * 60_000L

fun timedFetchDue(onScreen: Boolean, sinceLastMs: Long): Boolean = onScreen && sinceLastMs > FULL_FETCH_EVERY_MS

/** The keep-alive line the app asks its node for while listening ([org.sqlchain.core.Api.events]):
 *  the node's own (every 15 s) on screen; off screen every [BACKGROUND_PING_S] s, as each line
 *  wakes the phone's radio. */
const val BACKGROUND_PING_S = 60

fun listenPingS(onScreen: Boolean): Int? = if (onScreen) null else BACKGROUND_PING_S

/** A node without GET /events (older than it) is asked again after this long. */
const val NO_EVENTS_RETRY_MS = 10 * 60_000L

/** The pause before listening to the node again, after [failures] lost or refused connections
 *  in a row: a second, doubling up to a minute. */
fun listenRetryMs(failures: Int, unsupported: Boolean): Long =
    if (unsupported) NO_EVENTS_RETRY_MS else minOf(60_000L, 1_000L shl minOf(failures, 6))
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS

/** The delays offered, and the default. */
val DELETE_DELAYS = listOf(0L, HOUR_MS, DAY_MS, 7 * DAY_MS, 30 * DAY_MS, NEVER)
const val DEFAULT_DELETE_AFTER_MS = DAY_MS

/** The inbox (version 1.1) refuses a sender with max_pending (10) stored requests, and everyone
 *  once it stores max_total (100): delete before either. */
const val DELETE_AT_PER_SENDER = 8
const val DELETE_AT_TOTAL = 80

fun deleteDelayLabel(ms: Long): String = when (ms) {
    NEVER -> "Never"
    0L -> "Right after download"
    HOUR_MS -> "After 1 hour"
    DAY_MS -> "After 1 day"
    else -> if (ms % DAY_MS == 0L) "After ${ms / DAY_MS} days" else "After ${ms / HOUR_MS} hours"
}

/** An inbox row downloaded and saved on this phone, still on the chain. */
data class Downloaded(val id: Long, val sender: Long, val atMs: Long)

/**
 * The highest inbox id to delete now (one `DELETE … WHERE id <= n`), or null: rows downloaded
 * at least [delayMs] ago; all of them if one sender has [DELETE_AT_PER_SENDER] rows stored, or
 * all senders [DELETE_AT_TOTAL], so that the inbox keeps taking requests. Never with [NEVER].
 */
fun deletionDue(rows: List<Downloaded>, delayMs: Long, now: Long): Long? {
    if (delayMs == NEVER || rows.isEmpty()) return null
    if (rows.size >= DELETE_AT_TOTAL || rows.groupingBy { it.sender }.eachCount().values.any { it >= DELETE_AT_PER_SENDER }) {
        return rows.maxOf { it.id }
    }
    return rows.filter { now - it.atMs >= delayMs }.maxOfOrNull { it.id }
}

/** What a downloaded or pooled inbox message says: a request to be a contact (its note), or an
 *  invitation to a room ([owner], [room], a note), a document if [doc]. Null [error]: readable. */
data class RequestContent(
    val text: String, val owner: Long? = null, val room: Long? = null, val error: String? = null, val doc: Boolean = false,
)

fun requestContent(m: Message?, problem: String?): RequestContent = when {
    m == null || problem != null -> RequestContent("", error = problem ?: "unreadable")
    m.kind == MessageV1.KIND_INVITE || m.kind == MessageV1.KIND_INVITE_DOC -> try {
        val (owner, room, note) = MessageV1.parseInvite(m.content)
        RequestContent(note, owner, room, doc = m.kind == MessageV1.KIND_INVITE_DOC)
    } catch (e: Exception) {
        RequestContent("", error = "a malformed invitation")
    }
    m.kind == MessageV1.KIND_TEXT -> RequestContent(m.text)
    else -> RequestContent("", error = "a message of an unknown kind (${m.kind})")
}

/**
 * Downloaded inbox rows merged into the requests ([existing], returned with the changes). A row
 * of a request first read from the pool (the same sender and body) completes it: its inbox id.
 * A row the phone has already (a download repeated because the app stopped before it moved its
 * cursor) adds nothing. The others are new requests, from [firstLocalId] on.
 */
fun mergeReceived(got: List<Received>, existing: List<Request>, firstLocalId: Long, now: Long): List<Request> {
    val have = existing.mapNotNullTo(HashSet()) { it.inboxId }
    val out = existing.toMutableList()
    var localId = firstLocalId
    for (r in got) {
        if (r.id in have) continue
        val pooled = out.indexOfFirst { it.inboxId == null && it.bodyHash != null && it.bodyHash == r.bodyHash && it.sender == r.senderAcc }
        if (pooled >= 0) {
            out[pooled] = out[pooled].copy(state = MsgState.RECEIVED, inboxId = r.id)
            continue
        }
        val c = requestContent(r.message, r.problem)
        val time = r.message?.sentMs?.takeIf { r.ok }
            ?: runCatching { OffsetDateTime.parse(r.sentAt.replace(' ', 'T')).toInstant().toEpochMilli() }.getOrDefault(now)
        out += Request(
            localId = localId++, sender = r.senderAcc, senderPub = r.senderPub?.toHex() ?: "", text = c.text, timeMs = time,
            state = if (c.error == null) MsgState.RECEIVED else MsgState.UNREADABLE, owner = c.owner, room = c.room,
            inboxId = r.id, bodyHash = r.bodyHash, error = c.error, doc = c.doc,
        )
    }
    return out
}

/**
 * Requests read from the pool (docs/ANDROID.md §6), added to [existing] as POOLED, from
 * [firstLocalId] on: shown at once, before their block. Left out: those the phone has already
 * (the same transaction, or the same sender and body brought by a block), and those [accepts]
 * refuses: the inbox would refuse them in their block (a blocked sender, or one not allowed while
 * the inbox takes contacts only), or the sender's key is not the one kept for that contact.
 */
fun mergePooled(pooled: List<Pooled>, existing: List<Request>, firstLocalId: Long, accepts: (Pooled) -> Boolean): List<Request> {
    val txs = existing.mapNotNullTo(HashSet()) { it.txHash }
    val bodies = existing.mapNotNullTo(HashSet()) { r -> r.bodyHash?.let { r.sender to it } }
    var localId = firstLocalId
    val new = pooled.filter { it.txHash !in txs && (it.senderAcc to it.bodyHash) !in bodies && accepts(it) }
        .distinctBy { it.txHash }
        .map { p ->
            val c = requestContent(p.message, null)
            Request(localId++, p.senderAcc, p.senderPub.toHex(), c.text, p.message.sentMs,
                if (c.error == null) MsgState.POOLED else MsgState.UNREADABLE, c.owner, c.room,
                txHash = p.txHash, bodyHash = p.bodyHash, error = c.error, doc = c.doc)
        }
    return if (new.isEmpty()) existing else existing + new
}

/** Whether the inbox takes a message from account [acc], as the app knows its rules: blocked
 *  contacts never; others when the inbox is [open] or they are allowed. */
fun inboxAccepts(acc: Long, contacts: List<Contact>, open: Boolean): Boolean {
    val allowed = contacts.firstOrNull { it.accId == acc }?.allowed
    return allowed ?: open
}

/**
 * A request read from the pool that the pool no longer lists, once the node said what became of
 * its transaction [txHash]: [entry] is its log entry once a block has it, null if the node no
 * longer has it (dropped). In a block and delivered, it is received. Refused in its block, or
 * dropped, it never reached the inbox and is taken away.
 */
fun settlePooled(existing: List<Request>, txHash: String, entry: JSONObject?): List<Request> {
    val i = existing.indexOfFirst { it.state == MsgState.POOLED && it.txHash == txHash }
    if (i < 0) return existing
    return if (entry != null && entry.optString("status") == "ok") {
        existing.toMutableList().also { it[i] = it[i].copy(state = MsgState.RECEIVED) }
    } else {
        existing.filterIndexed { j, _ -> j != i }
    }
}

/*
 * Notifications (Notifier.kt): a room's new messages and new requests, also while the app is
 * closed, as long as the background service keeps the app in touch with its node (MessageService).
 */

/** Whether the background service should run: a key, and notifications on in the app and allowed
 *  by Android. */
fun backgroundWanted(hasKey: Boolean, notificationsOn: Boolean, allowed: Boolean): Boolean =
    hasKey && notificationsOn && allowed

/**
 * The rooms to notify of (their keys): those with messages from others new in [after] (not in
 * [before]), unless the app shows them: on screen, the chat list or that room.
 */
fun roomsToNotify(before: List<ChatMessage>, after: List<ChatMessage>, onScreen: Boolean, route: Route): Set<String> {
    val had = before.mapTo(HashSet()) { it.localId }
    return after.asSequence()
        .filter { !it.outgoing && it.localId !in had && it.state != MsgState.DELETED }
        .map { it.roomKey }
        .filter { key -> !(onScreen && (route == Route.Home || onRoute(route) == key)) }
        .toSet()
}

/** The room (key) [route] shows: a chat or a shared document; null for the other screens. */
fun onRoute(route: Route): String? = when (route) {
    is Route.Room -> route.key
    is Route.Doc -> route.key
    else -> null
}

/** What a room's notification lists: messages from others after [lastRead] (local ids), the last
 *  [max] of them, oldest first. */
fun unreadIn(messages: List<ChatMessage>, key: String, lastRead: Long, max: Int = 8): List<ChatMessage> =
    messages.filter { it.roomKey == key && !it.outgoing && it.localId > lastRead && it.state != MsgState.DELETED }
        .sortedBy { it.localId }.takeLast(max)

/** Requests to notify of: unanswered ones new in [after], unless the app is on screen at home
 *  (where the chat list shows them). */
fun requestsToNotify(before: List<Request>, after: List<Request>, onScreen: Boolean, route: Route): List<Request> {
    if (onScreen && route == Route.Home) return emptyList()
    val had = before.mapTo(HashSet()) { it.localId }
    return after.filter { !it.answered && it.localId !in had }
}
