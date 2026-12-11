package org.sqlchain.core

import org.json.JSONObject
import java.nio.ByteBuffer

/**
 * Profiles and data items of messaging v1.1 (docs/MESSAGING.md §4, §5; reference:
 * sqlchaind/sharing.py). Encrypted records in tables everyone reads, and key copies for chosen
 * accounts, one row each, whose lookup only the owner and that account can compute:
 *
 *     s           = x of ECDH(owner_priv, reader_pub) = x of ECDH(reader_priv, owner_pub)
 *     lookup_key || wrap_key = HKDF-SHA256(s, salt = owner_pub || reader_pub, info, 64)
 *     body        = 0x11 || nonce (12) || AES-256-GCM(key, uint32 length || content || zeros, aad)
 *     wrapped     = nonce (12) || AES-256-GCM(wrap_key, key, aad = lookup [|| id || uint32 v])   (60)
 *
 * A profile's content is UTF-8 JSON; an item's is a [Document]: its header (kind, title, …) and its
 * data (the text, picture or file).
 */
object Sharing {
    const val VERSION = 0x11
    private val PROFILE_INFO = "SQLCHAIN/profile/v1.1".toByteArray(Charsets.US_ASCII)
    private val DATA_INFO = "SQLCHAIN/data/v1.1".toByteArray(Charsets.US_ASCII)
    val PROFILE_BUCKETS = intArrayOf(256, 512, 1024, 2048, 4096, 8192, 16384)
    val DATA_BUCKETS = intArrayOf(256, 512, 1024, 2048, 4096, 8192, 16384, 30720)
    val PROFILE_FIELDS = listOf("name", "phone", "email", "address", "about")
    const val KIND_DOC = "doc"
    const val KIND_LINK = "link"
    private const val TAG = 16
    private const val HEADER = 1 + 12
    /** The largest document an item holds, its header and data together. */
    val MAX_DOCUMENT = DATA_BUCKETS.last() - HEADER - TAG - 4
    const val WRAPPED_SIZE = 12 + 32 + TAG

    /** (lookup_key, wrap_key) of the owner–reader pair; [me] is either of the two. */
    fun pairKeys(me: Key, otherPub: ByteArray, ownerPub: ByteArray, readerPub: ByteArray, info: ByteArray): Pair<ByteArray, ByteArray> {
        val k = Aead.hkdf(Aead.ecdh(me.priv, otherPub), ownerPub + readerPub, info, 64)
        return k.copyOfRange(0, 32) to k.copyOfRange(32, 64)
    }

    private fun pad(content: ByteArray, buckets: IntArray): ByteArray {
        val inner = u32(content.size) + content
        val size = buckets.firstOrNull { it >= HEADER + TAG + inner.size }
            ?: throw CryptoException("the content is ${content.size} bytes; at most ${buckets.last() - HEADER - TAG - 4}")
        return inner + ByteArray(size - HEADER - TAG - inner.size)
    }

    private fun unpad(plaintext: ByteArray): ByteArray {
        if (plaintext.size < 4) throw CryptoException("malformed plaintext")
        val n = ByteBuffer.wrap(plaintext, 0, 4).int
        if (n < 0 || 4 + n > plaintext.size || (4 + n until plaintext.size).any { plaintext[it].toInt() != 0 }) {
            throw CryptoException("malformed plaintext")
        }
        return plaintext.copyOfRange(4, 4 + n)
    }

    private fun seal(key: ByteArray, content: ByteArray, aad: ByteArray, buckets: IntArray, nonce: ByteArray): ByteArray =
        byteArrayOf(VERSION.toByte()) + nonce + Aead.seal(key, nonce, aad, pad(content, buckets))

    private fun open(key: ByteArray, body: ByteArray, aad: ByteArray, buckets: IntArray): ByteArray {
        if (body.size !in buckets || body[0].toInt() != VERSION) throw CryptoException("not a version 1.1 body")
        return unpad(Aead.open(key, body.copyOfRange(1, HEADER), aad, body.copyOfRange(HEADER, body.size), "the body"))
    }

    private fun wrap(wrapKey: ByteArray, key: ByteArray, aad: ByteArray, nonce: ByteArray): ByteArray =
        nonce + Aead.seal(wrapKey, nonce, aad, key)

    private fun unwrap(wrapKey: ByteArray, wrapped: ByteArray, aad: ByteArray): ByteArray {
        if (wrapped.size != WRAPPED_SIZE) throw CryptoException("not a key copy")
        return Aead.open(wrapKey, wrapped.copyOfRange(0, 12), aad, wrapped.copyOfRange(12, wrapped.size), "the key copy")
    }

    private fun json(content: ByteArray): JSONObject =
        runCatching { JSONObject(String(content, Charsets.UTF_8)) }.getOrElse { throw CryptoException("not JSON", it) }

