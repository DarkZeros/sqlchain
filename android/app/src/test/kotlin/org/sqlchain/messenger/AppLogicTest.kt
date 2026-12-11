package org.sqlchain.messenger

import org.sqlchain.messenger.ui.ChatItem
import org.sqlchain.messenger.ui.chatItems
import org.sqlchain.messenger.ui.showFaucetButton
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.util.Calendar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The app's own decisions that need no device: what the screens show and keep. */
class AppLogicTest {
    private fun at(day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance().apply { clear(); set(2026, Calendar.DECEMBER, day, hour, minute) }.timeInMillis

    private fun msg(id: Long, out: Boolean, time: Long, author: Long = if (out) 5 else 7) =
        ChatMessage(id, 7, 1, author, out, "message $id", time, if (out) MsgState.SENT else MsgState.RECEIVED)

    /** The chat list is laid out from the bottom: item 0 must be the newest message. (Laid out
     *  top-down with the encryption note as an extra first item, the scroll to "the last message"
     *  stopped one item short, and the newest message was hidden under the composer.) */
    @Test
    fun chatListStartsFromTheNewestMessage() {
        val a1 = msg(1, true, at(8, 10, 0))
        val a2 = msg(2, true, at(8, 10, 1))
        val b1 = msg(3, false, at(8, 10, 2))
        val c1 = msg(4, false, at(9, 9, 30))
        val items = chatItems(listOf(a1, a2, b1, c1))
        assertEquals(
            listOf(
                ChatItem.Message(c1, first = true), ChatItem.Day(c1.timeMs),
                ChatItem.Message(b1, first = true), ChatItem.Message(a2, first = false),
                ChatItem.Message(a1, first = true), ChatItem.Day(a1.timeMs),
                ChatItem.Note,
            ),
            items,
        )
        assertEquals(items.size, items.map { it.key }.toSet().size, "keys are unique")
        assertEquals(listOf<ChatItem>(ChatItem.Note), chatItems(emptyList()))
    }

    /** In a group, a run is one author's: the next author's first message gets a tail and their
     *  name, even on the same side. */
    @Test
    fun inAGroupEachAuthorStartsARun() {
        val a = msg(1, false, at(8, 10, 0), author = 8)
        val b = msg(2, false, at(8, 10, 1), author = 9)
        val b2 = msg(3, false, at(8, 10, 2), author = 9)
        assertEquals(
            listOf(ChatItem.Message(b2, first = false), ChatItem.Message(b, first = true), ChatItem.Message(a, first = true),
                ChatItem.Day(a.timeMs), ChatItem.Note),
            chatItems(listOf(a, b, b2)),
        )
    }

    /** Saved screen state is kept under these keys, and may leave the app's process: a Backup
     *  route's key must not carry its recovery words. */
    @Test
    fun screenKeysHoldNoRecoveryWords() {
        val words = "remember always you liberty human group will win over abuse govern virus"
        val key = screenKey(Route.Backup(words, firstTime = true, faucet = true))
        assertTrue(words.split(" ").none { it in key }, key)
        val routes = listOf(Route.Welcome, Route.Import, Route.Home, Route.Backup(words, false), Route.Network,
            Route.Room(5, 1), Route.Room(6, 1), Route.Room(5, 2), Route.Doc(5, 1))
        assertEquals(routes.size, routes.map(::screenKey).toSet().size, "one key per screen")
    }

    /** Offline, the app cannot know whether the network has a faucet: it still offers one. */
    @Test
    fun faucetButtonUnlessNodesWereFoundWithoutOne() {
        assertTrue(showFaucetButton(faucetAvailable = false, nodesFound = false))
        assertTrue(showFaucetButton(faucetAvailable = true, nodesFound = true))
        assertFalse(showFaucetButton(faucetAvailable = false, nodesFound = true))
    }

    /** Asked again while it runs, a job runs once more after, with what changed meanwhile. The
     *  Data tab was read before the restored contacts came, and the read asked for when they came
     *  was dropped: what they share never showed (an e2e run). */
    @Test
    fun aJobAskedAgainWhileItRunsRunsOnceMoreAfter() = runBlocking {
        var contacts = 0
        val seen = mutableListOf<Int>()
        val release = Channel<Unit>(Channel.UNLIMITED)
        val load = Coalesced(this) { seen += contacts; release.receive() }
        load.request()
        yield()
        assertEquals(listOf(0), seen, "read with no contacts yet")
        contacts = 1; load.request()                    // the restored contacts come while it reads
        contacts = 2; load.request()                    // asked twice meanwhile: one run more
        release.send(Unit)
        repeat(3) { yield() }
        assertEquals(listOf(0, 2), seen, "read again, with what came meanwhile")
        release.send(Unit)
        repeat(3) { yield() }
        assertEquals(listOf(0, 2), seen, "and no more")
        // Idle, it runs when asked; cancelled, the run ends and none is left due.
        load.request()
        yield()
        assertEquals(listOf(0, 2, 2), seen)
        load.request()
        load.cancel()
        repeat(3) { yield() }
        assertEquals(listOf(0, 2, 2), seen)
    }
}
