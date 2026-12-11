package org.sqlchain.core

import org.json.JSONObject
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
        assertEquals("1.1", bobInbox.info(aliceAcc)!!.version)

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

    private fun funded(api: Api, credits: Long = 50_000_000): Wallet {
        val w = Wallet(api, Key.random())
        assertEquals("ok", Wallet(api, Key.fromMnemonic(dev, 2)).transfer(w.key.pub, credits, wait = true).getString("status"))
        return w
    }

    private fun Wallet.install(vararg kits: Kit) {
        val acc = assertNotNull(account()).getLong("id")
        for (k in kits.toSet() - Kit.installed(this, acc)) exec(k.sql, wait = true).rows()
    }

    /** Messaging v1.1 chats (MESSAGING.md §3), as the app does them: each installs only the kits
     *  it uses; a post shows from the pool, then its block, and the node says so (pool and rows
     *  events); members join and leave, only admins make keys; the owner deletes the room and the
     *  writers' apps delete their own posts of it. */
    @Test
    fun roomsEndToEnd() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        val (alice, bob, carol) = List(3) { funded(api) }
        val (a, b, c) = listOf(alice, bob, carol).map { assertNotNull(it.account()).getLong("id") }
        assertEquals(emptySet(), Kit.installed(alice, a))
        alice.install(Kit.POSTS, Kit.ROOMS)
        bob.install(Kit.POSTS)
        carol.install(Kit.POSTS)
        assertEquals(setOf(Kit.POSTS, Kit.ROOMS), Kit.installed(bob, a), "anyone can see which kits an account has")
        assertEquals(setOf(Kit.POSTS), Kit.installed(alice, b))

        val ar = Rooms(alice)
        val br = Rooms(bob)
        val cr = Rooms(carol)
        val (room, created) = ar.create("group", mapOf(b to bob.key.pub), "Kotlin room ✓", wait = true)
        created.rows()
        assertEquals(listOf(room), br.myRooms(listOf(a)).map { it.room })
        assertEquals(emptyList(), cr.myRooms(listOf(a)))
        // Owners without the kit (Bob), or without an account, answer with no rooms; the app
        // takes that as "gone". A node that cannot be reached is an error, never "no rooms".
        val missing = 999_999_999L
        val without = mutableSetOf<Long>()
        assertEquals(mapOf(a to listOf(room), b to emptyList(), missing to emptyList()),
            br.roomsOf(listOf(a, b, missing), without).mapValues { (_, rs) -> rs.map { it.room } })
        assertEquals(setOf(b, missing), without)
        assertFailsWith<ApiException> { Rooms(Wallet(Api("http://127.0.0.1:9"), bob.key)).roomsOf(listOf(a)) }
        val bst = br.state(a, room)
        val bkeys = bst.keys(bob.key, b)
        assertEquals("Kotlin room ✓", br.name(bst, bkeys))
        assertEquals(setOf(a, b), bst.pubs.keys)
        assertTrue("is not a member" in (assertFailsWith<TxFailed> { cr.state(a, room) }.message ?: ""))

        // Bob's node tells him of Alice's post as it comes (contains) and of the block that adds
        // it to the room (tables).
        val stream = api.events(kind = "exec", contains = listOf(RoomSql.poolFilter(a, room)), tables = listOf("schema_$a.room_log"))
        assertEquals("hello", assertNotNull(stream.next()).event)
        val events = LinkedBlockingQueue<NodeEvent>()
        val reader = thread(isDaemon = true) { while (true) events.add(runCatching { stream.next() }.getOrNull() ?: break) }
        val seen = mutableListOf<NodeEvent>()
        fun told(seconds: Long, cond: (NodeEvent) -> Boolean): NodeEvent? = seen.firstOrNull(cond)
            ?: generateSequence { events.poll(seconds, TimeUnit.SECONDS) }.onEach { seen.add(it) }.firstOrNull(cond)
        val ast = ar.state(a, room)
        val akeys = ast.keys(alice.key, a)
        val (post, pending) = ar.postText(ast, akeys, "hello room ✓")
        assertEquals("ok", pending.getJSONObject("dry_run").getString("status"))
        val hash = pending.getString("tx_hash")
        val inPool = told(10) { it.event == "pool" && it.data.optString("tx_hash") == hash }
        val pooled = br.pooled(bst, bkeys).filter { it.txHash == hash }
        if (pooled.isEmpty()) {
            assertEquals("block", api.txStatus(hash).getString("in"), "neither ready in the pool nor in a block")
        } else {
            assertNotNull(inPool, "the pool had it, but no event said so")
            assertEquals(listOf("hello room ✓" to a), pooled.map { it.message.text to it.author })
        }
        val entry = alice.waitFor(hash)
        assertEquals("ok", entry.getString("status"))
        val rows = assertNotNull(told(30) { it.event == "rows" && it.data.getLong("height") >= entry.getLong("height") },
            "no rows event for the block of the post")
        assertTrue("schema_$a.room_log" in rows.data.getJSONArray("tables").toList())
        stream.close()
        reader.join(5_000)
        val read = br.read(bst, bkeys)
        assertEquals(listOf("hello room ✓"), read.map { it.message?.text })
        assertEquals(listOf(a to post), read.map { it.author to it.post })
        pooled.firstOrNull()?.let { assertEquals(it.bodyHash, read.single().bodyHash, "the block has the body seen in the pool") }

        // Alice (an admin) adds Carol: Carol reads from when she joined, and posts.
        ar.add(ar.state(a, room), akeys, c, carol.key.pub, wait = true).rows()
        val cst = cr.state(a, room)
        val ckeys = cst.keys(carol.key, c)
        assertEquals(setOf(2), ckeys.keys, "a new key for all, and Carol has only that one")
        assertEquals(emptyList(), cr.read(cst, ckeys).map { it.post })
        val (carolPost, _) = cr.postText(cst, ckeys, "carol here", wait = true)
        val bst2 = br.state(a, room)
        val bkeys2 = bst2.keys(bob.key, b)
        assertEquals(listOf("hello room ✓", "carol here"), br.read(bst2, bkeys2).map { it.message?.text })
        // Members do not add people.
        assertTrue(br.add(bst2, bkeys2, c, carol.key.pub, wait = true).optString("status") == "error")

        // Carol deletes her post: it reads as deleted. Then she leaves: only an admin makes the next key.
        cr.deletePosts(listOf(carolPost), wait = true).rows()
        assertEquals(listOf("ok", "deleted"), br.read(bst2, bkeys2).map { it.status })
        val (keptPost, _) = cr.postText(cr.state(a, room), cr.state(a, room).keys(carol.key, c), "kept until cleaned", wait = true)
        cr.leave(a, room, wait = true).rows()
        val bst3 = br.state(a, room)
        assertTrue(bst3.rekeyNeeded)
        val refused = br.rekey(bst3, bst3.keys(bob.key, b), wait = true)
        assertEquals("error", refused.getString("status"))
        assertTrue("only admins" in refused.optString("error"), refused.toString())
        val ast3 = ar.state(a, room)
        ar.rekey(ast3, ast3.keys(alice.key, a), wait = true).rows()
        val bst4 = br.state(a, room)
        assertTrue(!bst4.rekeyNeeded && bst4.epoch == 3 && bst4.pubs.keys == setOf(a, b))
        assertEquals("Kotlin room ✓", br.name(bst4, bst4.keys(bob.key, b)), "the name, sealed again with each key")

        // Alice deletes the room; each writer's app deletes its own posts of it.
        br.postText(bst4, bst4.keys(bob.key, b), "bob's", wait = true).second.rows()
        ar.delete(room, wait = true).rows()
        assertEquals(mapOf((a to room) to 1L), cr.myPostsRooms())
        assertEquals(listOf(a to room), cr.cleanUp(wait = true))
        assertEquals(listOf(a to room), br.cleanUp(wait = true))
        assertEquals(emptyMap(), cr.myPostsRooms())
        assertEquals(emptyMap(), br.myPostsRooms())
        assertTrue(keptPost > 0)
    }

    /** Profiles, data items and invitations (MESSAGING.md §1, §4, §5): what each account sees. */
    @Test
    fun profilesItemsAndInvitations() {
        assumeTrue("set SQLCHAIN_API to run against a node", !url.isNullOrEmpty())
        val api = Api(url!!)
        val (alice, bob) = List(2) { funded(api) }
        val (a, b) = listOf(alice, bob).map { assertNotNull(it.account()).getLong("id") }
        alice.install(Kit.PROFILE, Kit.DATA, Kit.ROOMS)
        bob.install(Kit.INBOX)
        val nobody = Wallet(api, Key.random())                     // no account: free reads only
        assertEquals(JSONObject().toString(), Shared(bob).profileOf(a, alice.key.pub).toString())

        Shared(alice).writeProfile(a, JSONObject().put("name", "Alice"), JSONObject().put("phone", "+34 600"), 1,
            listOf(bob.key.pub), wait = true).rows()
        assertEquals("""{"name":"Alice","phone":"+34 600"}""", canonicalJson(Shared(bob).profileOf(a, alice.key.pub)))
        assertEquals("""{"name":"Alice"}""", canonicalJson(Shared(nobody).profileOf(a, alice.key.pub)))

        val id = Sharing.newItemId()
        Shared(alice).putItem(a, id, 1, JSONObject().put("kind", "doc").put("title", "keys").put("type", Document.TEXT),
            listOf(bob.key.pub), wait = true, data = "under the mat".toByteArray()).rows()
        assertEquals(listOf("under the mat"), Shared(bob).itemsOf(a, alice.key.pub).map { it.document.text })
        assertEquals(emptyList(), Shared(nobody).itemsOf(a, alice.key.pub))
        assertEquals(listOf("keys"), Shared(alice).myItems(a).map { it.title })
        // A new version for nobody else: Bob's copy of the old one opens nothing.
        Shared(alice).putItem(a, id, 2, JSONObject().put("kind", "doc").put("title", "keys").put("type", Document.TEXT),
            emptyList(), old = listOf(1 to listOf(bob.key.pub)), wait = true, data = "moved".toByteArray()).rows()
        assertEquals(emptyList(), Shared(bob).itemsOf(a, alice.key.pub))

        // Alice adds Bob to a room and tells him in his inbox; the room confirms it.
        val (room, _) = Rooms(alice).create("direct", mapOf(b to bob.key.pub), null, wait = true)
        val info = assertNotNull(Inbox(alice).info(b))
        assertEquals("1.1", info.version)
        Inbox(alice).invite(b, bob.key.pub, a, room, "our chat", wait = true).rows()
        val got = Inbox(bob).fetch(0).single()
        assertTrue(got.ok)
        assertEquals(MessageV1.KIND_INVITE, got.message!!.kind)
        assertEquals(Triple(a, room, "our chat"), MessageV1.parseInvite(got.message!!.content))
        assertEquals("direct", Rooms(bob).state(a, room).kind)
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
