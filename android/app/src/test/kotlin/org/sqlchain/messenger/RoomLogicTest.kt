package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Post
import org.sqlchain.core.PooledPost
import org.sqlchain.core.RoomCrypto
import org.sqlchain.core.RoomEntry
import org.sqlchain.core.RoomRef
import org.sqlchain.core.Kit
import org.sqlchain.messenger.ui.chatPreview
import org.sqlchain.messenger.ui.missingKits
import org.sqlchain.messenger.ui.openableLink
import org.sqlchain.messenger.ui.requestLine
import org.sqlchain.messenger.ui.roomRefs
import org.sqlchain.messenger.ui.roomSubtitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Chats as rooms (RoomSync.kt, docs/MESSAGING.md §3): which rooms the app reads, how their history
 * and the pool become the messages it shows, and what it follows. No device, no node.
 */
class RoomLogicTest {
    private val me = 5L

    private fun ref(owner: Long, room: Long, lastSeq: Long = 0, epoch: Int = 1, role: String = "member", kind: String = "group") =
        RoomRef(owner, room, kind, role, epoch, lastSeq)

    private fun info(owner: Long, room: Long, readSeq: Long = 0, epoch: Int = 1, role: String = "member", kind: String = "group",
                     members: List<Long> = listOf(owner, me), gone: Boolean = false, name: String? = null, since: Long = 0) =
        RoomInfo(owner, room, kind, role, epoch, name, members.map { Member(it, if (it == owner) "owner" else "member") },
            lastSeq = readSeq, readSeq = readSeq, gone = gone, sinceMs = since)

    private fun post(text: String, kind: Int = RoomCrypto.KIND_TEXT, sent: Long = 1_000) =
        Post(1, kind, sent, text.toByteArray())

    private fun entry(seq: Long, author: Long, post: Long, text: String? = "m$seq", status: String = "ok", kind: Int = RoomCrypto.KIND_TEXT) =
        RoomEntry(seq, author, post, height = 10 + seq, at = "2026-12-11 10:00:00+00",
            body = if (text == null) null else ByteArray(8), message = if (text == null || status != "ok") null else post(text, kind), status = status)

    // which rooms to read ------------------------------------------------------------------------

    @Test
    fun aRoomIsReadWhenNewOrChanged() {
        val known = listOf(
            info(7, 1, readSeq = 3),              // unchanged
            info(7, 2, readSeq = 3),              // new posts
            info(8, 3, readSeq = 3, epoch = 1),   // members changed: a new epoch
            info(8, 4, readSeq = 3, role = "member"),
        )
        val answered = mapOf(
            7L to listOf(ref(7, 1, 3), ref(7, 2, 5), ref(7, 9, 0)),
            8L to listOf(ref(8, 3, 3, epoch = 2), ref(8, 4, 3, role = "admin")),
        )
        val u = updateRooms(known, answered, now = 99)
        assertEquals(listOf(2L, 3L, 4L, 9L), u.toRead.map { it.room })
        assertEquals(emptyList(), u.gone)
        val new = u.rooms.single { it.room == 9L }
        assertEquals(0, new.epoch, "read before it is known: its key comes with its state")
        assertEquals(99L, new.sinceMs)
        assertEquals(5L, u.rooms.single { it.room == 2L }.lastSeq)
        assertEquals(3L, u.rooms.single { it.room == 2L }.readSeq, "read up to where it was: the history read moves it")
    }

    /** A room its owner no longer lists is gone (deleted, or this account removed or left); an
     *  owner that did not answer (a failed query) leaves its rooms as they were. */
    @Test
    fun aRoomNotListedByItsOwnerIsGone() {
        val known = listOf(info(7, 1), info(7, 2), info(8, 3))
        val u = updateRooms(known, mapOf(7L to listOf(ref(7, 1))), now = 0)
        assertEquals(listOf("7/2"), u.gone)
        assertEquals(listOf(false, true, false), u.rooms.map { it.gone })
        // Gone stays gone (not reported again); listed again (added back), it is read again.
        val again = updateRooms(u.rooms, mapOf(7L to listOf(ref(7, 1))), now = 0)
        assertEquals(emptyList(), again.gone)
        val back = updateRooms(u.rooms, mapOf(7L to listOf(ref(7, 1), ref(7, 2))), now = 0)
        assertEquals(listOf(2L), back.toRead.map { it.room })
        assertFalse(back.rooms.single { it.room == 2L }.gone)
        // An owner without the rooms kit answers with no rooms: its known rooms are gone.
        assertEquals(listOf("8/3"), updateRooms(known, mapOf(8L to emptyList()), 0).gone)
    }

