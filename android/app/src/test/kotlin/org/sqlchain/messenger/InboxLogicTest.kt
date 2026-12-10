package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Message
import org.sqlchain.core.MessageV1
import org.sqlchain.core.Pooled
import org.sqlchain.core.Received
import org.sqlchain.core.sha256
import org.sqlchain.core.toHex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Receiving: a downloaded message is kept on the phone before anything is deleted, and deleted
 * from the chain only after the chosen delay. (A message was lost: the app moved its cursor past
 * it, then waited minutes for the block of its delete before showing it, and was closed meanwhile.)
 */
class InboxLogicTest {
    private val hour = 3_600_000L
    private val day = 24 * hour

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

    /** The inbox refuses a sender with 50 stored messages: everything goes before that. */
    @Test
    fun deletedSoonerWhenOneSenderHasManyStored() {
        val rows = (1L..DELETE_AT_PER_SENDER.toLong()).map { Downloaded(it, 7, it) } + Downloaded(100, 8, 100)
        assertEquals(100L, deletionDue(rows, day, 200))
        assertNull(deletionDue(rows.drop(1), day, 200))
        assertNull(deletionDue(rows, NEVER, 200), "never is never")
    }

    private fun row(id: Long, text: String, sender: Long = 7) = Received(
        id, sender, ByteArray(33), height = 18, sentAt = "2026-12-09 21:55:22+00",
        message = Message(ByteArray(33), 1_796_853_322_357, MessageV1.KIND_TEXT, text.toByteArray()), problem = null,
    )

    @Test
    fun aRepeatedDownloadAddsNothing() {
        val first = mergeReceived(listOf(row(1, "hello! testing!")), emptyList(), 1000, 5)
        assertEquals(listOf(ChatMessage(1000, 7, false, "hello! testing!", 1_796_853_322_357, MsgState.RECEIVED, 18, null, 1)), first)
        // The app stopped after saving the message, before its cursor: rows 1 and 2 come again.
        val again = mergeReceived(listOf(row(1, "hello! testing!"), row(2, "second")), first, 2000, 6)
        assertEquals(listOf("hello! testing!", "second"), again.map { it.text })
        assertEquals(listOf(1L, 2L), again.map { it.inboxId })
    }

    @Test
    fun unreadableRowsAreKeptWithTheirTime() {
        val bad = Received(3, 9, null, 18, "2026-12-09 21:55:22+00", null, "cannot decrypt")
        val m = mergeReceived(listOf(bad), emptyList(), 1, 0).single()
        assertEquals(MsgState.UNREADABLE, m.state)
        assertEquals(1_796_853_322_000, m.timeMs)
        assertEquals("cannot decrypt", m.error)
    }

    @Test
    fun messagesKeepTheirInboxRow() {
        val m = ChatMessage(1, 7, false, "hi", 5, MsgState.RECEIVED, 18, null, 42, "aa", "bb")
        assertEquals(m, ChatMessage.fromJson(JSONObject(m.toJson().toString())))
        val old = JSONObject(m.toJson().toString()).apply { remove("inbox_id"); remove("tx_hash"); remove("body_hash") }  // saved by 0.3.0
        val read = ChatMessage.fromJson(old)
        assertNull(read.inboxId)
        assertNull(read.txHash)
        assertNull(read.bodyHash)
        val pooled = ChatMessage(2, 7, false, "hi", 5, MsgState.POOLED, txHash = "aa", bodyHash = "bb")
        assertEquals(pooled, ChatMessage.fromJson(JSONObject(pooled.toJson().toString())))
    }

    // Messages read from the pool, before their block (docs/ANDROID.md §6). They arrived only with
    // their block, which took minutes; now the app shows them at the next check.

    private fun pooled(tx: String, sender: Long, text: String) = Pooled(
        tx, sender, ByteArray(33), "body of $text".toByteArray(),
        Message(ByteArray(33), 1_796_853_400_000, MessageV1.KIND_TEXT, text.toByteArray()),
    )

    private fun inboxRow(id: Long, p: Pooled, sender: Long = p.senderAcc, ok: Boolean = true) = Received(
        id, sender, ByteArray(33), height = 20, sentAt = "2026-12-09 21:55:22+00", message = p.message,
        problem = if (ok) null else "written by another account than the one that sent it", bodyHash = sha256(p.body).toHex(),
    )

