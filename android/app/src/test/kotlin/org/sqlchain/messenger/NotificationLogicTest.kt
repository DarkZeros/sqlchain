package org.sqlchain.messenger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** New messages and requests while the app is closed: when it keeps in touch with its node, what
 *  it notifies. */
class NotificationLogicTest {
    private fun incoming(id: Long, room: Long, text: String = "hi $id", state: MsgState = MsgState.RECEIVED) =
        ChatMessage(id, 7, room, 9, false, text, 1_000 * id, state)

    private fun outgoing(id: Long, room: Long) = ChatMessage(id, 7, room, 5, true, "mine $id", 1_000 * id, MsgState.SENT)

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

    /** Paid downloads without a hint: every 5 minutes on screen, never off screen. */
    @Test
    fun offScreenNoTimedPaidDownloads() {
        assertTrue(timedFetchDue(onScreen = true, sinceLastMs = FULL_FETCH_EVERY_MS + 1))
        assertFalse(timedFetchDue(onScreen = true, sinceLastMs = 1_000))
        assertFalse(timedFetchDue(onScreen = false, sinceLastMs = 24 * 3600_000L))
    }

    @Test
    fun theServiceRunsOnlyToNotify() {
        assertTrue(backgroundWanted(hasKey = true, notificationsOn = true, allowed = true))
        assertFalse(backgroundWanted(hasKey = false, notificationsOn = true, allowed = true))
        assertFalse(backgroundWanted(hasKey = true, notificationsOn = false, allowed = true))
        assertFalse(backgroundWanted(hasKey = true, notificationsOn = true, allowed = false))
    }

    /** New incoming messages notify their room; not those the phone had, nor the user's own, nor
     *  a message moving from the pool into its block (the same local id), nor a deleted one. */
    @Test
    fun newIncomingMessagesNotifyTheirRoom() {
        val before = listOf(incoming(1, 1), incoming(2, 2, state = MsgState.POOLED))
        val after = listOf(
            incoming(1, 1), incoming(2, 2, state = MsgState.RECEIVED),
            outgoing(3, 3), incoming(4, 1), incoming(5, 4, state = MsgState.UNREADABLE), incoming(6, 5, state = MsgState.DELETED),
        )
        assertEquals(setOf("7/1", "7/4"), roomsToNotify(before, after, onScreen = false, route = Route.Home))
        assertEquals(emptySet(), roomsToNotify(after, after, onScreen = false, route = Route.Home))
    }

    /** On screen, the chat list and the open room or document show new messages themselves;
     *  other screens do not. */
    @Test
    fun notWhatTheScreenShows() {
        val after = listOf(incoming(1, 1), incoming(2, 2))
        assertEquals(emptySet(), roomsToNotify(emptyList(), after, onScreen = true, route = Route.Home))
        assertEquals(setOf("7/2"), roomsToNotify(emptyList(), after, onScreen = true, route = Route.Room(7, 1)))
        assertEquals(setOf("7/1"), roomsToNotify(emptyList(), after, onScreen = true, route = Route.Doc(7, 2)))
        assertEquals(setOf("7/1", "7/2"), roomsToNotify(emptyList(), after, onScreen = true, route = Route.Network))
        assertEquals(setOf("7/1", "7/2"), roomsToNotify(emptyList(), after, onScreen = true, route = Route.Room(8, 1)), "another owner's room 1")
        // Off screen, the room left open is not seen either.
        assertEquals(setOf("7/1", "7/2"), roomsToNotify(emptyList(), after, onScreen = false, route = Route.Room(7, 1)))
    }

    @Test
    fun aNotificationListsTheUnread() {
        val ms = listOf(incoming(5, 1), outgoing(6, 1), incoming(3, 1), incoming(4, 2), incoming(9, 1), incoming(1, 1),
            incoming(10, 1, state = MsgState.DELETED))
        assertEquals(listOf(3L, 5L, 9L), unreadIn(ms, "7/1", lastRead = 2).map { it.localId })
        assertEquals(listOf(9L), unreadIn(ms, "7/1", lastRead = 6).map { it.localId })
        assertEquals(emptyList(), unreadIn(ms, "7/1", lastRead = 9))
        assertEquals(listOf(5L, 9L), unreadIn(ms, "7/1", lastRead = 0, max = 2).map { it.localId })
    }

    /** New requests notify, unless the chat list (home, on screen) shows them; answered ones never. */
    @Test
    fun newRequestsNotify() {
        val r1 = Request(1, 8, "02", "hi", 0, MsgState.RECEIVED)
        val r2 = Request(2, 9, "02", "", 0, MsgState.RECEIVED, owner = 9, room = 3)
        val r3 = Request(3, 10, "02", "", 0, MsgState.RECEIVED, answered = true)
        assertEquals(listOf(r2), requestsToNotify(listOf(r1), listOf(r1, r2, r3), onScreen = false, route = Route.Home))
        assertEquals(emptyList(), requestsToNotify(listOf(r1), listOf(r1, r2), onScreen = true, route = Route.Home))
        assertEquals(listOf(r2), requestsToNotify(listOf(r1), listOf(r1, r2), onScreen = true, route = Route.Room(7, 1)))
    }
}