    /** A room made here is listed by the sync while its block comes (an e2e run caught it twice,
     *  and the chat list, keyed by room, crashed): it stays once, as the sync read it. */
    @Test
    fun aRoomMadeHereThatTheSyncListedFirstIsListedOnce() {
        val made = info(me, 4, members = listOf(me, 9), kind = "direct", role = "owner")
        val synced = updateRooms(listOf(info(7, 1)), mapOf(me to listOf(ref(me, 4, 2, role = "owner", kind = "direct"))), now = 50).rooms
        val rs = withRoom(synced, made)
        assertEquals(listOf("7/1", "$me/4"), rs.map { it.key })
        assertEquals(2L, rs.last().lastSeq, "the sync's, with what it read")
        // Not listed yet: added.
        assertEquals(listOf("7/1", "$me/4"), withRoom(listOf(info(7, 1)), made).map { it.key })
        // The chat list has one row each.
        val rows = chatRows(rs, emptyList(), emptyMap(), { it.key }).map { it.room.key }
        assertEquals(setOf("7/1", "$me/4"), rows.toSet())
        assertEquals(rows.size, rows.toSet().size)
    }

    // history and pool ----------------------------------------------------------------------------

    @Test
    fun theHistoryCompletesSentMessagesAndAddsTheOthers() {
        val mine = ChatMessage(100, 7, 1, me, true, "hello", 500, MsgState.POOLED, post = 41, txHash = "aa")
        val got = mergeEntries(
            listOf(mine), 7, 1, me,
            listOf(entry(1, me, 41, "hello"), entry(2, 9, 77, "hi there"), entry(3, 9, 78, null, "unreadable: cannot decrypt"),
                entry(4, 8, 79, null, "deleted")),
            firstLocalId = 200, now = 0,
        )
        assertEquals(listOf(MsgState.SENT, MsgState.RECEIVED, MsgState.UNREADABLE, MsgState.DELETED), got.map { it.state })
        assertEquals(listOf(1L, 2L, 3L, 4L), got.map { it.seq })
        assertEquals(listOf(100L, 200L, 201L, 202L), got.map { it.localId }, "the sent one keeps its place")
        assertEquals("aa", got[0].txHash)
        assertEquals("cannot decrypt", got[2].error)
        assertEquals(listOf(true, false, false, false), got.map { it.outgoing })
        // Read again (a restart before the cursor moved): nothing new.
        assertEquals(got, mergeEntries(got, 7, 1, me, listOf(entry(2, 9, 77, "hi there")), 300, 0))
        // Deleted later by its writer: the message says so, in its place.
        val deleted = mergeEntries(got, 7, 1, me, listOf(entry(2, 9, 77, null, "deleted")), 300, 0)
        assertEquals(MsgState.DELETED, deleted[1].state)
        assertEquals(got.size, deleted.size)
    }

    @Test
    fun aPostOfThisAccountFromAnotherPhoneCountsAsSent() {
        val got = mergeEntries(emptyList(), 7, 1, me, listOf(entry(1, me, 5, "from my tablet")), 1, 0)
        assertEquals(MsgState.SENT, got.single().state)
        assertTrue(got.single().outgoing)
    }

    @Test
    fun postsFromThePoolAreShownOnceAndSettleInTheirBlock() {
        val p1 = PooledPost("t1", 9, 77, ByteArray(8), post("before the block"))
        val own = PooledPost("t2", me, 41, ByteArray(8), post("mine"))
        val shown = mergePooledPosts(emptyList(), 7, 1, me, listOf(p1, own, p1), firstLocalId = 10)
        assertEquals(listOf("before the block"), shown.map { it.text }, "own posts are there since they were sent")
        assertEquals(MsgState.POOLED, shown.single().state)
        assertEquals(shown, mergePooledPosts(shown, 7, 1, me, listOf(p1), 20), "listed again: nothing new")
        // Its history entry completes it in place; the pool still listing it adds nothing.
        val inBlock = mergeEntries(shown, 7, 1, me, listOf(entry(1, 9, 77, "before the block")), 30, 0)
        assertEquals(listOf(10L to MsgState.RECEIVED), inBlock.map { it.localId to it.state })
        assertEquals(inBlock, mergePooledPosts(inBlock, 7, 1, me, listOf(p1), 40))
        // The same post in another room is another message.
        assertEquals(2, mergePooledPosts(inBlock, 7, 2, me, listOf(PooledPost("t3", 9, 77, ByteArray(8), post("x"))), 50).size)
    }

