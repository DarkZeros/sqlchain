package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** tests/vectors/messaging_v1_1.json, written by the Python reference: the same bytes here. */
class VectorsV11Test {
    private val dir = File(System.getProperty("sqlchain.vectors") ?: "../../tests/vectors")
    private val v = JSONObject(File(dir, "messaging_v1_1.json").readText())
    private fun each(section: String, f: (JSONObject) -> Unit) {
        val a: JSONArray = v.getJSONArray(section)
        assertTrue(a.length() > 0, section)
        for (i in 0 until a.length()) f(a.getJSONObject(i))
    }
    private fun JSONObject.hex(k: String) = getString(k).hexToBytes()

    @Test
    fun roomKeys() = each("room_keys") { x ->
        val member = Key.fromHex(x.getString("member_priv"))
        assertEquals(x.getString("member_pub"), member.pub.toHex())
        val w = RoomCrypto.wrapKey(member.pub, x.getLong("owner"), x.getLong("room"), x.getInt("epoch"), x.getLong("member"),
            x.hex("room_key"), ephemeral = Key.fromHex(x.getString("ephemeral_priv")), nonce = x.hex("nonce"))
        assertEquals(x.getString("wrapped_hex"), w.toHex())
        assertEquals(RoomCrypto.WRAP_SIZE, w.size)
        assertContentEquals(x.hex("room_key"),
            RoomCrypto.unwrapKey(member, x.getLong("owner"), x.getLong("room"), x.getInt("epoch"), x.getLong("member"), w))
        // Another member, room, epoch or account number: it does not open.
        assertFailsWith<CryptoException> { RoomCrypto.unwrapKey(Key.random(), x.getLong("owner"), x.getLong("room"), x.getInt("epoch"), x.getLong("member"), w) }
        assertFailsWith<CryptoException> { RoomCrypto.unwrapKey(member, x.getLong("owner"), x.getLong("room") + 1, x.getInt("epoch"), x.getLong("member"), w) }
        assertFailsWith<CryptoException> { RoomCrypto.unwrapKey(member, x.getLong("owner"), x.getLong("room"), x.getInt("epoch") + 1, x.getLong("member"), w) }
        assertFailsWith<CryptoException> { RoomCrypto.unwrapKey(member, x.getLong("owner"), x.getLong("room"), x.getInt("epoch"), x.getLong("member") + 1, w) }
    }

    @Test
    fun posts() = each("posts") { x ->
        val (owner, room, author, post) = listOf("owner", "room", "author", "post").map { x.getLong(it) }
        val epoch = x.getInt("epoch")
        val body = RoomCrypto.sealPost(x.hex("room_key"), owner, room, epoch, author, post, x.hex("content_hex"),
            x.getLong("sent_ms"), x.getInt("kind"), nonce = x.hex("nonce"))
        assertEquals(x.getString("body_hex"), body.toHex(), x.getString("name"))
        val keys = mapOf(epoch to x.hex("room_key"))
        val p = RoomCrypto.openPost(keys, owner, room, author, post, body)
        assertEquals(x.getInt("kind"), p.kind)
        assertEquals(x.getLong("sent_ms"), p.sentMs)
        assertContentEquals(x.hex("content_hex"), p.content)
        // A copy in another room, another author's table or another row does not open.
        for ((o, r, a, i) in listOf(listOf(owner + 1, room, author, post), listOf(owner, room + 1, author, post),
                                   listOf(owner, room, author + 1, post), listOf(owner, room, author, post + 1))) {
            assertFailsWith<CryptoException> { RoomCrypto.openPost(keys, o, r, a, i, body) }
        }
        assertFailsWith<CryptoException> { RoomCrypto.openPost(mapOf(epoch + 1 to x.hex("room_key")), owner, room, author, post, body) }
        for (pos in listOf(0, 1, 4, 5, 16, 17, body.size - 1)) {
            val changed = body.copyOf().also { it[pos] = (it[pos].toInt() xor 1).toByte() }
            assertFailsWith<CryptoException> { RoomCrypto.openPost(keys, owner, room, author, post, changed) }
        }
    }

