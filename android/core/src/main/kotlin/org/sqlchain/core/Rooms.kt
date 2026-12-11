package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom

/** A decrypted post (docs/MESSAGING.md §3.3). */
class Post(val epoch: Int, val kind: Int, val sentMs: Long, val content: ByteArray) {
    val text: String get() = String(content, Charsets.UTF_8)
    /** A post of kind [RoomCrypto.KIND_DOC]: a version of a shared document. */
    val document: Document get() = Document.decode(content)
}

/**
 * The room formats of messaging v1.1 (docs/MESSAGING.md §3.3; reference: sqlchaind/rooms.py):
 *
 *     wrapped   = 0x11 || ephemeral_pub (33) || nonce (12) || AES-256-GCM(k, room_key (32), aad)     (94)
 *     k         = HKDF-SHA256(x of ECDH(ephemeral, member_pub), salt = ephemeral_pub || member_pub,
 *                             info = "SQLCHAIN/roomkey/v1.1", 32)
 *     aad       = "SQLCHAIN/roomkey/v1.1" || int8 owner || int8 room || uint32 epoch || int8 member
 *
 *     body      = 0x11 || uint32 epoch || nonce (12) || AES-256-GCM(room_key[epoch], plaintext, aad)
 *     aad       = "SQLCHAIN/post/v1.1" || int8 owner || int8 room || uint32 epoch || int8 author || int8 post
 *     plaintext = kind (1) || int8 sent_ms || uint32 length || content || zeros, to one of [BUCKETS]
 */
object RoomCrypto {
    const val VERSION = 0x11
    const val KIND_META = 0
    const val KIND_TEXT = 1
    const val KIND_DOC = 2
    val BUCKETS = intArrayOf(256, 512, 1024, 2048, 4096, 8192, 16384, 30720)
    const val HEADER = 1 + 4 + 12
    const val TAG = 16
    const val INNER = 1 + 8 + 4
    val MAX_CONTENT = BUCKETS.last() - HEADER - TAG - INNER
    const val WRAP_SIZE = 1 + 33 + 12 + 32 + TAG
    private val WRAP_INFO = "SQLCHAIN/roomkey/v1.1".toByteArray(Charsets.US_ASCII)
    private val POST_INFO = "SQLCHAIN/post/v1.1".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    fun newRoomKey(): ByteArray = Aead.randomBytes(32)

    /** A random id for a new post or room: positive, 63 bits. */
    fun newId(): Long = (random.nextLong() and Long.MAX_VALUE).let { if (it == 0L) 1L else it }

    private fun wrapAad(owner: Long, room: Long, epoch: Int, member: Long) =
        WRAP_INFO + ByteBuffer.allocate(28).putLong(owner).putLong(room).putInt(epoch).putLong(member).array()

    /** The room key of [epoch] encrypted for account [member] (key [memberPub]). [ephemeral] and
     *  [nonce] are given only by test vectors. */
    fun wrapKey(
        memberPub: ByteArray, owner: Long, room: Long, epoch: Int, member: Long, roomKey: ByteArray,
        ephemeral: Key = Key.random(), nonce: ByteArray = Aead.randomBytes(12),
    ): ByteArray {
        if (roomKey.size != 32 || memberPub.size != 33) throw CryptoException("a room key is 32 bytes and a member key 33")
        val eph = ephemeral.pub
        val k = Aead.hkdf(Aead.ecdh(ephemeral.priv, memberPub), eph + memberPub, WRAP_INFO, 32)
        return byteArrayOf(VERSION.toByte()) + eph + nonce + Aead.seal(k, nonce, wrapAad(owner, room, epoch, member), roomKey)
    }

    /** The room key in [wrapped], encrypted for [member] (account [memberAcc]). */
    fun unwrapKey(member: Key, owner: Long, room: Long, epoch: Int, memberAcc: Long, wrapped: ByteArray): ByteArray {
        if (wrapped.size != WRAP_SIZE || wrapped[0].toInt() != VERSION) throw CryptoException("not a version 1.1 room key")
        val eph = wrapped.copyOfRange(1, 34)
        val k = Aead.hkdf(Aead.ecdh(member.priv, eph), eph + member.pub, WRAP_INFO, 32)
        return Aead.open(k, wrapped.copyOfRange(34, 46), wrapAad(owner, room, epoch, memberAcc),
            wrapped.copyOfRange(46, wrapped.size), "the room key")
    }