    // Profile ---------------------------------------------------------------------------------

    fun profileKey(owner: Key, epoch: Int): ByteArray =
        Aead.hkdf(owner.priv, owner.pub, PROFILE_INFO + " key".toByteArray() + u32(epoch), 32)

    private fun profileLookup(lookupKey: ByteArray, epoch: Int) = Aead.hmacSha256(lookupKey, u32(epoch)).copyOfRange(0, 16)
    private val PROFILE_SHARE = PROFILE_INFO + " share".toByteArray()

    /** (lookup, wrapped): the profile_keys row that gives [readerPub] the level-1 key of [epoch]. */
    fun profileShare(owner: Key, readerPub: ByteArray, epoch: Int, nonce: ByteArray = Aead.randomBytes(12)): Pair<ByteArray, ByteArray> {
        val (lk, wk) = pairKeys(owner, readerPub, owner.pub, readerPub, PROFILE_SHARE)
        val lookup = profileLookup(lk, epoch)
        return lookup to wrap(wk, profileKey(owner, epoch), lookup, nonce)
    }

    private fun profileAad(ownerAcc: Long, epoch: Int) = PROFILE_INFO + i64(ownerAcc) + u32(epoch)

    /** profile.body of level 1: the fields for contacts. [content] is given only by test vectors. */
    fun sealProfile(owner: Key, ownerAcc: Long, epoch: Int, fields: JSONObject,
                    nonce: ByteArray = Aead.randomBytes(12),
                    content: ByteArray = canonicalJson(fields).toByteArray(Charsets.UTF_8)): ByteArray =
        seal(profileKey(owner, epoch), content, profileAad(ownerAcc, epoch), PROFILE_BUCKETS, nonce)

    fun openProfile(key: ByteArray, ownerAcc: Long, epoch: Int, body: ByteArray): JSONObject =
        json(open(key, body, profileAad(ownerAcc, epoch), PROFILE_BUCKETS))

    /** What [reader] may see of a profile: level 0, and level 1 if it holds the key. [rows]:
     *  level → (epoch, body); [keys]: lookup (hex) → wrapped. Fields of level 1 come after. */
    fun readProfile(reader: Key, ownerPub: ByteArray, ownerAcc: Long, rows: Map<Int, Pair<Int, ByteArray>>,
                    keys: Map<String, ByteArray>): JSONObject {
        val out = JSONObject()
        rows[0]?.let { (_, body) -> runCatching { json(body) }.getOrNull()?.let { o -> o.keySet().forEach { out.put(it, o.get(it)) } } }
        rows[1]?.let { (epoch, body) ->
            val (lk, wk) = pairKeys(reader, ownerPub, ownerPub, reader.pub, PROFILE_SHARE)
            val lookup = profileLookup(lk, epoch)
            keys[lookup.toHex()]?.let { w ->
                val o = openProfile(unwrap(wk, w, lookup), ownerAcc, epoch, body)
                o.keySet().forEach { out.put(it, o.get(it)) }
            }
        }
        return out
    }

    /** The owner's `exec` payload that writes its whole profile: [public] for everyone,
     *  [contacts] for [readers] (their keys), with key [epoch]. Rows of other epochs go. */
    fun profileSql(owner: Key, ownerAcc: Long, public: JSONObject, contacts: JSONObject, epoch: Int,
                   readers: Collection<ByteArray>): String {
        val stmts = mutableListOf("DELETE FROM profile_keys", "DELETE FROM profile")
        if (public.length() > 0) {
            stmts += "INSERT INTO profile (level, epoch, body) VALUES (0, 0, '\\x${canonicalJson(public).toByteArray(Charsets.UTF_8).toHex()}')"
        }
        if (contacts.length() > 0) {
            stmts += "INSERT INTO profile (level, epoch, body) VALUES (1, $epoch, '\\x${sealProfile(owner, ownerAcc, epoch, contacts).toHex()}')"
            val rows = readers.map { profileShare(owner, it, epoch) }.sortedBy { it.first.toHex() }
            if (rows.isNotEmpty()) {
                stmts += "INSERT INTO profile_keys (lookup, epoch, wrapped) VALUES " +
                    rows.joinToString(", ") { (lk, w) -> "('\\x${lk.toHex()}', $epoch, '\\x${w.toHex()}')" }
            }
        }
        return stmts.joinToString("; ")
    }

    /** Read-only (free read or query): an account's profile rows and key copies. */
    fun profileReadSql(ownerAcc: Long): String {
        val s = "schema_$ownerAcc"
        return "SELECT 'p' AS t, level::bigint AS a, epoch, body FROM $s.profile UNION ALL " +
            "SELECT 'k', NULL, epoch, lookup || wrapped FROM $s.profile_keys"
    }