    @Test
    fun roomMetadataIsAPostOfNobody() {
        val m = (0 until v.getJSONArray("posts").length()).map { v.getJSONArray("posts").getJSONObject(it) }
            .single { it.getInt("kind") == RoomCrypto.KIND_META }
        val keys = mapOf(m.getInt("epoch") to m.hex("room_key"))
        val meta = RoomCrypto.openMeta(keys, m.getLong("owner"), m.getLong("room"), m.hex("body_hex"))
        assertEquals(JSONObject(String(m.hex("content_hex"))).toString(), meta.toString())
        val text = v.getJSONArray("posts").getJSONObject(0)
        assertFailsWith<CryptoException>("a text post is not metadata") {
            RoomCrypto.openMeta(mapOf(text.getInt("epoch") to text.hex("room_key")), text.getLong("owner"), text.getLong("room"), text.hex("body_hex"))
        }
    }

    @Test
    fun profiles() = each("profiles") { x ->
        val owner = Key.fromHex(x.getString("owner_priv"))
        val reader = Key.fromHex(x.getString("reader_priv"))
        val epoch = x.getInt("epoch")
        val acc = x.getLong("owner")
        assertEquals(x.getString("key_hex"), Sharing.profileKey(owner, epoch).toHex())
        val content = x.hex("content_hex")
        assertEquals(String(content), canonicalJson(JSONObject(String(content))), "JSON as the reference writes it")
        val body = Sharing.sealProfile(owner, acc, epoch, JSONObject(String(content)), nonce = x.hex("nonce"))
        assertEquals(x.getString("body_hex"), body.toHex())
        val (lookup, wrapped) = Sharing.profileShare(owner, reader.pub, epoch, nonce = x.hex("share_nonce"))
        assertEquals(x.getString("lookup_hex"), lookup.toHex())
        assertEquals(x.getString("wrapped_hex"), wrapped.toHex())
        val public = JSONObject().put("public_only", "for everyone")
        val rows = mapOf(0 to (0 to canonicalJson(public).toByteArray()), 1 to (epoch to body))
        val seen = Sharing.readProfile(reader, owner.pub, acc, rows, mapOf(lookup.toHex() to wrapped))
        assertEquals("for everyone", seen.getString("public_only"))
        for (k in JSONObject(String(content)).keySet()) assertEquals(JSONObject(String(content)).get(k), seen.get(k))
        // Someone without a key copy sees the public level only.
        val other = Sharing.readProfile(Key.random(), owner.pub, acc, rows, mapOf(lookup.toHex() to wrapped))
        assertEquals(setOf("public_only"), other.keySet())
    }

    @Test
    fun items() = each("items") { x ->
        val owner = Key.fromHex(x.getString("owner_priv"))
        val reader = Key.fromHex(x.getString("reader_priv"))
        val id = x.hex("id")
        val version = x.getInt("version")
        val acc = x.getLong("owner")
        assertEquals(x.getString("key_hex"), Sharing.itemKey(owner, id, version).toHex())
        // The document: header then data.
        val header = String(x.hex("header_hex"), Charsets.UTF_8)
        val data = x.hex("data_hex")
        assertEquals(header, canonicalJson(JSONObject(header)))
        assertEquals(x.getString("content_hex"), Document.encode(JSONObject(header), data).toHex())
        val doc = Document.decode(x.hex("content_hex"))
        assertEquals(header, canonicalJson(doc.header))
        assertContentEquals(data, doc.data)
        val body = Sharing.sealItem(owner, acc, id, version, JSONObject(header), data, nonce = x.hex("nonce"))
        assertEquals(x.getString("body_hex"), body.toHex())
        val (lookup, wrapped) = Sharing.itemShare(owner, reader.pub, id, version, nonce = x.hex("share_nonce"))
        assertEquals(x.getString("lookup_hex"), lookup.toHex())
        assertEquals(x.getString("wrapped_hex"), wrapped.toHex())
        val got = Sharing.sharedWithMe(reader, owner.pub, acc, listOf(Triple(id, version, body)), mapOf(lookup.toHex() to wrapped))
        assertEquals(header, canonicalJson(got.single().content))
        assertContentEquals(data, got.single().data)
        assertTrue(Sharing.sharedWithMe(Key.random(), owner.pub, acc, listOf(Triple(id, version, body)), mapOf(lookup.toHex() to wrapped)).isEmpty())
        // The share of one version does not open the next one.
        val next = Sharing.sealItem(owner, acc, id, version + 1, JSONObject(header), data)
        assertTrue(Sharing.sharedWithMe(reader, owner.pub, acc, listOf(Triple(id, version + 1, next)), mapOf(lookup.toHex() to wrapped)).isEmpty())
        assertEquals(header, canonicalJson(Sharing.myItems(owner, acc, listOf(Triple(id, version, body))).single().content))
    }

