package org.sqlchain.messenger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.sqlchain.core.TxFailed
import org.sqlchain.core.WAIT_FOR_BLOCK_MS
import org.sqlchain.messenger.ui.connectionLabel
import org.sqlchain.messenger.ui.formatAgo
import org.sqlchain.messenger.ui.isOnline
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The connection at the top of the app. The block number there stopped moving: writes waited for
 * their block (minutes apart on a test network) on the thread every call to the node goes
 * through, so the status refresh waited with them.
 */
class ConnectionLogicTest {
    @Test
    fun aWriteWaitingForItsBlockLeavesTheChainThreadFree() = runBlocking {
        ChainThread().use { chain ->
            val mined = CountDownLatch(1)
            val write = async(Dispatchers.Default) {
                chain.run { chain.included { mined.await(); JSONObject().put("status", "ok").put("height", 7) } }
            }
            val refresh = async(Dispatchers.Default) { chain.run { "refreshed" } }
            val got = withTimeoutOrNull(5_000) { refresh.await() }
            val stillWaiting = write.isActive
            mined.countDown()
            assertEquals("refreshed", got, "the refresh waited for the block")
            assertTrue(stillWaiting)
            assertEquals(7, write.await().getInt("height"))
        }
    }

    @Test
    fun aWriteThatFailsInItsBlockThrows() = runBlocking {
        ChainThread().use { chain ->
            val e = assertFailsWith<TxFailed> {
                chain.run { chain.included { JSONObject().put("status", "error").put("error", "too many stored messages") } }
            }
            assertEquals("too many stored messages", e.message)
        }
    }

    /** A node keeps a pooled write until a block includes it: 2 minutes reported writes as failed
     *  that went into a block 1 to 5 minutes later. */
    @Test
    fun writesWaitLongerThanBlocksTake() {
        assertEquals(30 * 60_000L, WAIT_FOR_BLOCK_MS)
    }

    @Test
    fun onlineUntilACheckIsTenSecondsLate() {
        val every = 10_000L
        assertEquals("connecting…", connectionLabel(null, false, every, 0))
        assertEquals("not connected", connectionLabel(null, true, every, 0))
        assertEquals("online", connectionLabel(1_000, false, every, 1_000))
        // The next check is due 10 s after the last; it may take 10 s more.
        assertEquals("online", connectionLabel(1_000, false, every, 21_000))
        assertEquals("last connected 20 s ago", connectionLabel(1_000, false, every, 21_001))
        assertEquals("last connected 3 min ago", connectionLabel(1_000, false, every, 200_000))
        // A check failed: at once, however recent the last answer.
        assertEquals("last connected 4 s ago", connectionLabel(1_000, true, every, 5_000))
        // Checks a minute apart are not late at 30 s.
        assertTrue(isOnline(0, false, 60_000, 30_000))
        assertFalse(isOnline(0, false, 60_000, 70_001))
    }

    @Test
    fun agoInWholeUnits() {
        assertEquals(listOf("0 s ago", "59 s ago", "1 min ago", "59 min ago", "1 h ago", "23 h ago", "2 d ago"),
            listOf(-5L, 59_999, 60_000, 3_599_999, 3_600_000, 86_399_999, 2 * 86_400_000L).map(::formatAgo))
    }

    @Test
    fun checkIntervals() {
        assertEquals(listOf("Every 5 s", "Every 10 s", "Every 30 s", "Every minute", "Every 5 minutes"),
            CHECK_INTERVALS.map(::checkIntervalLabel))
        assertEquals(10_000L, DEFAULT_CHECK_EVERY_MS)
    }

    /** Asking every few seconds was slow and wasteful: while the node tells the app what changes,
     *  it asks once a minute (or as rarely as chosen), and "online" waits as long. */
    @Test
    fun whileLiveTheAppAsksOnceAMinute() {
        assertEquals(listOf(10_000L, 60_000L, 300_000L), listOf(
            syncEveryMs(10_000, live = false), syncEveryMs(10_000, live = true), syncEveryMs(300_000, live = true)))
        assertTrue(isOnline(0, false, syncEveryMs(10_000, live = true), 65_000))
    }

    /** A lost stream is opened again soon, then more slowly; a node without GET /events is not
     *  asked again for 10 minutes. */
    @Test
    fun listeningAgainAfterAFailure() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 32_000L, 60_000L, 60_000L),
            listOf(0, 1, 2, 5, 6, 40).map { listenRetryMs(it, unsupported = false) })
        assertEquals(10 * 60_000L, listenRetryMs(0, unsupported = true))
    }
}
