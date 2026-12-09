package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Message
import org.sqlchain.core.MessageV1
import org.sqlchain.core.Received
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
        val first = receivedMessages(listOf(row(1, "hello! testing!")), emptyList(), 1000, 5)
        assertEquals(listOf(ChatMessage(1000, 7, false, "hello! testing!", 1_796_853_322_357, MsgState.RECEIVED, 18, null, 1)), first)
        // The app stopped after saving the message, before its cursor: rows 1 and 2 come again.
        val again = receivedMessages(listOf(row(1, "hello! testing!"), row(2, "second")), first, 2000, 6)
        assertEquals(listOf("second"), again.map { it.text })
        assertEquals(listOf(2L), again.map { it.inboxId })
    }

    @Test
    fun unreadableRowsAreKeptWithTheirTime() {
        val bad = Received(3, 9, null, 18, "2026-12-09 21:55:22+00", null, "cannot decrypt")
        val m = receivedMessages(listOf(bad), emptyList(), 1, 0).single()
        assertEquals(MsgState.UNREADABLE, m.state)
        assertEquals(1_796_853_322_000, m.timeMs)
        assertEquals("cannot decrypt", m.error)
    }

    @Test
    fun messagesKeepTheirInboxRow() {
        val m = ChatMessage(1, 7, false, "hi", 5, MsgState.RECEIVED, 18, null, 42)
        assertEquals(m, ChatMessage.fromJson(JSONObject(m.toJson().toString())))
        val old = JSONObject(m.toJson().toString()).apply { remove("inbox_id") }       // saved by 0.3.0
        assertNull(ChatMessage.fromJson(old).inboxId)
    }

    @Test
    fun delayLabels() {
        assertEquals(listOf("Right after download", "After 1 hour", "After 1 day", "After 7 days", "After 30 days", "Never"),
            DELETE_DELAYS.map(::deleteDelayLabel))
        assertEquals(day, DEFAULT_DELETE_AFTER_MS)
    }
}