    private fun postAad(owner: Long, room: Long, epoch: Int, author: Long, post: Long) =
        POST_INFO + ByteBuffer.allocate(36).putLong(owner).putLong(room).putInt(epoch).putLong(author).putLong(post).array()

    /** A post of account [author], to be stored as its post [post], for room ([owner], [room])
     *  with the key of [epoch]. */
    fun sealPost(
        roomKey: ByteArray, owner: Long, room: Long, epoch: Int, author: Long, post: Long, content: ByteArray,
        sentMs: Long, kind: Int = KIND_TEXT, nonce: ByteArray = Aead.randomBytes(12),
    ): ByteArray {
        if (content.size > MAX_CONTENT) throw CryptoException("the message is ${content.size} bytes; at most $MAX_CONTENT")
        val inner = ByteBuffer.allocate(INNER + content.size).put(kind.toByte()).putLong(sentMs).putInt(content.size).put(content).array()
        val size = BUCKETS.first { it >= HEADER + TAG + inner.size }
        val plaintext = inner + ByteArray(size - HEADER - TAG - inner.size)
        val head = ByteBuffer.allocate(5).put(VERSION.toByte()).putInt(epoch).array() + nonce
        return head + Aead.seal(roomKey, nonce, postAad(owner, room, epoch, author, post), plaintext)
    }

    fun postEpoch(body: ByteArray): Int {
        if (body.size !in BUCKETS || body[0].toInt() != VERSION) throw CryptoException("not a version 1.1 post")
        return ByteBuffer.wrap(body, 1, 4).int
    }

    /** Post [post] of account [author] in room ([owner], [room]). [keys]: the room keys the reader
     *  holds, by epoch. Throws [CryptoException] when it is not a post of that place. */
    fun openPost(keys: Map<Int, ByteArray>, owner: Long, room: Long, author: Long, post: Long, body: ByteArray): Post {
        val epoch = postEpoch(body)
        val key = keys[epoch] ?: throw CryptoException("no key for epoch $epoch")
        val plaintext = Aead.open(key, body.copyOfRange(5, HEADER), postAad(owner, room, epoch, author, post),
            body.copyOfRange(HEADER, body.size), "the post")
        val b = ByteBuffer.wrap(plaintext)
        val kind = b.get().toInt() and 0xff
        val sentMs = b.long
        val n = b.int
        if (n < 0 || INNER + n > plaintext.size || (INNER + n until plaintext.size).any { plaintext[it].toInt() != 0 }) {
            throw CryptoException("malformed plaintext")
        }
        return Post(epoch, kind, sentMs, plaintext.copyOfRange(INNER, INNER + n))
    }

    /** The room's name and settings for its members (rooms.meta): a post of author 0, id 0. */
    fun sealMeta(roomKey: ByteArray, owner: Long, room: Long, epoch: Int, meta: JSONObject, sentMs: Long = 0,
                 nonce: ByteArray = Aead.randomBytes(12)): ByteArray =
        sealPost(roomKey, owner, room, epoch, 0, 0, meta.toString().toByteArray(Charsets.UTF_8), sentMs, KIND_META, nonce)

    fun openMeta(keys: Map<Int, ByteArray>, owner: Long, room: Long, body: ByteArray): JSONObject {
        val p = openPost(keys, owner, room, 0, 0, body)
        if (p.kind != KIND_META) throw CryptoException("not room metadata")
        return runCatching { JSONObject(p.text) }.getOrElse { throw CryptoException("room metadata is not JSON", it) }
    }
}

