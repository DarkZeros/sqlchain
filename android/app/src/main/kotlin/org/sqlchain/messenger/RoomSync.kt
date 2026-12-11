package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Inbox
import org.sqlchain.core.PooledPost
import org.sqlchain.core.RoomCrypto
import org.sqlchain.core.RoomEntry
import org.sqlchain.core.RoomRef
import org.sqlchain.core.RoomSql
import org.sqlchain.core.RoomState
import java.time.OffsetDateTime

/*
 * Chats are rooms (docs/MESSAGING.md §3): each message stays in its writer's posts table, and the
 * room's owner keeps pointers to them. The app learns which rooms it is in from my_rooms() of the
 * owners it knows (itself, its contacts, the rooms it is in: one paid query for all), and reads a
 * room's state and history only when that list says it changed: new posts (last_seq) or a new key
 * (epoch: members added or removed). Posts in the pool show before their block (a free read).
 * GET /events tells the app when an owner's room tables change, or a post comes into the pool.
 */

/** What [updateRooms] found: the rooms as they are now, the rooms to read (their state and
 *  history), and the rooms that are gone since (their keys). */
data class RoomsUpdate(val rooms: List<RoomInfo>, val toRead: List<RoomRef>, val gone: List<String>)

/**
 * The rooms this phone knows ([known]) after my_rooms() of some owners answered ([answered]:
 * owner → its rooms this account is in; an owner left out did not answer, and its rooms stay as
 * they were). A room listed is new, or changed if its history grew past what was downloaded, its
 * epoch moved (members added or removed) or this account's role changed: it is to be read. A
 * room known here that its owner no longer lists is gone: deleted, or this account removed or
 * left.
 */
fun updateRooms(known: List<RoomInfo>, answered: Map<Long, List<RoomRef>>, now: Long): RoomsUpdate {
    val listed = answered.values.flatten().associateBy { roomKey(it.owner, it.room) }
    val out = mutableListOf<RoomInfo>()
    val toRead = mutableListOf<RoomRef>()
    val gone = mutableListOf<String>()
    for (r in known) {
        val ref = listed[r.key]
        when {
            ref != null -> {
                if (r.gone || ref.lastSeq > r.readSeq || ref.epoch != r.epoch || ref.role != r.role) toRead += ref
                out += r.copy(kind = ref.kind, role = ref.role, lastSeq = maxOf(r.lastSeq, ref.lastSeq), gone = false)
            }
            r.owner in answered && !r.gone -> {
                gone += r.key
                out += r.copy(gone = true)
            }
            else -> out += r
        }
    }
    val have = known.mapTo(HashSet()) { it.key }
    for ((key, ref) in listed) {
        if (key in have) continue
        out += RoomInfo(ref.owner, ref.room, ref.kind, ref.role, epoch = 0, lastSeq = ref.lastSeq, sinceMs = now)
        toRead += ref
    }
    return RoomsUpdate(out, toRead, gone)
}

/** [rooms] with room [r], made here, unless the sync listed it first while its block came: the
 *  sync's keeps what it read (a room is listed once: its key is the list's). */
fun withRoom(rooms: List<RoomInfo>, r: RoomInfo): List<RoomInfo> = if (rooms.any { it.key == r.key }) rooms else rooms + r

/** [r] with what its state says: its members, epoch, this account's role, and its name ([name],
 *  from its metadata, null if it has none this member can read). */
fun applyState(r: RoomInfo, state: RoomState, name: String?): RoomInfo = r.copy(
    kind = state.kind, role = state.role, epoch = state.epoch, name = name,
    members = state.members.map { Member(it.acc, it.role) }, lastSeq = maxOf(r.lastSeq, state.lastSeq), gone = false,
)

/**
 * A room's history ([entries], read from room_read with their bodies) merged into the messages
 * ([existing], returned with the changes). An entry of a message the phone has (the same author
 * and post: sent from here, or read from the pool) completes it: its place, its block, and
 * whether it was deleted or cannot be read. The others are new, from [firstLocalId] on: this
 * account's own ([me]) count as sent (another phone wrote them, or a restore brings them back).
 */