    @Test
    fun payloads() {
        val a = v.getJSONArray("payloads")
        val post = (0 until a.length()).map { a.getJSONObject(it) }.single { it.getString("name") == "post" }
        val sql = RoomSql.post(post.getLong("owner"), post.getLong("room"), post.getLong("post"), post.hex("body_hex"))
        assertEquals(post.getString("sql"), sql)
        val p = RoomSql.parsePost(sql)!!
        assertEquals(listOf(post.getLong("owner"), post.getLong("room"), post.getLong("post")), listOf(p.owner, p.room, p.post))
        assertContentEquals(post.hex("body_hex"), p.body)
        // Only that exact payload: anything more, another room's call or another post's id, is not a post.
        for (bad in listOf(sql + "; SELECT 1", sql.replace("room_post(${post.getLong("room")}, ", "room_post(5, "),
                           sql.replace(", ${post.getLong("post")})", ", 78)"), sql.replace("schema_${post.getLong("owner")}.", "schema_9."),
                           sql.replace("'\\x", "'\\X"), " $sql")) {
            assertNull(RoomSql.parsePost(bad), bad)
        }
        assertNull(RoomSql.parsePost(sql.replace("VALUES (${post.getLong("post")}, ", "VALUES (99999999999999999999, ")))
        val inv = (0 until a.length()).map { a.getJSONObject(it) }.single { it.getString("name") == "invitation content" }
        assertEquals(inv.getString("content_hex"), MessageV1.inviteContent(inv.getLong("owner"), inv.getLong("room"), inv.getString("note")).toHex())
        assertEquals(Triple(inv.getLong("owner"), inv.getLong("room"), inv.getString("note")), MessageV1.parseInvite(inv.hex("content_hex")))
    }

    @Test
    fun paddingSizes() {
        val key = RoomCrypto.newRoomKey()
        val sizes = listOf(0, 1, 210, 211, RoomCrypto.MAX_CONTENT).map { RoomCrypto.sealPost(key, 1, 2, 1, 3, 4, ByteArray(it), 0).size }
        assertEquals(listOf(256, 256, 256, 512, 30720), sizes)
        assertFailsWith<CryptoException> { RoomCrypto.sealPost(key, 1, 2, 1, 3, 4, ByteArray(RoomCrypto.MAX_CONTENT + 1), 0) }
    }

    @Test
    fun theKitsArePackaged() {
        for (k in Kit.entries) assertEquals(File(dir, "../../apps/messaging/${k.file}.sql").readText(), k.sql, k.file)
        assertTrue("CREATE TABLE ${Kit.DATA.table}" in Kit.DATA.sql)
        assertTrue("schemaname = 'schema_7'" in Kit.installedSql(7))
    }

    @Test
    fun canonicalJsonIsPythons() {
        // Python: json.dumps(..., separators=(",", ":"), sort_keys=True, ensure_ascii=False)
        assertEquals("{\"a\":[1,\"x\"],\"b\":\"é \\\"q\\\" / </  \",\"c\":null}",
            canonicalJson(JSONObject().put("c", JSONObject.NULL).put("b", "é \"q\" / </  ").put("a", JSONArray().put(1).put("x"))))
    }
}