    // Data items ------------------------------------------------------------------------------

    /** An item: [content] is its document's header ({"kind", "title", "updated", "type", "name"
     *  or "url"}), [data] the text, picture or file (nothing for a link). */
    class Item(val id: ByteArray, val version: Int, val content: JSONObject, val data: ByteArray = ByteArray(0)) {
        val idHex: String get() = id.toHex()
        val kind: String get() = content.optString("kind", KIND_DOC)
        val title: String get() = content.optString("title", "")
        val document: Document get() = Document(content, data)
    }

    fun newItemId(): ByteArray = Aead.randomBytes(16)

    fun itemKey(owner: Key, itemId: ByteArray, version: Int): ByteArray =
        Aead.hkdf(owner.priv, itemId, DATA_INFO + " key".toByteArray() + u32(version), 32)

    private fun itemAad(ownerAcc: Long, itemId: ByteArray, version: Int) = DATA_INFO + i64(ownerAcc) + itemId + u32(version)
    private val DATA_SHARE = DATA_INFO + " share".toByteArray()

    fun sealItem(owner: Key, ownerAcc: Long, itemId: ByteArray, version: Int, content: JSONObject,
                 data: ByteArray = ByteArray(0), nonce: ByteArray = Aead.randomBytes(12)): ByteArray {
        if (itemId.size != 16) throw CryptoException("an item id is 16 bytes")
        return seal(itemKey(owner, itemId, version), Document.encode(content, data), itemAad(ownerAcc, itemId, version),
            DATA_BUCKETS, nonce)
    }

    fun openItem(key: ByteArray, ownerAcc: Long, itemId: ByteArray, version: Int, body: ByteArray): Item {
        val d = Document.decode(open(key, body, itemAad(ownerAcc, itemId, version), DATA_BUCKETS))
        return Item(itemId, version, d.header, d.data)
    }

    private fun shareLookup(lookupKey: ByteArray, itemId: ByteArray, version: Int) =
        Aead.hmacSha256(lookupKey, itemId + u32(version)).copyOfRange(0, 16)

    /** (lookup, wrapped): the item_shares row that gives [readerPub] the key of this item version. */
    fun itemShare(owner: Key, readerPub: ByteArray, itemId: ByteArray, version: Int,
                  nonce: ByteArray = Aead.randomBytes(12)): Pair<ByteArray, ByteArray> {
        val (lk, wk) = pairKeys(owner, readerPub, owner.pub, readerPub, DATA_SHARE)
        val lookup = shareLookup(lk, itemId, version)
        return lookup to wrap(wk, itemKey(owner, itemId, version), lookup + itemId + u32(version), nonce)
    }

    /** The items of an owner that [reader] was given. [items]: (id, version, body); [shares]:
     *  lookup (hex) → wrapped. Items whose copy or body does not open are left out. */
    fun sharedWithMe(reader: Key, ownerPub: ByteArray, ownerAcc: Long, items: List<Triple<ByteArray, Int, ByteArray>>,
                     shares: Map<String, ByteArray>): List<Item> {
        val (lk, wk) = pairKeys(reader, ownerPub, ownerPub, reader.pub, DATA_SHARE)
        return items.mapNotNull { (id, version, body) ->
            val lookup = shareLookup(lk, id, version)
            val w = shares[lookup.toHex()] ?: return@mapNotNull null
            runCatching { openItem(unwrap(wk, w, lookup + id + u32(version)), ownerAcc, id, version, body) }.getOrNull()
        }
    }

    /** The owner's own items: it derives every key. */
    fun myItems(owner: Key, ownerAcc: Long, items: List<Triple<ByteArray, Int, ByteArray>>): List<Item> =
        items.mapNotNull { (id, version, body) ->
            runCatching { openItem(itemKey(owner, id, version), ownerAcc, id, version, body) }.getOrNull()
        }

    /** The owner's `exec` payload that stores an item version (header [content], [data]) and
     *  shares it with [readers] (keys). [old]: earlier versions and their readers, whose rows go. */
    fun itemPutSql(owner: Key, ownerAcc: Long, itemId: ByteArray, version: Int, content: JSONObject,
                   readers: Collection<ByteArray>, old: List<Pair<Int, Collection<ByteArray>>> = emptyList(),
                   data: ByteArray = ByteArray(0)): String {
        val body = sealItem(owner, ownerAcc, itemId, version, content, data)
        val stmts = mutableListOf<String>()
        val gone = old.flatMap { (v, rs) -> rs.map { itemShare(owner, it, itemId, v).first.toHex() } }.sorted()
        if (gone.isNotEmpty()) stmts += "DELETE FROM item_shares WHERE lookup IN (" + gone.joinToString(", ") { "'\\x$it'" } + ")"
        stmts += "INSERT INTO items (id, version, body) VALUES ('\\x${itemId.toHex()}', $version, '\\x${body.toHex()}') " +
            "ON CONFLICT (id) DO UPDATE SET version = excluded.version, body = excluded.body"
        val rows = readers.map { itemShare(owner, it, itemId, version) }.sortedBy { it.first.toHex() }
        if (rows.isNotEmpty()) {
            stmts += "INSERT INTO item_shares (lookup, wrapped) VALUES " +
                rows.joinToString(", ") { (lk, w) -> "('\\x${lk.toHex()}', '\\x${w.toHex()}')" } + " ON CONFLICT (lookup) DO NOTHING"
        }
        return stmts.joinToString("; ")
    }