/** The kits' SQL as a client sends it (sqlchaind/rooms.py builds the same). */
object RoomSql {
    private fun bytea(b: ByteArray?) = if (b == null) "NULL" else "'\\x${b.toHex()}'::bytea"
    private fun bigints(xs: List<Long>) = "ARRAY[" + xs.joinToString(",") + "]::bigint[]"
    private fun byteas(bs: List<ByteArray>) = "ARRAY[" + bs.joinToString(",") { "'\\x${it.toHex()}'" } + "]::bytea[]"
    private fun role(r: String) = r.also { require(it == "member" || it == "admin") { "role is member or admin" } }

    /** Writes a post in the sender's table and adds it to the room, in one transaction. */
    fun post(owner: Long, room: Long, post: Long, body: ByteArray) =
        "INSERT INTO posts (id, owner, room, body) VALUES ($post, $owner, $room, '\\x${body.toHex()}'); " +
            "SELECT schema_$owner.room_post($room, $post)"

    private const val N = "([1-9][0-9]{0,18})"
    private val POST = Regex("""INSERT INTO posts \(id, owner, room, body\) VALUES \($N, $N, $N, '\\x((?:[0-9a-f]{2})+)'\); SELECT schema_\2\.room_post\(\3, \1\)""")

    /** (owner, room, post, body) of a payload exactly as [post] writes it, else null: only such a
     *  transaction is sure to do nothing but post that body in that room. */
    fun parsePost(payload: String): ParsedPost? {
        val m = POST.matchEntire(payload) ?: return null
        val (post, owner, room) = (1..3).map { m.groupValues[it].toLongOrNull() ?: return null }
        return ParsedPost(owner, room, post, m.groupValues[4].hexToBytes())
    }

    class ParsedPost(val owner: Long, val room: Long, val post: Long, val body: ByteArray)

    /** `contains` of GET /mempool and GET /events for the posts of a room. */
    fun poolFilter(owner: Long, room: Long) = "SELECT schema_$owner.room_post($room, "

    fun editPost(post: Long, body: ByteArray) = "UPDATE posts SET body = '\\x${body.toHex()}' WHERE id = $post"
    fun deletePosts(posts: Collection<Long>) = "DELETE FROM posts WHERE id IN (${posts.joinToString(",")})"

    /** The writer's own cleanup: its posts of a room that is gone, or that it left. */
    fun deleteRoomPosts(owner: Long, room: Long) = "DELETE FROM posts WHERE owner = $owner AND room = $room"

    /** Read-only, for the writer: the rooms it has posts in, and how many. */
    const val MY_POSTS_ROOMS = "SELECT owner, room, count(*) FROM posts GROUP BY owner, room ORDER BY owner, room"

    fun create(room: Long, kind: String, wraps: Map<Long, ByteArray>, meta: ByteArray?, keepBlocks: Long? = null): String {
        require(kind in listOf("direct", "group", "doc")) { "kind is direct, group or doc" }
        val accs = wraps.keys.sorted()
        return "SELECT room_create($room, '$kind', ${bigints(accs)}, ${byteas(accs.map { wraps.getValue(it) })}, " +
            "${bytea(meta)}, ${keepBlocks ?: "NULL"})"
    }

    fun add(owner: Long, room: Long, acc: Long, role: String, epoch: Int, wraps: Map<Long, ByteArray>, meta: ByteArray?): String {
        val accs = wraps.keys.sorted()
        return "SELECT schema_$owner.room_add($room, $acc, '${role(role)}', $epoch, " +
            "${bigints(accs)}, ${byteas(accs.map { wraps.getValue(it) })}, ${bytea(meta)})"
    }

    fun remove(owner: Long, room: Long, acc: Long, epoch: Int, wraps: Map<Long, ByteArray>, meta: ByteArray?): String {
        val accs = wraps.keys.sorted()
        return "SELECT schema_$owner.room_remove($room, $acc, $epoch, " +
            "${bigints(accs)}, ${byteas(accs.map { wraps.getValue(it) })}, ${bytea(meta)})"
    }

    fun rekey(owner: Long, room: Long, epoch: Int, wraps: Map<Long, ByteArray>, meta: ByteArray?): String {
        val accs = wraps.keys.sorted()
        return "SELECT schema_$owner.room_rekey($room, $epoch, ${bigints(accs)}, ${byteas(accs.map { wraps.getValue(it) })}, ${bytea(meta)})"
    }

