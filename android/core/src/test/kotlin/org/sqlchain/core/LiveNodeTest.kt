package org.sqlchain.core

import org.junit.Assume.assumeTrue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Against a running local network (./sqlchain.py local): what the app does, end to end.
 *
 *     SQLCHAIN_API=http://127.0.0.1:8402 ./gradlew :core:test
 *
 * Uses the development keys 1 and 2 (funded by genesis/local.json) and new keys; the faucet
 * test needs a node with a faucet. Skipped without SQLCHAIN_API. Writes take effect when a block includes them (a miner must be running,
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
        // Alice listens to her node: it tells her of the message as it comes, then of its block.
        val stream = aliceInbox.events(aliceAcc)
        assertEquals("hello", assertNotNull(stream.next()).event)
        val events = LinkedBlockingQueue<NodeEvent>()
        val reader = thread(isDaemon = true) {
            while (true) events.add(runCatching { stream.next() }.getOrNull() ?: break)
        }
        val seen = mutableListOf<NodeEvent>()
        fun told(seconds: Long, cond: (NodeEvent) -> Boolean): NodeEvent? = seen.firstOrNull(cond)
            ?: generateSequence { events.poll(seconds, TimeUnit.SECONDS) }.onEach { seen.add(it) }.firstOrNull(cond)
        val text = "hello from Kotlin at ${System.nanoTime()} ✓"
        val alicePub = api.account(aliceAcc.toString())!!.getString("pub").hexToBytes()
        val pending = bobInbox.send(aliceAcc, alicePub, text)
        assertEquals("pending", pending.getString("status"))
        assertEquals("ok", pending.getJSONObject("dry_run").getString("status"))
        val hash = pending.getString("tx_hash")
        val inPool = told(10) { it.event == "pool" && it.data.optString("tx_hash") == hash }
        // Before its block, from the pool (free, checked here); unless a block took it already.
        val pooled = aliceInbox.pooled(aliceAcc).filter { it.txHash == hash }
        if (pooled.isEmpty()) {
            assertEquals("block", api.txStatus(hash).getString("in"), "neither listed as ready in the pool nor in a block")
        } else {
            assertNotNull(inPool, "the pool had it, but no event said so")
            assertEquals(text, pooled.single().message.text)
            assertEquals(bobAcc, pooled.single().senderAcc)
        }
        val entry = bob.waitFor(hash)
        assertEquals("ok", entry.getString("status"))
        assertNotNull(told(30) { it.event == "block" && it.data.getLong("height") >= entry.getLong("height") },
            "no event for the block of the message")
        stream.close()
        reader.join(5_000)
        assertTrue(!reader.isAlive, "close() ends the stream")

        // A free hint from the node's log, then a paid fetch from the same node.
        waitFor("the log shows a send to Alice") { aliceInbox.hint(aliceAcc, seq).first }
        val got = aliceInbox.fetch(before)
        assertEquals(listOf(text), got.map { it.message?.text })
        assertTrue(got.single().ok)
        assertEquals(bobAcc, got.single().senderAcc)
        pooled.firstOrNull()?.let { assertEquals(it.bodyHash, got.single().bodyHash, "the block delivers the body seen in the pool") }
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

    /** Off screen the app asks for fewer pings (one a minute): the node pings as often as asked,
     *  which keeps a stream with a short read timeout open, and refuses what it does not allow. */
    @Test
    fun eventsPingAsAsked() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        assertEquals(422, assertFailsWith<ApiException> { api.events(pingS = 4) }.status)
        assertEquals(422, assertFailsWith<ApiException> { api.events(pingS = 301) }.status)
        val stream = api.events(pingS = 5, readTimeoutMs = 8_000)
        val closed = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        try {
            assertEquals(5.0, assertNotNull(stream.next()).data.getDouble("ping"))
            // Without its pings (every 5 s), 12 s of nothing would end the stream after 8 s.
            val reader = thread(isDaemon = true) {
                try {
                    while (stream.next() != null) Unit                 // blocks, perhaps
                } catch (e: Exception) {
                    if (!closed.get()) failure.set(e)
                }
            }
            reader.join(12_000)
            assertNull(failure.get(), "the stream ended: no pings?")
        } finally {
            closed.set(true)
            stream.close()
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

    /** The app's contacts and notes, encrypted in the account's own schema: a new account has
     *  none; what one phone writes, another with the same key reads; a removed record is gone. */
    @Test
    fun vaultRecordsLiveInTheAccount() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        val fresh = Wallet(api, Key.random())
        val bob = Wallet(api, Key.fromMnemonic(dev, 2))
        assertEquals("ok", bob.transfer(fresh.key.pub, 1_000_000, wait = true).getString("status"))
        assertEquals(emptyMap<String, Any>() to 0, Vault(fresh).load().let { (m, bad) -> m.mapValues { it.value.toString() } to bad })

        Vault(fresh).write(mapOf(
            "profile" to org.json.JSONObject().put("name", "Me").put("notes", "my test account"),
            "contact:7" to org.json.JSONObject().put("acc", 7).put("name", "Seven"),
        ))
        val otherPhone = Vault(Wallet(api, Key(fresh.key.priv)))
        val (records, bad) = otherPhone.load()
        assertEquals(0, bad)
        assertEquals(setOf("profile", "contact:7"), records.keys)
        assertEquals("my test account", records.getValue("profile").getString("notes"))

        otherPhone.write(mapOf("contact:7" to org.json.JSONObject().put("acc", 7).put("name", "Seven ✓")), remove = listOf("profile"))
        val after = Vault(fresh).load().first
        assertEquals(setOf("contact:7"), after.keys)
        assertEquals("Seven ✓", after.getValue("contact:7").getString("name"))
        // Others cannot even list the rows: the table is in the account's own schema.
        val e = assertFailsWith<TxFailed> { bob.query("SELECT count(*) FROM schema_${fresh.account()!!.getLong("id")}.vault").rows() }
        assertTrue("permission denied" in (e.message ?: ""), e.message)
    }

    /** Credits go to any address the chain takes, even a key off the curve; faucets refuse it. */
    @Test
    fun creditsToAKeyOffTheCurve() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        val offCurve = generateSequence(1L) { it + 1 }.map { byteArrayOf(2) + java.math.BigInteger.valueOf(it).to32() }
            .first { !Secp256k1.isPublicKey(it) && api.account(it.toHex()) == null }
        val bob = Wallet(api, Key.fromMnemonic(dev, 2))
        assertEquals("ok", bob.transfer(offCurve, 5_000, wait = true).getString("status"))
        assertEquals(5_000L, assertNotNull(api.account(offCurve.toHex())).getLong("credits"))
        if (api.status().has("faucet")) {
            val e = assertFailsWith<ApiException> { api.faucet(offCurve.toHex()) }
            assertEquals(400, e.status)
        }
    }

    /** What "Create account using faucet" does. Skipped unless the node runs a faucet
     *  (`./sqlchain.py start --faucet`, then mine to its key). */
    @Test
    fun faucetCreatesAnAccount() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        assumeTrue("the node runs no faucet", api.status().has("faucet"))
        val fresh = Wallet(api, Key.random())
        val pending = api.faucet(fresh.key.pub.toHex())
        assertEquals("pending", pending.getString("status"))
        val amount = pending.getLong("amount")
        assertEquals("ok", fresh.waitFor(pending.getString("tx_hash")).getString("status"))
        val credits = assertNotNull(fresh.account()).getLong("credits")
        assertTrue(credits in (amount - 10_000)..amount, "$credits credits, $amount sent (less rent)")
        // Once per key: a second request is refused, and says why.
        val e = assertFailsWith<ApiException> { api.faucet(fresh.key.pub.toHex()) }
        assertEquals(429, e.status)
        assertEquals("rate_limited", e.code)
    }

    /** What the app's node search does: from one node, the others of its network. */
    @Test
    fun findsTheOtherNodes() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val known = Api(url!!).nodes()
        assumeTrue("the node knows no other node yet", known.length() > 0)
        for (i in 0 until known.length()) {
            val n = known.getJSONObject(i)
            assertTrue(n.getString("url").startsWith("http"))
            assertEquals(66, n.getString("node_pub").length)
        }
        val chain = Api(url).status().getString("chain_id")
        val found = NodeFinder().find(listOf(url), network = null, chainId = chain)
        assertTrue(found.size >= 2, "found ${found.map { it.url }}")
        assertTrue(found.all { it.chainId == chain })
        assertTrue(found.any { it.url == url.trimEnd('/') })
    }
}
