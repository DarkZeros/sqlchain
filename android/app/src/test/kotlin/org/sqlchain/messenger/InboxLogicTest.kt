package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Kit
import org.sqlchain.core.Message
import org.sqlchain.core.MessageV1
import org.sqlchain.core.Pooled
import org.sqlchain.core.Received
import org.sqlchain.core.sha256
import org.sqlchain.core.toHex
import org.sqlchain.messenger.ui.requestLine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The inbox brings requests to be a contact and invitations to rooms (docs/MESSAGING.md §1). A
 * downloaded one is kept on the phone before anything is deleted, and deleted from the chain only
 * after the chosen delay. (A message was lost: the app moved its cursor past it, then waited
 * minutes for the block of its delete before showing it, and was closed meanwhile.)
 */
class InboxLogicTest {
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val pub = "00".repeat(33)

    @Test
    fun deletedAfterTheChosenDelay() {
        val rows = listOf(Downloaded(1, 7, 0), Downloaded(2, 8, 2 * hour), Downloaded(3, 7, 5 * hour))
        assertEquals(1L, deletionDue(rows, 0, 0), "right after download")
        assertNull(deletionDue(rows, day, 23 * hour))
        assertEquals(1L, deletionDue(rows, day, day))
        assertEquals(2L, deletionDue(rows, day, day + 3 * hour))
        assertEquals(3L, deletionDue(rows, hour, 6 * hour))
        assertNull(deletionDue(rows, NEVER, 1000 * day))
        assertNull(deletionDue(emptyList(), 0, day))
    }

    /** The inbox refuses a sender with max_pending stored requests, and everyone at max_total:
     *  everything goes before either. (The app deleted at 40 per sender, the version 1.0 inbox's
     *  limit being 50; version 1.1 refuses at 10, so a sender was refused long before.) */
    @Test
    fun deletedSoonerWhenTheInboxFillsUp() {
        val rows = (1L..DELETE_AT_PER_SENDER.toLong()).map { Downloaded(it, 7, it) } + Downloaded(100, 8, 100)
        assertEquals(100L, deletionDue(rows, day, 200))
        assertNull(deletionDue(rows.drop(1), day, 200))
        assertNull(deletionDue(rows, NEVER, 200), "never is never")
        val many = (1L..DELETE_AT_TOTAL.toLong()).map { Downloaded(it, 1000 + it, it) }
        assertEquals(DELETE_AT_TOTAL.toLong(), deletionDue(many, day, 200))
        assertNull(deletionDue(many.drop(1), day, 200))
    }

    /** The thresholds are below the limits of the inbox kit the app installs. */
    @Test
    fun deletionThresholdsAreBelowTheInboxLimits() {
        fun default(column: String) = assertNotNull(
            Regex("""\b$column\s+int\s+NOT NULL DEFAULT (\d+)""").find(Kit.INBOX.sql), "$column in inbox.sql",
        ).groupValues[1].toInt()
        assertTrue(DELETE_AT_PER_SENDER < default("max_pending"), "per sender")
        assertTrue(DELETE_AT_TOTAL < default("max_total"), "in all")
    }

    private fun text(t: String) = Message(ByteArray(33), 1_796_853_322_357, MessageV1.KIND_TEXT, t.toByteArray())
    private fun invite(owner: Long, room: Long, note: String) =
        Message(ByteArray(33), 1_796_853_322_357, MessageV1.KIND_INVITE, MessageV1.inviteContent(owner, room, note))

    private fun row(id: Long, m: Message?, sender: Long = 7, problem: String? = null) = Received(
        id, sender, ByteArray(33), height = 18, sentAt = "2026-12-09 21:55:22+00", message = m, problem = problem,
    )

