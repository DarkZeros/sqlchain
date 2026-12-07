package org.sqlchain.core

import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Against a running local network (./sqlchain.py local): what the app does, end to end.
 *
 *     SQLCHAIN_API=http://127.0.0.1:8402 ./gradlew :core:test
 *
 * Uses the development keys 1 and 2 (funded by genesis/local.json) and a new key. Skipped
 * without SQLCHAIN_API. Writes take effect when a block includes them (a miner must be running,
 * on any node of the network): the wallet waits for that.
 */
class LiveNodeTest {
    private val url = System.getenv("SQLCHAIN_API")
    private val dev = "remember always you liberty human group will win over abuse govern virus"

    @Test
    fun messagesEndToEnd() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        val alice = Wallet(api, Key.fromMnemonic(dev, 1))
        val bob = Wallet(api, Key.fromMnemonic(dev, 2))
        val aliceAcc = assertNotNull(alice.account()).getLong("id")
        val bobAcc = assertNotNull(bob.account()).getLong("id")
        val aliceInbox = Inbox(alice)
        val bobInbox = Inbox(bob)
        if (aliceInbox.info(aliceAcc) == null) aliceInbox.install()
        assertTrue(assertNotNull(bobInbox.info(aliceAcc)).open)

        val seq = api.status().getLong("last_seq") + 1
        val before = aliceInbox.fetch(0).lastOrNull()?.id ?: 0
        val text = "hello from Kotlin at ${System.nanoTime()} ✓"
        val alicePub = api.account(aliceAcc.toString())!!.getString("pub").hexToBytes()
        val pending = bobInbox.send(aliceAcc, alicePub, text)
        assertEquals("pending", pending.getString("status"))
        assertEquals("ok", pending.getJSONObject("dry_run").getString("status"))
        assertEquals("ok", bob.waitFor(pending.getString("tx_hash")).getString("status"))

        // A free hint from the node's log, then a paid fetch from the same node.
        waitFor("the log shows a send to Alice") { aliceInbox.hint(aliceAcc, seq).first }
        val got = aliceInbox.fetch(before)
        assertEquals(listOf(text), got.map { it.message?.text })
        assertTrue(got.single().ok)
        assertEquals(bobAcc, got.single().senderAcc)
        aliceInbox.delete(got.single().id)
        assertTrue(aliceInbox.fetch(before).isEmpty())
    }

    private fun waitFor(what: String, seconds: Int = 90, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out: $what" }
            Thread.sleep(1000)
        }
    }

    @Test
    fun activateANewKey() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        val fresh = Wallet(api, Key.random())
        assertNull(fresh.account())
        val bob = Wallet(api, Key.fromMnemonic(dev, 2))
        assertEquals("ok", bob.transfer(fresh.key.pub, 1_000_000, wait = true).getString("status"))
        val acc = assertNotNull(fresh.account())
        assertEquals(1_000_000L, acc.getLong("credits"))
        // The new account can use the chain at once: it creates its own inbox.
        assertNull(Inbox(fresh).info(acc.getLong("id")))
        Inbox(fresh).install()
        assertNotNull(Inbox(fresh).info(acc.getLong("id")))
    }
}
