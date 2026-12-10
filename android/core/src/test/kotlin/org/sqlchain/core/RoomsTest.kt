package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A room's posts read from the pool before their block (docs/MESSAGING.md §6), and a room's
 * history with bodies that are missing or not what they claim. The node that lists the pool and
 * the authors whose tables hold the bodies cannot make up a post, or pass one off as another's.
 */
class RoomsTest {
    private val chainId = sha256("test chain".toByteArray())
    private val alice = Key.random()          // account 1, owns the room
    private val bob = Key.random()            // account 2, a member
    private val carol = Key.random()          // account 3, not a member
    private val owner = 1L
    private val room = 42L
    private val key = RoomCrypto.newRoomKey()
    private val keys = mapOf(1 to key)
    private val members = mapOf(1L to alice.pub, 2L to bob.pub)

    private fun entry(from: Key, accId: Long, payload: String, nonce: Long = 1, ready: Boolean = true): JSONObject {
        val tx = Tx(TxKind.EXEC, accId, nonce, 2000, payload).signed(from, chainId)
        return JSONObject().put("tx_hash", tx.txHash(chainId).toHex()).put("kind", "exec").put("acc_id", accId)
            .put("nonce", nonce).put("tx", tx.toJson()).put("pub", from.pub.toHex()).put("ready", ready)
    }

    private fun JSONObject.with(k: String, v: Any) = JSONObject(toString()).put(k, v)
    private fun seal(author: Long, post: Long, text: String, k: ByteArray = key, kind: Int = RoomCrypto.KIND_TEXT, r: Long = room) =
        RoomCrypto.sealPost(k, owner, r, 1, author, post, text.toByteArray(), 5, kind)

    @Test
    fun onlyWhatAMemberSignedAndWroteIsShown() {
        val good = entry(bob, 2, RoomSql.post(owner, room, 77, seal(2, 77, "before the block")))
        val got = Rooms.pooledFrom(JSONArray().put(good), keys, owner, room, members, chainId).single()
        assertEquals(listOf("before the block", 2L, 77L), listOf(got.message.text, got.author, got.post))
        assertEquals(good.getString("tx_hash"), got.txHash)

        val sig = good.getJSONObject("tx").getString("signature").hexToBytes()
        sig[63] = (sig[63].toInt() xor 1).toByte()
        val rejected = listOf(
            entry(carol, 3, RoomSql.post(owner, room, 77, seal(3, 77, "not a member"))),
            entry(carol, 3, RoomSql.post(owner, room, 77, seal(2, 77, "Bob's body"))),        // copied
            good.with("pub", carol.pub.toHex()),                                               // the node's word for the key
            entry(carol, 2, RoomSql.post(owner, room, 77, seal(2, 77, "as Bob"))),             // signed with another key
            good.with("tx", good.getJSONObject("tx").with("signature", sig.toHex())),
            good.with("acc_id", 1), good.with("tx_hash", "00".repeat(32)), good.with("ready", false), good.with("kind", "query"),
            entry(bob, 2, RoomSql.post(owner, room, 77, seal(2, 77, "and more")) + "; SELECT 1"),
            entry(bob, 2, RoomSql.post(owner, room, 78, seal(2, 77, "another id"))),
            entry(bob, 2, RoomSql.post(owner, room + 1, 77, seal(2, 77, "another room", r = room + 1))),
            entry(bob, 2, RoomSql.post(owner, room, 77, seal(2, 77, "old key", RoomCrypto.newRoomKey()))),
            entry(bob, 2, RoomSql.post(owner, room, 77, seal(2, 77, "{}", kind = RoomCrypto.KIND_META))),
        )
        assertEquals(emptyList(), Rooms.pooledFrom(JSONArray(rejected), keys, owner, room, members, chainId).map { it.txHash })
        assertEquals(emptyList(), Rooms.pooledFrom(JSONArray().put(good), keys, owner, room, members, sha256("other".toByteArray())))
        assertEquals(emptyList(), Rooms.pooledFrom(JSONArray().put(good), keys, owner, room, members - 2L, chainId))
    }