    fun set(owner: Long, room: Long, keepBlocks: Long?, maxPosts: Int?, meta: ByteArray?) =
        "SELECT schema_$owner.room_set($room, ${keepBlocks ?: "NULL"}, ${maxPosts ?: "NULL"}, ${bytea(meta)})"

    fun leave(owner: Long, room: Long) = "SELECT schema_$owner.room_leave($room)"
    fun role(room: Long, acc: Long, role: String) = "SELECT room_role($room, $acc, '${role(role)}')"
    fun delete(room: Long) = "SELECT room_delete($room)"

    /** Read-only (a query: the caller must be known): the room as the caller sees it. */
    fun state(owner: Long, room: Long) = "SELECT schema_$owner.room_state($room)"

    /** Read-only (a query): the history after position [after]: (seq, author, post, height, at,
     *  posts), `posts` telling whether the author still has its posts table. */
    fun read(owner: Long, room: Long, after: Long = 0, limit: Int = 200) =
        "SELECT l.seq, l.author, l.post, l.height, l.at, EXISTS (SELECT FROM pg_catalog.pg_tables t " +
            "WHERE t.schemaname = 'schema_' || l.author AND t.tablename = 'posts') AS posts " +
            "FROM schema_$owner.room_read($room, $after, $limit) l"

    /** Read-only (a free read): the bodies of these (author, post) pointers, as (author, id, body),
     *  each author's from its own table. Null if there are none. */
    fun bodies(owner: Long, room: Long, pointers: Collection<Pair<Long, Long>>): String? {
        val byAuthor = pointers.groupBy({ it.first }, { it.second }).toSortedMap()
        if (byAuthor.isEmpty()) return null
        return byAuthor.entries.joinToString(" UNION ALL ") { (a, ps) ->
            "SELECT $a::bigint AS author, id, body FROM schema_$a.posts WHERE owner = $owner " +
                "AND room = $room AND id IN (${ps.toSortedSet().joinToString(",")})"
        }
    }

    /** Read-only (a query): the rooms of [owner] that the caller is in. */
    fun myRooms(owner: Long) = "SELECT $owner AS owner, * FROM schema_$owner.my_rooms()"
}

/** A room the caller is in, as my_rooms() lists it. */
data class RoomRef(val owner: Long, val room: Long, val kind: String, val role: String, val epoch: Int, val lastSeq: Long)

class RoomMember(val acc: Long, val role: String, val since: Long, val pub: ByteArray?)

/** room_state(): the room as a member sees it, with its own copies of the room keys. */
class RoomState(
    val owner: Long, val room: Long, val kind: String, val epoch: Int, val rekeyNeeded: Boolean, val lastSeq: Long,
    val keepBlocks: Long?, val maxPosts: Int, val maxMembers: Int, val meta: ByteArray?, val role: String, val since: Long,
    val members: List<RoomMember>, val wrapped: Map<Int, ByteArray>,
) {
    val isAdmin: Boolean get() = role == "owner" || role == "admin"

    /** The member keys from the ledger, as the node serving room_state gave them. */
    val pubs: Map<Long, ByteArray> get() = members.mapNotNull { m -> m.pub?.let { m.acc to it } }.toMap()

    /** The room keys [me] (account [myAcc]) holds, by epoch; copies that do not open are left out. */
    fun keys(me: Key, myAcc: Long): Map<Int, ByteArray> = wrapped.mapNotNull { (e, w) ->
        runCatching { e to RoomCrypto.unwrapKey(me, owner, room, e, myAcc, w) }.getOrNull()
    }.toMap()

    companion object {
        fun parse(owner: Long, j: JSONObject): RoomState {
            val ms = j.optJSONArray("members") ?: JSONArray()
            val ks = j.optJSONArray("keys") ?: JSONArray()
            return RoomState(
                owner, j.getLong("room"), j.getString("kind"), j.getInt("epoch"), j.optBoolean("rekey_needed"),
                j.optLong("last_seq"), if (j.isNull("keep_blocks")) null else j.getLong("keep_blocks"),
                j.optInt("max_posts"), j.optInt("max_members"),
                j.optString("meta", "").takeIf { it.isNotEmpty() && isHex(it) }?.hexToBytes(),
                j.getString("role"), j.optLong("since"),
                List(ms.length()) { i ->
                    val m = ms.getJSONObject(i)
                    RoomMember(m.getLong("acc"), m.getString("role"), m.optLong("since"),
                        m.optString("pub", "").takeIf { isHex(it, 33) }?.hexToBytes())
                },
                (0 until ks.length()).associate { i ->
                    val k = ks.getJSONObject(i)
                    k.getInt("epoch") to k.getString("wrapped").hexToBytes()
                },
            )
        }
    }
}