    @Test
    fun requestsAndInvitationsAreReadFromTheInbox() {
        val got = mergeReceived(listOf(row(1, text("hello! add me")), row(2, invite(9, 77, "our trip"), sender = 9)), emptyList(), 1000, 5)
        assertEquals(
            listOf(
                Request(1000, 7, pub, "hello! add me", 1_796_853_322_357, MsgState.RECEIVED, inboxId = 1),
                Request(1001, 9, pub, "our trip", 1_796_853_322_357, MsgState.RECEIVED, owner = 9, room = 77, inboxId = 2),
            ),
            got,
        )
        assertFalse(got[0].isInvitation)
        assertTrue(got[1].isInvitation)
        // The app stopped after saving them, before its cursor: rows 1 and 2 come again.
        val again = mergeReceived(listOf(row(1, text("hello! add me")), row(2, invite(9, 77, "")), row(3, text("third"))), got, 2000, 6)
        assertEquals(listOf("hello! add me", "our trip", "third"), again.map { it.text })
        assertEquals(listOf(1L, 2L, 3L), again.map { it.inboxId })
    }

    /** An invitation is only a pointer: one that does not parse, or a kind the app does not know,
     *  is shown as unreadable, not acted on. */
    @Test
    fun malformedRequestsAreKeptAsUnreadable() {
        assertEquals(RequestContent("note", 9, 77), requestContent(invite(9, 77, "note"), null))
        val short = Message(ByteArray(33), 1, MessageV1.KIND_INVITE, ByteArray(15))
        assertEquals("a malformed invitation", requestContent(short, null).error)
        assertNull(requestContent(short, null).room, "no room to join")
        assertEquals("a message of an unknown kind (9)", requestContent(Message(ByteArray(33), 1, 9, ByteArray(4)), null).error)
        val bad = mergeReceived(listOf(Received(3, 9, null, 18, "2026-12-09 21:55:22+00", null, "cannot decrypt")), emptyList(), 1, 0).single()
        assertEquals(MsgState.UNREADABLE, bad.state)
        assertEquals(1_796_853_322_000, bad.timeMs)
        assertEquals("cannot decrypt", bad.error)
        // Written by another account than the one that sent it: not shown as theirs.
        val forged = mergeReceived(listOf(row(4, invite(9, 77, "x"), problem = "written by another account")), emptyList(), 1, 0).single()
        assertNull(forged.room)
        assertEquals(MsgState.UNREADABLE, forged.state)
    }

    /** Invited to a shared document, the app said "Invites you to a chat": the invitation did not
     *  say what the room was. Kind 3 does (docs/MESSAGING.md §2), from the request to its line. */
    @Test
    fun anInvitationToADocumentSaysSo() {
        val doc = Message(ByteArray(33), 1_796_853_322_357, MessageV1.KIND_INVITE_DOC, MessageV1.inviteContent(9, 78, "the budget"))
        assertEquals(RequestContent("the budget", 9, 78, doc = true), requestContent(doc, null))
        val got = mergeReceived(listOf(row(1, invite(9, 77, "")), row(2, doc, sender = 9)), emptyList(), 1, 5)
        assertEquals(listOf(false, true), got.map { it.doc })
        assertEquals("Invites you to a chat", requestLine(got[0]))
        assertEquals("Invites you to a document: “the budget”", requestLine(got[1]))
        val pooled = mergePooled(listOf(pooled("t1", 9, doc)), emptyList(), 10) { true }.single()
        assertTrue(pooled.doc && pooled.isInvitation)
        assertEquals("document", pooled.roomNoun)
        // Saved before invitations said so: a chat, as it was shown then.
        val old = JSONObject(got[1].toJson().toString()).apply { remove("doc") }
        assertFalse(Request.fromJson(old).doc)
    }

    @Test
    fun requestsAreSavedWithEverything() {
        val r = Request(1, 7, pub, "hi", 5, MsgState.RECEIVED, 9, 77, answered = true, inboxId = 42, txHash = "aa", bodyHash = "bb", doc = true)
        assertEquals(r, Request.fromJson(JSONObject(r.toJson().toString())))
        val plain = Request(2, 7, pub, "hi", 5, MsgState.UNREADABLE, error = "bad")
        assertEquals(plain, Request.fromJson(JSONObject(plain.toJson().toString())))
    }

    // Requests read from the pool, before their block (docs/ANDROID.md §6).