    @Test
    fun historyMarksDeletedAndUnreadablePosts() {
        fun row(seq: Long, author: Long, post: Long) = JSONArray(listOf(seq, author, post, 10 + seq, "2026-12-10", true))
        val rows = listOf(row(1, 2, 77), row(2, 2, 78), row(3, 3, 79), row(4, 2, 80), row(5, 1, 81))
        val bodies = mapOf(
            (2L to 77L) to seal(2, 77, "hello"),
            (3L to 79L) to seal(2, 77, "Bob's, in Carol's table"),
            (2L to 80L) to seal(2, 80, "{}", kind = RoomCrypto.KIND_META),
            (1L to 81L) to seal(1, 81, "from the owner"),
        )
        val got = Rooms.entries(keys, owner, room, rows, bodies)
        assertEquals(listOf("hello", null, null, null, "from the owner"), got.map { it.message?.text })
        assertEquals("deleted", got[1].status)
        assertTrue(got[2].status.startsWith("unreadable"), got[2].status)
        assertEquals("unreadable: metadata as a post", got[3].status)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), got.map { it.seq })
    }

    @Test
    fun keysOpenOnlyForTheirMember() {
        val st = RoomState.parse(owner, JSONObject()
            .put("room", room).put("kind", "group").put("epoch", 2).put("rekey_needed", false).put("last_seq", 3)
            .put("keep_blocks", JSONObject.NULL).put("max_posts", 1000).put("max_members", 64).put("role", "member").put("since", 0)
            .put("members", JSONArray().put(JSONObject().put("acc", 2).put("role", "member").put("since", 0).put("pub", bob.pub.toHex())))
            .put("keys", JSONArray()
                .put(JSONObject().put("epoch", 1).put("wrapped", RoomCrypto.wrapKey(bob.pub, owner, room, 1, 2, key).toHex()))
                .put(JSONObject().put("epoch", 2).put("wrapped", RoomCrypto.wrapKey(carol.pub, owner, room, 2, 2, key).toHex()))))
        assertEquals(setOf(1), st.keys(bob, 2).keys, "the copy made for another key is left out")
        assertEquals(emptySet(), st.keys(bob, 3).keys, "nor does a copy open for another account number")
        assertEquals(null, st.keepBlocks)
        assertEquals(false, st.isAdmin)
        assertEquals(setOf(2L), st.pubs.keys)
    }

    @Test
    fun theSqlIsThePythonReferences() {
        val w = mapOf(3L to byteArrayOf(3), 2L to byteArrayOf(2))
        assertEquals("SELECT room_create(5, 'group', ARRAY[2,3]::bigint[], ARRAY['\\x02','\\x03']::bytea[], NULL, NULL)",
            RoomSql.create(5, "group", w, null))
        assertEquals("SELECT schema_1.room_add(5, 4, 'admin', 2, ARRAY[2,3]::bigint[], ARRAY['\\x02','\\x03']::bytea[], '\\x09'::bytea)",
            RoomSql.add(1, 5, 4, "admin", 2, w, byteArrayOf(9)))
        assertEquals("SELECT 2::bigint AS author, id, body FROM schema_2.posts WHERE owner = 1 AND room = 5 AND id IN (7,8) " +
            "UNION ALL SELECT 3::bigint AS author, id, body FROM schema_3.posts WHERE owner = 1 AND room = 5 AND id IN (1)",
            RoomSql.bodies(1, 5, listOf(3L to 1L, 2L to 8L, 2L to 7L)))
        assertEquals(null, RoomSql.bodies(1, 5, emptyList()))
        assertEquals("DELETE FROM posts WHERE owner = 1 AND room = 5", RoomSql.deleteRoomPosts(1, 5))
        assertEquals("SELECT schema_1.room_post(5, ", RoomSql.poolFilter(1, 5))
    }

    /** The node's errors for an owner without rooms (its account gone, or no kit): only those. */
    @Test
    fun anOwnerWithoutTheKitHasNoRooms() {
        assertTrue(Rooms.kitMissing("schema \"schema_999999\" does not exist"))
        assertTrue(Rooms.kitMissing("function schema_15.my_rooms() does not exist"))
        assertFalse(Rooms.kitMissing("function schema_15.room_state(integer) does not exist"))
        assertFalse(Rooms.kitMissing("permission denied for schema schema_15"))
        assertFalse(Rooms.kitMissing("canceling statement due to statement timeout"))
    }
}