fun mergeEntries(
    existing: List<ChatMessage>, owner: Long, room: Long, me: Long, entries: List<RoomEntry>, firstLocalId: Long, now: Long,
): List<ChatMessage> {
    if (entries.isEmpty()) return existing
    val out = existing.toMutableList()
    val index = HashMap<Pair<Long, Long>, Int>()
    out.forEachIndexed { i, m -> if (m.owner == owner && m.room == room && m.post != 0L) index[m.author to m.post] = i }
    var localId = firstLocalId
    for (e in entries.sortedBy { it.seq }) {
        val m = e.message
        // A document's version holds a document: one that does not is not readable.
        val fields = m?.let { postFields(it.kind, it.content) }
        val state = when {
            e.deleted -> MsgState.DELETED
            m == null || fields == null -> MsgState.UNREADABLE
            e.author == me -> MsgState.SENT
            else -> MsgState.RECEIVED
        }
        val error = when {
            state != MsgState.UNREADABLE -> null
            m != null -> "not a document"
            else -> e.status.removePrefix("unreadable: ")
        }
        val i = index[e.author to e.post]
        if (i != null) {
            val old = out[i]
            out[i] = old.copy(
                seq = e.seq, height = e.height, state = state, error = error,
                text = fields?.first ?: old.text, doc = if (fields != null) fields.second else old.doc,
                kind = m?.kind ?: old.kind, txHash = old.txHash,
            )
        } else {
            val time = m?.sentMs ?: parseTime(e.at) ?: now
            out += ChatMessage(
                localId++, owner, room, e.author, e.author == me, fields?.first ?: "", time, state, e.post, e.seq, e.height, error,
                kind = m?.kind ?: RoomCrypto.KIND_TEXT, doc = fields?.second,
            )
            index[e.author to e.post] = out.size - 1
        }
    }
    return out
}

/**
 * Posts to room ([owner], [room]) read from the pool (Rooms.pooled: only members' posts, signed
 * with their keys), added to [existing] as POOLED from [firstLocalId] on: shown before their
 * block. Left out: those the phone has (the same author and post, or the same transaction), and
 * this account's own: they are in the messages since they were sent.
 */
fun mergePooledPosts(
    existing: List<ChatMessage>, owner: Long, room: Long, me: Long, pooled: List<PooledPost>, firstLocalId: Long,
): List<ChatMessage> {
    val have = existing.filter { it.owner == owner && it.room == room }.mapTo(HashSet()) { it.author to it.post }
    val txs = existing.mapNotNullTo(HashSet()) { it.txHash }
    var localId = firstLocalId
    val new = pooled.filter { it.author != me && (it.author to it.post) !in have && it.txHash !in txs }
        .distinctBy { it.txHash }
        .mapNotNull { p ->
            val (text, doc) = postFields(p.message.kind, p.message.content) ?: return@mapNotNull null
            ChatMessage(localId++, owner, room, p.author, false, text, p.message.sentMs, MsgState.POOLED, p.post,
                txHash = p.txHash, kind = p.message.kind, doc = doc)
        }
    return if (new.isEmpty()) existing else existing + new
}

/**
 * A post from someone else read from the pool that the pool no longer lists, once the node said
 * what became of its transaction [txHash]: [entry] is its log entry once a block has it, null if
 * the node no longer has it. In a block and done, it is received (the room's history then gives
 * its place). Refused in its block (the writer removed meanwhile), or dropped, it is taken away.
 */
fun settlePooledPost(existing: List<ChatMessage>, txHash: String, entry: JSONObject?): List<ChatMessage> {
    val i = existing.indexOfFirst { !it.outgoing && it.state == MsgState.POOLED && it.txHash == txHash }
    if (i < 0) return existing
    return if (entry != null && entry.optString("status") == "ok") {
        existing.toMutableList().also { it[i] = it[i].copy(state = MsgState.RECEIVED, height = entry.optLong("height").takeIf { h -> h > 0 }) }
    } else {
        existing.filterIndexed { j, _ -> j != i }
    }
}

/** The owners whose rooms to ask for: this account (if it has the rooms kit), its contacts, the
 *  owners of the rooms it is in, and those that invited it; less those known to have no rooms
 *  kit ([without]), asked again only now and then. */
fun ownersToCheck(me: Long, ownRooms: Boolean, contacts: List<Contact>, rooms: List<RoomInfo>,
                  requests: List<Request>, without: Set<Long>): Set<Long> {
    val all = sortedSetOf<Long>()
    if (ownRooms) all += me
    contacts.forEach { all += it.accId }
    rooms.filter { !it.gone }.forEach { all += it.owner }
    requests.mapNotNullTo(all) { it.owner }
    return all - without
}