/** One entry of a room's history: [message] is null when it was [deleted] or is unreadable. */
class RoomEntry(
    val seq: Long, val author: Long, val post: Long, val height: Long, val at: String,
    val body: ByteArray?, val message: Post?,
    /** "ok", "deleted", or "unreadable: <reason>". */
    val status: String,
) {
    val deleted: Boolean get() = status == "deleted"
    val bodyHash: String? get() = body?.let { sha256(it).toHex() }
}

/** A post to a room waiting in the pool for its block, signed by member [author]. */
class PooledPost(val txHash: String, val author: Long, val post: Long, val body: ByteArray, val message: Post) {
    val bodyHash: String get() = sha256(body).toHex()
}

/**
 * Rooms and posts for one wallet (docs/MESSAGING.md §3): the same SQL and checks as
 * sqlchaind/rooms.py. Writes return the node's answer, or with `wait` the result once a block
 * includes them ([Wallet.send]).
 */
class Rooms(val wallet: Wallet) {

    fun myAcc(): Long = wallet.account()?.getLong("id") ?: throw ApiException(404, "SQ003", "this key has no account yet")

    /** The rooms of [owners] that this account is in. One query for all; if an owner's kit makes
     *  it fail, one each, and the owners whose kit fails are left out. */
    fun myRooms(owners: Collection<Long>): List<RoomRef> = roomsOf(owners).values.flatten()

    /**
     * The rooms of each of [owners] that this account is in, for the owners that answered: an
     * owner without the rooms kit (never installed, dropped, or its account gone) answers with
     * none. An owner whose query fails otherwise is left out: what became of its rooms is not
     * known. A failure that is not the query's own (the node unreachable, not enough credits) is
     * thrown, so that it never reads as "no rooms". The owners without the kit are added to
     * [missing]: an app asks them again only now and then (one such owner makes the one query
     * for all fail, and each owner is then asked alone).
     */
    fun roomsOf(owners: Collection<Long>, missing: MutableSet<Long>? = null): Map<Long, List<RoomRef>> {
        val os = owners.toSortedSet()
        if (os.isEmpty()) return emptyMap()
        fun get(xs: Collection<Long>): List<RoomRef> =
            wallet.query(xs.joinToString(" UNION ALL ") { RoomSql.myRooms(it) }).rows().map { r ->
                RoomRef(r.getLong(0), r.getLong(1), r.getString(2), r.getString(3), r.getInt(4), r.optLong(5))
            }
        val all = try {
            get(os)
        } catch (e: TxFailed) {
            null
        }
        if (all != null) return os.associateWith { o -> all.filter { it.owner == o } }
        val out = LinkedHashMap<Long, List<RoomRef>>()
        for (o in os) {
            try {
                out[o] = get(listOf(o))
            } catch (e: TxFailed) {
                if (kitMissing(e.message ?: "")) {
                    out[o] = emptyList()
                    missing?.add(o)
                }
            }
        }
        return out
    }

    /** room_state, or a [TxFailed] ("is not a member") when this account is not in the room. */
    fun state(owner: Long, room: Long): RoomState {
        val r = wallet.query(RoomSql.state(owner, room)).rows().firstOrNull()?.json(0)
            ?: throw TxFailed(JSONObject().put("status", "error").put("error", "no room state"))
        return RoomState.parse(owner, r)
    }

