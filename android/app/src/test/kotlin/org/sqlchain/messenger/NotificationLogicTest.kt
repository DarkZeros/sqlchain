package org.sqlchain.messenger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** New messages while the app is closed: when it keeps in touch with its node, what it notifies. */
class NotificationLogicTest {
    private fun incoming(id: Long, peer: Long, text: String = "hi $id", state: MsgState = MsgState.RECEIVED) =
        ChatMessage(id, peer, false, text, 1_000 * id, state)

    private fun outgoing(id: Long, peer: Long) = ChatMessage(id, peer, true, "mine $id", 1_000 * id, MsgState.SENT)

    /** Off screen the app asks its node every 5 minutes at most (an event has it ask at once),
     *  and listens with a ping a minute instead of every 15 s: each wakes the phone's radio. */
    @Test
    fun offScreenTheAppAsksAndIsPingedLessOften() {
        assertEquals(listOf(300_000L, 300_000L, 600_000L), listOf(
            syncEveryMs(10_000, live = true, onScreen = false),
            syncEveryMs(10_000, live = false, onScreen = false),
            syncEveryMs(600_000, live = true, onScreen = false),
        ))
        assertEquals(60_000L, syncEveryMs(10_000, live = true, onScreen = true))
        assertNull(listenPingS(onScreen = true))
        assertEquals(60, listenPingS(onScreen = false))
        assertTrue(listenPingS(false)!! in 5..300, "GET /events allows a ping of 5 to 300 s")
    }

    /** Paid downloads without a hint from the log: every 5 minutes on screen, never off screen. */
    @Test
    fun offScreenNoTimedPaidDownloads() {
        assertTrue(timedFetchDue(onScreen = true, sinceLastMs = FULL_FETCH_EVERY_MS + 1))
        assertFalse(timedFetchDue(onScreen = true, sinceLastMs = 1_000))
        assertFalse(timedFetchDue(onScreen = false, sinceLastMs = 24 * 3600_000L))
    }

    /** The background service runs with a key, and notifications on in the app and allowed by
     *  Android; otherwise it costs battery for nothing. */
    @Test
    fun theServiceRunsOnlyToNotify() {
        assertTrue(backgroundWanted(hasKey = true, notificationsOn = true, allowed = true))
        assertFalse(backgroundWanted(hasKey = false, notificationsOn = true, allowed = true))
        assertFalse(backgroundWanted(hasKey = true, notificationsOn = false, allowed = true))
        assertFalse(backgroundWanted(hasKey = true, notificationsOn = true, allowed = false))
    }

    /** New incoming messages notify their conversation; not those the phone had, nor the user's
     *  own, nor a message moving from the pool into its block (the same local id). */
    @Test
    fun newIncomingMessagesNotifyTheirConversation() {
        val before = listOf(incoming(1, 7), incoming(2, 8, state = MsgState.POOLED))
        val after = listOf(
            incoming(1, 7), incoming(2, 8, state = MsgState.RECEIVED),   // settled in its block
            outgoing(3, 9), incoming(4, 7), incoming(5, 10, state = MsgState.UNREADABLE),
        )
        assertEquals(setOf(7L, 10L), conversationsToNotify(before, after, onScreen = false, route = Route.Home))
        assertEquals(emptySet(), conversationsToNotify(after, after, onScreen = false, route = Route.Home))
    }

    /** On screen, the chat list and the open conversation show new messages themselves; other
     *  screens (a conversation with someone else, the backup words) do not. */
    @Test
    fun notWhatTheScreenShows() {
        val after = listOf(incoming(1, 7), incoming(2, 8))
        assertEquals(emptySet(), conversationsToNotify(emptyList(), after, onScreen = true, route = Route.Home))
        assertEquals(setOf(8L), conversationsToNotify(emptyList(), after, onScreen = true, route = Route.Chat(7)))
        assertEquals(setOf(7L, 8L), conversationsToNotify(emptyList(), after, onScreen = true, route = Route.Backup("w", false)))
        // Off screen, the conversation left open is not seen either.
        assertEquals(setOf(7L, 8L), conversationsToNotify(emptyList(), after, onScreen = false, route = Route.Chat(7)))
    }

    /** A notification lists its conversation's unread incoming messages, oldest first, the last
     *  few of them. */
    @Test
    fun aNotificationListsTheUnread() {
        val ms = listOf(incoming(5, 7), outgoing(6, 7), incoming(3, 7), incoming(4, 8), incoming(9, 7), incoming(1, 7))
        assertEquals(listOf(3L, 5L, 9L), unreadIn(ms, peer = 7, lastRead = 2).map { it.localId })
        assertEquals(listOf(9L), unreadIn(ms, peer = 7, lastRead = 6).map { it.localId })
        assertEquals(emptyList(), unreadIn(ms, peer = 7, lastRead = 9))
        assertEquals(listOf(5L, 9L), unreadIn(ms, peer = 7, lastRead = 0, max = 2).map { it.localId })
    }
}