    fun itemDeleteSql(owner: Key, itemId: ByteArray, versionsReaders: List<Pair<Int, Collection<ByteArray>>>): String {
        val gone = versionsReaders.flatMap { (v, rs) -> rs.map { itemShare(owner, it, itemId, v).first.toHex() } }.sorted()
        val stmts = mutableListOf("DELETE FROM items WHERE id = '\\x${itemId.toHex()}'")
        if (gone.isNotEmpty()) stmts += "DELETE FROM item_shares WHERE lookup IN (" + gone.joinToString(", ") { "'\\x$it'" } + ")"
        return stmts.joinToString("; ")
    }

    /** Read-only (free read or query): an account's items and share rows. */
    fun itemsReadSql(ownerAcc: Long): String {
        val s = "schema_$ownerAcc"
        return "SELECT 'i' AS t, id, version, body FROM $s.items UNION ALL SELECT 's', lookup, NULL, wrapped FROM $s.item_shares"
    }
}

/** Profiles and items as one wallet reads and writes them. Reads are free when the node allows. */
class Shared(val wallet: Wallet) {

    /** What this wallet may see of account [ownerAcc]'s profile (key [ownerPub]); empty if it has none. */
    fun profileOf(ownerAcc: Long, ownerPub: ByteArray): JSONObject {
        val rows = mutableMapOf<Int, Pair<Int, ByteArray>>()
        val keys = mutableMapOf<String, ByteArray>()
        for (r in wallet.readOnly(Sharing.profileReadSql(ownerAcc))) {
            val b = r.bytes(3) ?: continue
            if (r.optString(0) == "p") rows[r.getInt(1)] = r.getInt(2) to b
            else if (b.size == 16 + Sharing.WRAPPED_SIZE) keys[b.copyOfRange(0, 16).toHex()] = b.copyOfRange(16, b.size)
        }
        return Sharing.readProfile(wallet.key, ownerPub, ownerAcc, rows, keys)
    }

    private fun itemRows(ownerAcc: Long): Pair<List<Triple<ByteArray, Int, ByteArray>>, Map<String, ByteArray>> {
        val items = mutableListOf<Triple<ByteArray, Int, ByteArray>>()
        val shares = mutableMapOf<String, ByteArray>()
        for (r in wallet.readOnly(Sharing.itemsReadSql(ownerAcc))) {
            val id = r.bytes(1) ?: continue
            val b = r.bytes(3) ?: continue
            if (r.optString(0) == "i") items += Triple(id, r.getInt(2), b) else shares[id.toHex()] = b
        }
        return items to shares
    }

    /** Account [ownerAcc]'s items that it shared with this wallet. */
    fun itemsOf(ownerAcc: Long, ownerPub: ByteArray): List<Sharing.Item> {
        val (items, shares) = itemRows(ownerAcc)
        return Sharing.sharedWithMe(wallet.key, ownerPub, ownerAcc, items, shares)
    }

    /** This account's own items. */
    fun myItems(myAcc: Long): List<Sharing.Item> = Sharing.myItems(wallet.key, myAcc, itemRows(myAcc).first)

    fun writeProfile(myAcc: Long, public: JSONObject, contacts: JSONObject, epoch: Int, readers: Collection<ByteArray>,
                     wait: Boolean = false): JSONObject =
        wallet.exec(Sharing.profileSql(wallet.key, myAcc, public, contacts, epoch, readers), wait)

    fun putItem(myAcc: Long, itemId: ByteArray, version: Int, content: JSONObject, readers: Collection<ByteArray>,
                old: List<Pair<Int, Collection<ByteArray>>> = emptyList(), wait: Boolean = false,
                data: ByteArray = ByteArray(0)): JSONObject =
        wallet.exec(Sharing.itemPutSql(wallet.key, myAcc, itemId, version, content, readers, old, data), wait)

    fun deleteItem(itemId: ByteArray, versionsReaders: List<Pair<Int, Collection<ByteArray>>>, wait: Boolean = false): JSONObject =
        wallet.exec(Sharing.itemDeleteSql(wallet.key, itemId, versionsReaders), wait)
}