    /** The history after position [after], read as MESSAGING.md §3.4 says: pointers (a query),
     *  then bodies from the authors' tables (a free read when allowed), each checked. */
    fun read(state: RoomState, keys: Map<Int, ByteArray>, after: Long = 0, limit: Int = 200): List<RoomEntry> {
        val rows = wallet.query(RoomSql.read(state.owner, state.room, after, limit)).rows()
        val pointers = rows.filter { it.optBoolean(5) }.map { it.getLong(1) to it.getLong(2) }
        val bodies = bodies(state.owner, state.room, pointers)
        return entries(keys, state.owner, state.room, rows, bodies)
    }

    /** (author, post) → body. One read for all authors; if a table makes it fail, one read per
     *  author, and the posts of an author whose table fails read as deleted. */
    fun bodies(owner: Long, room: Long, pointers: List<Pair<Long, Long>>): Map<Pair<Long, Long>, ByteArray> {
        fun get(ps: List<Pair<Long, Long>>): Map<Pair<Long, Long>, ByteArray>? {
            val sql = RoomSql.bodies(owner, room, ps) ?: return emptyMap()
            val rows = runCatching { wallet.readOnly(sql) }.getOrElse { return null }
            val wanted = ps.toSet()
            return rows.mapNotNull { r ->
                val author = (r.opt(0) as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: return@mapNotNull null
                val id = (r.opt(1) as? Number)?.takeIf { it is Int || it is Long }?.toLong() ?: return@mapNotNull null
                val body = r.bytes(2) ?: return@mapNotNull null
                (author to id).takeIf { it in wanted }?.let { it to body }
            }.toMap()
        }
        return get(pointers) ?: pointers.map { it.first }.toSortedSet().flatMap { a ->
            (get(pointers.filter { it.first == a }) ?: emptyMap()).entries
        }.associate { it.key to it.value }
    }

    /** Posts to this room in the node's pool, checked as [pooledFrom] says. A free read. */
    fun pooled(state: RoomState, keys: Map<Int, ByteArray>): List<PooledPost> =
        pooledFrom(wallet.api.mempool(kind = "exec", contains = RoomSql.poolFilter(state.owner, state.room), limit = 500),
            keys, state.owner, state.room, state.pubs, wallet.chainId)

    /** Create a room of [kind] owned by this account with [others] (account → key), named [name].
     *  Returns (room id, the node's answer). Needs the rooms kit. */
    fun create(kind: String, others: Map<Long, ByteArray>, name: String?, keepBlocks: Long? = null,
               wait: Boolean = false): Pair<Long, JSONObject> {
        val me = myAcc()
        val room = RoomCrypto.newId()
        val key = RoomCrypto.newRoomKey()
        val wraps = (others + (me to wallet.key.pub)).mapValues { (a, p) -> RoomCrypto.wrapKey(p, me, room, 1, a, key) }
        val meta = name?.let { RoomCrypto.sealMeta(key, me, room, 1, JSONObject().put("name", it)) }
        return room to wallet.exec(RoomSql.create(room, kind, wraps, meta, keepBlocks), wait)
    }

    /** A new epoch's key for exactly [pubs], and the metadata sealed again with it. */
    private fun newKey(state: RoomState, keys: Map<Int, ByteArray>, pubs: Map<Long, ByteArray>): Triple<Int, Map<Long, ByteArray>, ByteArray?> {
        val epoch = state.epoch + 1
        val key = RoomCrypto.newRoomKey()
        val wraps = pubs.mapValues { (a, p) -> RoomCrypto.wrapKey(p, state.owner, state.room, epoch, a, key) }
        val meta = state.meta?.let { m ->
            runCatching { RoomCrypto.openMeta(keys, state.owner, state.room, m) }.getOrNull()
                ?.let { RoomCrypto.sealMeta(key, state.owner, state.room, epoch, it) }
        }
        return Triple(epoch, wraps, meta)
    }

    /** Add [acc] (key [pub]) as [role]; the room gets a new key for all. Admins only. */
    fun add(state: RoomState, keys: Map<Int, ByteArray>, acc: Long, pub: ByteArray, role: String = "member",
            wait: Boolean = false): JSONObject {
        val (epoch, wraps, meta) = newKey(state, keys, state.pubs + (acc to pub))
        return wallet.exec(RoomSql.add(state.owner, state.room, acc, role, epoch, wraps, meta), wait)
    }

    /** Remove [acc]; the room gets a new key for those who stay. Admins only. */
    fun remove(state: RoomState, keys: Map<Int, ByteArray>, acc: Long, wait: Boolean = false): JSONObject {
        val (epoch, wraps, meta) = newKey(state, keys, state.pubs - acc)
        return wallet.exec(RoomSql.remove(state.owner, state.room, acc, epoch, wraps, meta), wait)
    }

    /** A new key for exactly the members: what admins' apps do when they see `rekeyNeeded`. */
    fun rekey(state: RoomState, keys: Map<Int, ByteArray>, wait: Boolean = false): JSONObject {
        val (epoch, wraps, meta) = newKey(state, keys, state.pubs)
        return wallet.exec(RoomSql.rekey(state.owner, state.room, epoch, wraps, meta), wait)
    }

    /** Rename the room (admins). */
    fun rename(state: RoomState, keys: Map<Int, ByteArray>, name: String, wait: Boolean = false): JSONObject {
        val key = keys[state.epoch] ?: throw CryptoException("no key for the room's epoch ${state.epoch}")
        val meta = RoomCrypto.sealMeta(key, state.owner, state.room, state.epoch, JSONObject().put("name", name))
        return wallet.exec(RoomSql.set(state.owner, state.room, state.keepBlocks, null, meta), wait)
    }

    /** The room's name, if it has one this member can read. */
    fun name(state: RoomState, keys: Map<Int, ByteArray>): String? = state.meta?.let { m ->
        runCatching { RoomCrypto.openMeta(keys, state.owner, state.room, m).optString("name", "") }.getOrNull()?.ifEmpty { null }
    }

    /** Write [content] as a new post with the room's current key. Returns (post id, the node's
     *  answer). Needs the posts kit. */
    fun post(state: RoomState, keys: Map<Int, ByteArray>, content: ByteArray, kind: Int = RoomCrypto.KIND_TEXT,
             sentMs: Long = System.currentTimeMillis(), wait: Boolean = false): Pair<Long, JSONObject> {
        val key = keys[state.epoch] ?: throw CryptoException("no key for the room's epoch ${state.epoch}")
        val post = RoomCrypto.newId()
        val body = RoomCrypto.sealPost(key, state.owner, state.room, state.epoch, myAcc(), post, content, sentMs, kind)
        return post to wallet.exec(RoomSql.post(state.owner, state.room, post, body), wait)
    }

    fun postText(state: RoomState, keys: Map<Int, ByteArray>, text: String, wait: Boolean = false) =
        post(state, keys, text.toByteArray(Charsets.UTF_8), RoomCrypto.KIND_TEXT, wait = wait)

    fun deletePosts(posts: Collection<Long>, wait: Boolean = false): JSONObject = wallet.exec(RoomSql.deletePosts(posts), wait)
    fun leave(owner: Long, room: Long, wait: Boolean = false): JSONObject = wallet.exec(RoomSql.leave(owner, room), wait)
    fun delete(room: Long, wait: Boolean = false): JSONObject = wallet.exec(RoomSql.delete(room), wait)
    fun setRole(room: Long, acc: Long, role: String, wait: Boolean = false): JSONObject = wallet.exec(RoomSql.role(room, acc, role), wait)

    /** Rooms this account has posts in: (owner, room) → how many. */
    fun myPostsRooms(): Map<Pair<Long, Long>, Long> =
        wallet.query(RoomSql.MY_POSTS_ROOMS).rows().associate { (it.getLong(0) to it.getLong(1)) to it.getLong(2) }

    /** Delete this account's posts of rooms it is no longer in (a room deleted, or left): one
     *  statement per room. Returns the rooms cleaned. A room whose state cannot be read for
     *  another reason (its node unreachable) is left alone. */
    fun cleanUp(wait: Boolean = false): List<Pair<Long, Long>> {
        val gone = myPostsRooms().keys.filter { (o, r) ->
            try {
                state(o, r)
                false
            } catch (e: TxFailed) {
                val m = e.message ?: ""
                "is not a member" in m || "does not exist" in m
            }
        }
        for ((o, r) in gone) wallet.exec(RoomSql.deleteRoomPosts(o, r), wait)
        return gone
    }

    companion object {
        /** Whether a failed read of an owner's rooms says its rooms kit is not there: its schema
         *  (the account gone) or the function. Such an owner has no rooms. */
        fun kitMissing(error: String): Boolean =
            Regex("""schema "schema_\d+" does not exist""").containsMatchIn(error) ||
                Regex("""function schema_\d+\.my_rooms\(\) does not exist""").containsMatchIn(error)

        /** room_read rows with bodies, decrypted: a body that is gone reads as deleted, one that
         *  does not open as this author's post in this room, unreadable. */
        fun entries(keys: Map<Int, ByteArray>, owner: Long, room: Long, rows: List<JSONArray>,
                    bodies: Map<Pair<Long, Long>, ByteArray>): List<RoomEntry> = rows.map { r ->
            val (seq, author, post, height) = listOf(r.getLong(0), r.getLong(1), r.getLong(2), r.getLong(3))
            val at = r.optString(4)
            val body = bodies[author to post]
            if (body == null) {
                RoomEntry(seq, author, post, height, at, null, null, "deleted")
            } else try {
                val m = RoomCrypto.openPost(keys, owner, room, author, post, body)
                if (m.kind == RoomCrypto.KIND_META) RoomEntry(seq, author, post, height, at, body, null, "unreadable: metadata as a post")
                else RoomEntry(seq, author, post, height, at, body, m, "ok")
            } catch (e: CryptoException) {
                RoomEntry(seq, author, post, height, at, body, null, "unreadable: ${e.message}")
            }
        }

        /**
         * Posts to room ([owner], [room]) among pool entries (GET /mempool?full=true&kind=exec&
         * contains=[RoomSql.poolFilter]), as sqlchaind/rooms.py's pooled_posts() keeps them: those
         * a block would take now ("ready"), whose payload is exactly [RoomSql.post]'s for this
         * room, whose signer is a member and signed with the member's key ([members], from
         * room_state: not the entry's "pub", which the node gives), and whose body opens as that
         * member's post at that id.
         */
        fun pooledFrom(entries: JSONArray, keys: Map<Int, ByteArray>, owner: Long, room: Long,
                       members: Map<Long, ByteArray>, chainId: ByteArray): List<PooledPost> {
            val out = mutableListOf<PooledPost>()
            for (i in 0 until entries.length()) {
                val e = entries.optJSONObject(i) ?: continue
                if (e.optString("kind") != "exec" || !e.optBoolean("ready")) continue
                runCatching { pooledEntry(e, keys, owner, room, members, chainId) }.getOrNull()?.let { out.add(it) }
            }
            return out
        }

        private fun pooledEntry(e: JSONObject, keys: Map<Int, ByteArray>, owner: Long, room: Long,
                                members: Map<Long, ByteArray>, chainId: ByteArray): PooledPost? {
            val tx = Tx.fromJson(e.getJSONObject("tx"))
            val pub = e.getString("pub").hexToBytes()
            val p = RoomSql.parsePost(tx.payload) ?: return null
            val sig = tx.signature ?: return null
            val msg = tx.message(chainId)
            if (p.owner != owner || p.room != room || tx.kind != TxKind.EXEC || tx.accId != e.getLong("acc_id")) return null
            val memberPub = members[tx.accId] ?: return null
            if (!memberPub.contentEquals(pub) || sha256(msg).toHex() != e.getString("tx_hash") || !verify(pub, msg, sig)) return null
            val m = RoomCrypto.openPost(keys, owner, room, tx.accId, p.post, p.body)
            if (m.kind != RoomCrypto.KIND_TEXT && m.kind != RoomCrypto.KIND_DOC) return null
            return PooledPost(e.getString("tx_hash"), tx.accId, p.post, p.body, m)
        }
    }
}