    @Test
    fun aMessageFromThePoolIsShownAtOnceAndItsBlockCompletesIt() {
        val p = pooled("aa", 7, "before the block")
        val shown = mergePooled(listOf(p), emptyList(), 100) { true }
        assertEquals(listOf(ChatMessage(100, 7, false, "before the block", 1_796_853_400_000, MsgState.POOLED,
            txHash = "aa", bodyHash = p.bodyHash)), shown)
        assertEquals(shown, mergePooled(listOf(p), shown, 200) { true }, "listed again: nothing new")

        // The block brings its inbox row: the same message, now with its row and block, in its place.
        val done = mergeReceived(listOf(inboxRow(5, p)), shown, 300, 0)
        assertEquals(listOf(shown.single().copy(state = MsgState.RECEIVED, height = 20, inboxId = 5)), done)
        assertEquals(done, mergePooled(listOf(p), done, 400) { true }, "still listed for a moment: nothing new")

        // Another account's copy of the body is another message, and not a readable one.
        val copy = mergeReceived(listOf(inboxRow(6, p, sender = 9, ok = false)), done, 500, 0)
        assertEquals(listOf(MsgState.RECEIVED, MsgState.UNREADABLE), copy.map { it.state })
        assertEquals(listOf(7L, 9L), copy.map { it.peerAcc })
        // A message the phone got from its block first is not shown again from the pool.
        val fromBlock = mergeReceived(listOf(inboxRow(1, pooled("bb", 8, "fast block"))), emptyList(), 1, 0)
        assertEquals(fromBlock, mergePooled(listOf(pooled("bb", 8, "fast block")), fromBlock, 2) { true })
    }

    @Test
    fun poolMessagesTheInboxWouldRefuseAreNotShown() {
        val contacts = listOf(
            Contact(7, "02".repeat(33), "Blocked", allowed = false),
            Contact(8, "02".repeat(33), "Allowed", allowed = true),
            Contact(10, "02".repeat(33), "Not listed"),
        )
        assertEquals(listOf(false, true, true, true), listOf(7L, 8L, 9L, 10L).map { inboxAccepts(it, contacts, open = true) })
        assertEquals(listOf(false, true, false, false), listOf(7L, 8L, 9L, 10L).map { inboxAccepts(it, contacts, open = false) })
        val all = listOf(7L, 8L, 9L).map { pooled("tx$it", it, "from $it") }
        assertEquals(listOf(8L), mergePooled(all, emptyList(), 1) { inboxAccepts(it.senderAcc, contacts, false) }.map { it.peerAcc })
    }

    @Test
    fun poolMessagesThatNeverReachTheInboxGoAway() {
        val ms = mergePooled(listOf(pooled("aa", 7, "a"), pooled("bb", 7, "b"), pooled("cc", 7, "c")), emptyList(), 1) { true } +
            ChatMessage(9, 7, true, "mine", 1, MsgState.POOLED, txHash = "dd")
        val delivered = settlePooled(ms, "aa", JSONObject().put("status", "ok").put("height", 21))
        assertEquals(MsgState.RECEIVED to 21L, delivered.first { it.txHash == "aa" }.let { it.state to it.height })
        val refused = settlePooled(delivered, "bb", JSONObject().put("status", "error").put("height", 21))
        val dropped = settlePooled(refused, "cc", null)
        assertEquals(listOf("a", "mine"), dropped.map { it.text })
        assertEquals(dropped, settlePooled(dropped, "dd", null), "a sent message is not the receiver's to settle")
        assertEquals(dropped, settlePooled(dropped, "zz", null))
        // Its inbox row still comes, and gives it the id to delete it by.
        val row = mergeReceived(listOf(inboxRow(3, pooled("aa", 7, "a"))), dropped, 50, 0)
        assertEquals(listOf(3L, null), row.map { it.inboxId })
    }

    @Test
    fun delayLabels() {
        assertEquals(listOf("Right after download", "After 1 hour", "After 1 day", "After 7 days", "After 30 days", "Never"),
            DELETE_DELAYS.map(::deleteDelayLabel))
        assertEquals(day, DEFAULT_DELETE_AFTER_MS)
    }
}