    @Test
    fun poolPostsThatNeverReachTheRoomGoAway() {
        val ms = mergePooledPosts(emptyList(), 7, 1, me, listOf(
            PooledPost("ok", 9, 1, ByteArray(8), post("a")),
            PooledPost("refused", 9, 2, ByteArray(8), post("b")),
            PooledPost("dropped", 9, 3, ByteArray(8), post("c")),
        ), 1) + ChatMessage(9, 7, 1, me, true, "mine", 1, MsgState.POOLED, post = 4, txHash = "mine")
        val a = settlePooledPost(ms, "ok", JSONObject().put("status", "ok").put("height", 21))
        assertEquals(MsgState.RECEIVED to 21L, a.first { it.txHash == "ok" }.let { it.state to it.height })
        // Refused in its block: the writer was removed meanwhile, or is not a member.
        val b = settlePooledPost(a, "refused", JSONObject().put("status", "error").put("height", 21))
        val c = settlePooledPost(b, "dropped", null)
        assertEquals(listOf("a", "mine"), c.map { it.text })
        assertEquals(c, settlePooledPost(c, "mine", null), "a sent post is settled by its own send")
    }

    // what to ask and follow --------------------------------------------------------------------------

    @Test
    fun theOwnersAskedAreThoseThatMayHaveARoomWithThisAccount() {
        val contacts = listOf(Contact(8, "02", "B"), Contact(9, "02", "C"))
        val rooms = listOf(info(10, 1), info(11, 1, gone = true))
        val requests = listOf(Request(1, 12, "02", "", 0, MsgState.RECEIVED, owner = 12, room = 3),
            Request(2, 13, "02", "hi", 0, MsgState.RECEIVED))
        assertEquals(setOf(me, 8L, 9L, 10L, 12L), ownersToCheck(me, true, contacts, rooms, requests, emptySet()))
        assertEquals(setOf(8L, 10L, 12L), ownersToCheck(me, false, contacts, rooms, requests, setOf(9L)),
            "without its own rooms table; one known to have none is not asked")
    }

    /** GET /events takes at most 256 tables and 64 texts to look for. */
    @Test
    fun theEventFiltersStayWithinTheNodesLimits() {
        assertEquals(listOf("schema_7.rooms", "schema_7.members", "schema_7.room_log"), eventTables(listOf(7)))
        assertEquals(MAX_EVENT_TABLES, eventTables((1L..500L).toList()).size)
        val rooms = (1L..100L).map { info(7, it) }
        val c = eventContains(me, true, rooms) { k -> k.substringAfter('/').toLong() }
        assertEquals(MAX_EVENT_CONTAINS, c.size)
        assertEquals("schema_5.send(", c.first(), "requests to the inbox first")
        assertEquals("SELECT schema_7.room_post(100, ", c[1], "then the most recent room")
        assertEquals(listOf("SELECT schema_7.room_post(1, "), eventContains(me, false, listOf(info(7, 1), info(7, 2, gone = true))) { 0 })
    }

    // what the screens show ------------------------------------------------------------------------

    @Test
    fun roomTitles() {
        val names = mapOf(8L to "Ana", 9L to "Bo", 10L to "Cy", 11L to "Di")
        val nameOf = { a: Long -> names[a] ?: "Account #$a" }
        assertEquals("Ana", roomTitle(info(me, 1, kind = "direct", members = listOf(me, 8)), me, nameOf))
        assertEquals("Ana", roomTitle(info(8, 1, kind = "direct", members = listOf(8, me)), me, nameOf))
        assertEquals("Ana", roomTitle(info(8, 1, kind = "direct", members = emptyList()), me, nameOf), "before its state is read")
        assertEquals("Trip", roomTitle(info(8, 1, name = "Trip", members = listOf(8, me, 9)), me, nameOf))
        assertEquals("Ana, Bo, Cy +1", roomTitle(info(8, 1, members = listOf(8, me, 9, 10, 11)), me, nameOf))
        assertEquals("Group #1234", roomTitle(info(me, 991234, members = listOf(me)), me, nameOf))
        assertEquals("Untitled document", roomTitle(info(me, 1, kind = "doc", members = listOf(me)), me, nameOf))
    }

    @Test
    fun aDirectChatWithSomeoneIsFoundWhoeverStartedIt() {
        val rooms = listOf(
            info(8, 1, kind = "group", members = listOf(8, me)),
            info(8, 2, kind = "direct", members = listOf(8, me), gone = true),
            info(8, 3, kind = "direct", members = listOf(8, me)),
            info(me, 4, kind = "direct", members = listOf(me, 9)),
        )
        assertEquals(3L, directRoomWith(rooms, me, 8)?.room)
        assertEquals(4L, directRoomWith(rooms, me, 9)?.room)
        assertNull(directRoomWith(rooms, me, 10))
    }