/** The tables GET /events follows ([org.sqlchain.core.Api.events]): each owner's room tables,
 *  whose changes say that a room of theirs may have changed. At most [MAX_EVENT_TABLES]. */
fun eventTables(owners: Collection<Long>): List<String> =
    owners.sorted().flatMap { o -> ROOM_TABLES.map { "schema_$o.$it" } }.take(MAX_EVENT_TABLES)

private val ROOM_TABLES = listOf("rooms", "members", "room_log")
const val MAX_EVENT_TABLES = 256
const val MAX_EVENT_CONTAINS = 64

/** What GET /events looks for in pooled transactions: requests to this account's inbox, and
 *  posts to the rooms it is in (the most recent first), at most [MAX_EVENT_CONTAINS]. */
fun eventContains(me: Long, hasInbox: Boolean, rooms: List<RoomInfo>, lastActivity: (String) -> Long): List<String> {
    val out = mutableListOf<String>()
    if (hasInbox) out += Inbox.sendCall(me)
    rooms.filter { !it.gone }.sortedByDescending { lastActivity(it.key) }
        .forEach { if (out.size < MAX_EVENT_CONTAINS) out += RoomSql.poolFilter(it.owner, it.room) }
    return out
}

/** The others in room [r], for its title: members less [me]. */
fun othersIn(r: RoomInfo, me: Long?): List<Long> = r.members.map { it.acc }.filter { it != me }

/** What a room is called: its name, else (a direct chat) the other member's, else the first members'. */
fun roomTitle(r: RoomInfo, me: Long?, nameOf: (Long) -> String): String {
    r.name?.takeIf { it.isNotBlank() }?.let { return it }
    val others = othersIn(r, me)
    return when {
        r.kind == "direct" && others.isNotEmpty() -> nameOf(others.first())
        r.kind == "direct" && r.owner != me -> nameOf(r.owner)
        others.isEmpty() -> when (r.kind) {
            "doc" -> "Untitled document"
            else -> "Group #${r.room.toString().takeLast(4)}"
        }
        else -> others.take(3).joinToString(", ") { nameOf(it) } + if (others.size > 3) " +${others.size - 3}" else ""
    }
}

/** This account's direct chat with [peer], if there is one (either may own it). */
fun directRoomWith(rooms: List<RoomInfo>, me: Long, peer: Long): RoomInfo? = rooms.firstOrNull { r ->
    !r.gone && r.kind == "direct" && r.members.map { it.acc }.toSet() == setOf(me, peer)
}

/** A row of the chat list: a room, its last message (if any), and how many are unread. */
data class ChatRow(val room: RoomInfo, val title: String, val last: ChatMessage?, val unread: Int) {
    val activityMs: Long get() = last?.timeMs ?: room.sinceMs
}

fun chatRows(rooms: List<RoomInfo>, messages: List<ChatMessage>, lastRead: Map<String, Long>, title: (RoomInfo) -> String,
             kinds: Set<String> = setOf("direct", "group")): List<ChatRow> {
    val byRoom = messages.groupBy { it.roomKey }
    return rooms.filter { it.kind in kinds }.map { r ->
        val ms = byRoom[r.key].orEmpty()
        val read = lastRead[r.key] ?: 0
        ChatRow(r, title(r), ms.maxByOrNull { it.localId },
            ms.count { !it.outgoing && it.localId > read && it.state != MsgState.DELETED })
    }.sortedByDescending { it.activityMs }
}

/** A shared document's current version: its latest version that can be read. */
fun latestVersion(messages: List<ChatMessage>, key: String): ChatMessage? =
    messages.filter { it.roomKey == key && it.kind == RoomCrypto.KIND_DOC && (it.state != MsgState.DELETED && it.state != MsgState.UNREADABLE && it.state != MsgState.FAILED) }
        .maxWithOrNull(compareBy<ChatMessage>({ it.seq ?: Long.MAX_VALUE }, { it.localId }))

private fun parseTime(at: String): Long? =
    runCatching { OffsetDateTime.parse(at.replace(' ', 'T')).toInstant().toEpochMilli() }.getOrNull()