    private fun pooled(tx: String, sender: Long, m: Message) = Pooled(tx, sender, ByteArray(33), "body of $tx".toByteArray(), m)

    private fun inboxRow(id: Long, p: Pooled, sender: Long = p.senderAcc, ok: Boolean = true) = Received(
        id, sender, ByteArray(33), height = 20, sentAt = "2026-12-09 21:55:22+00", message = p.message,
        problem = if (ok) null else "written by another account than the one that sent it", bodyHash = sha256(p.body).toHex(),
    )

    @Test
    fun aRequestFromThePoolIsShownAtOnceAndItsBlockCompletesIt() {
        val p = pooled("aa", 7, invite(7, 5, "join"))
        val shown = mergePooled(listOf(p), emptyList(), 100) { true }
        assertEquals(listOf(Request(100, 7, pub, "join", 1_796_853_322_357, MsgState.POOLED, 7, 5, txHash = "aa", bodyHash = p.bodyHash)), shown)
        assertEquals(shown, mergePooled(listOf(p), shown, 200) { true }, "listed again: nothing new")
        val done = mergeReceived(listOf(inboxRow(5, p)), shown, 300, 0)
        assertEquals(listOf(shown.single().copy(state = MsgState.RECEIVED, inboxId = 5)), done)
        assertEquals(done, mergePooled(listOf(p), done, 400) { true }, "still listed for a moment: nothing new")
        // Another account's copy of the body is another request, and not a readable one.
        val copy = mergeReceived(listOf(inboxRow(6, p, sender = 9, ok = false)), done, 500, 0)
        assertEquals(listOf(MsgState.RECEIVED, MsgState.UNREADABLE), copy.map { it.state })
        assertEquals(listOf(7L, 9L), copy.map { it.sender })
    }

    @Test
    fun poolRequestsTheInboxWouldRefuseAreNotShown() {
        val contacts = listOf(
            Contact(7, "02".repeat(33), "Blocked", allowed = false),
            Contact(8, "02".repeat(33), "Allowed", allowed = true),
            Contact(10, "02".repeat(33), "Not listed"),
        )
        assertEquals(listOf(false, true, true, true), listOf(7L, 8L, 9L, 10L).map { inboxAccepts(it, contacts, open = true) })
        assertEquals(listOf(false, true, false, false), listOf(7L, 8L, 9L, 10L).map { inboxAccepts(it, contacts, open = false) })
        val all = listOf(7L, 8L, 9L).map { pooled("tx$it", it, text("from $it")) }
        assertEquals(listOf(8L), mergePooled(all, emptyList(), 1) { inboxAccepts(it.senderAcc, contacts, false) }.map { it.sender })
    }

    @Test
    fun poolRequestsThatNeverReachTheInboxGoAway() {
        val rs = mergePooled(listOf(pooled("aa", 7, text("a")), pooled("bb", 7, text("b")), pooled("cc", 7, text("c"))), emptyList(), 1) { true }
        val delivered = settlePooled(rs, "aa", JSONObject().put("status", "ok").put("height", 21))
        assertEquals(MsgState.RECEIVED, delivered.first { it.txHash == "aa" }.state)
        val refused = settlePooled(delivered, "bb", JSONObject().put("status", "error").put("height", 21))
        val dropped = settlePooled(refused, "cc", null)
        assertEquals(listOf("a"), dropped.map { it.text })
        assertEquals(dropped, settlePooled(dropped, "zz", null))
        val row = mergeReceived(listOf(inboxRow(3, pooled("aa", 7, text("a")))), dropped, 50, 0)
        assertEquals(listOf(3L), row.map { it.inboxId }, "its inbox row gives it the id to delete it by")
    }

    @Test
    fun delayLabels() {
        assertEquals(listOf("Right after download", "After 1 hour", "After 1 day", "After 7 days", "After 30 days", "Never"),
            DELETE_DELAYS.map(::deleteDelayLabel))
        assertEquals(day, DEFAULT_DELETE_AFTER_MS)
    }
}