    @Test
    fun theChatListOrdersByActivityAndCountsUnread() {
        val rooms = listOf(info(7, 1, since = 50), info(7, 2, since = 10), info(me, 3, kind = "doc", since = 900))
        val ms = listOf(
            ChatMessage(1, 7, 2, 9, false, "a", 100, MsgState.RECEIVED),
            ChatMessage(2, 7, 2, me, true, "b", 200, MsgState.SENT),
            ChatMessage(3, 7, 2, 9, false, "c", 300, MsgState.RECEIVED),
            ChatMessage(4, 7, 2, 9, false, "d", 400, MsgState.DELETED),
        )
        val rows = chatRows(rooms, ms, mapOf("7/2" to 1L), { it.key })
        assertEquals(listOf("7/2", "7/1"), rows.map { it.title }, "documents are listed on the Data tab")
        assertEquals(listOf(1, 0), rows.map { it.unread }, "not the read, own or deleted ones")
        assertEquals(4L, rows.first().last?.localId)
        assertEquals(50L, rows[1].activityMs, "an empty room by when it was found")
        assertEquals(listOf("5/3"), chatRows(rooms, ms, emptyMap(), { it.key }, setOf("doc")).map { it.title })
    }

    /** A shared document shows its latest version: by its place in the history; one still in
     *  the pool after all; not one that failed, was deleted or cannot be read. */
    @Test
    fun aDocumentShowsItsLatestVersion() {
        fun v(id: Long, seq: Long?, state: MsgState, kind: Int = RoomCrypto.KIND_DOC) =
            ChatMessage(id, 7, 1, 9, false, "v$id", id, state, seq = seq, kind = kind)
        val ms = listOf(v(1, 1, MsgState.RECEIVED), v(5, 2, MsgState.RECEIVED), v(3, 3, MsgState.RECEIVED),
            v(4, null, MsgState.FAILED), v(6, 4, MsgState.DELETED), v(7, 5, MsgState.RECEIVED, RoomCrypto.KIND_TEXT))
        assertEquals("v3", latestVersion(ms, "7/1")?.text, "by history, not by local id")
        assertEquals("v8", latestVersion(ms + v(8, null, MsgState.POOLED), "7/1")?.text)
        assertNull(latestVersion(ms, "7/2"))
    }

    @Test
    fun chatListLines() {
        val nameOf = { a: Long -> "Ana" }
        val g = info(7, 1)
        val m = ChatMessage(1, 7, 1, 8, false, "hi", 1, MsgState.RECEIVED)
        assertEquals("Ana: hi", chatPreview(g, m, nameOf))
        assertEquals("hi", chatPreview(g.copy(kind = "direct"), m, nameOf))
        assertEquals("Not sent: yo", chatPreview(g, m.copy(outgoing = true, text = "yo", state = MsgState.FAILED), nameOf))
        assertEquals("Deleted message", chatPreview(g, m.copy(state = MsgState.DELETED), nameOf))
        assertEquals("2 members", chatPreview(g, null, nameOf))
        assertTrue("no longer" in chatPreview(g.copy(gone = true), m, nameOf))
        assertEquals("end-to-end encrypted", roomSubtitle(g.copy(kind = "direct")))
        assertEquals("2 members · end-to-end encrypted", roomSubtitle(g))
    }

    @Test
    fun requestLines() {
        val r = Request(1, 8, "02", "", 0, MsgState.RECEIVED)
        assertEquals("Wants to be your contact", requestLine(r))
        assertEquals("Wants to be your contact: “hello”", requestLine(r.copy(text = "hello")))
        assertEquals("Invites you to a chat: “trip”", requestLine(r.copy(owner = 8, room = 3, text = "trip")))
        assertEquals("Could not be read: bad", requestLine(r.copy(error = "bad")))
    }

    @Test
    fun accountsForANewRoom() {
        assertEquals(listOf("8", "9", "12", "02ab"), roomRefs(listOf(8, 9), "#12, 02ab\n 9;"))
        assertEquals(emptyList(), roomRefs(emptyList(), " , ;"))
    }

    /** The app offers only the tables the account lacks, and nothing while it does not know. */
    @Test
    fun onlyMissingTablesAreOffered() {
        assertEquals(emptyList(), missingKits(null, Kit.entries))
        assertEquals(listOf(Kit.POSTS, Kit.ROOMS), missingKits(setOf(Kit.INBOX, Kit.DATA), listOf(Kit.INBOX, Kit.POSTS, Kit.ROOMS)))
    }

    /** A shared link opens in the browser only if it is a web address: not an intent:, file: or
     *  javascript: one a contact could slip in. */
    @Test
    fun onlyWebLinksOpen() {
        assertTrue(openableLink("https://example.org/doc.csv"))
        assertTrue(openableLink("http://10.0.0.2:8080/x"))
        listOf("javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/x", "content://x", "https://", "https://a b",
            "ftp://x").forEach { assertFalse(openableLink(it), it) }
    }
}
