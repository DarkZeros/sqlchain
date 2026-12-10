package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Messages read from the pool before their block (docs/MESSAGING.md §3). The app shows them at
 * once, so it must check them itself, as sqlchaind/messaging.py's pooled_messages() does: the node
 * that lists the pool cannot make up a message, or pass one account's off as another's.
 */
class PooledTest {
    private val chainId = sha256("test chain".toByteArray())
    private val alice = Key.random()          // account 1, the recipient
    private val bob = Key.random()            // account 2
    private val carol = Key.random()          // account 3

    /** A pool entry as GET /mempool?full=true gives it. */
    private fun entry(from: Key, accId: Long, payload: String, nonce: Long = 1, ready: Boolean = true): JSONObject {
        val tx = Tx(TxKind.EXEC, accId, nonce, 2000, payload).signed(from, chainId)
        return JSONObject().put("tx_hash", tx.txHash(chainId).toHex()).put("kind", "exec").put("acc_id", accId)
            .put("nonce", nonce).put("tx", tx.toJson()).put("pub", from.pub.toHex()).put("ready", ready)
    }

    private fun JSONObject.with(k: String, v: Any) = JSONObject(toString()).put(k, v)

    @Test
    fun sendPayloadsAreParsedOnlyWhenExactlyAsWritten() {
        val body = ByteArray(256) { it.toByte() }
        val sql = Inbox.sendSql(7, body)
        val (acc, parsed) = Inbox.parseSend(sql)!!
        assertEquals(7L, acc)
        assertContentEquals(body, parsed)
        assertEquals("SELECT schema_7.send('\\x0001'::bytea)", Inbox.sendSql(7, byteArrayOf(0, 1)))   // as messaging.send_sql
        for (bad in listOf("$sql;", "$sql; SELECT 1", " $sql", sql.replace("schema_7", "schema_07"),
                sql.replace("'::bytea", "0'::bytea"), "SELECT schema_7.send('\\x'::bytea)",
                sql.replace("\\x", "\\X"), "SELECT schema_7.send(decode('00', 'hex'))")) {
            assertNull(Inbox.parseSend(bad), bad)
        }
    }

    @Test
    fun onlyWhatTheSenderSignedAndWroteIsShown() {
        val body = MessageV1.sealText(bob, alice.pub, "before the block", 5)
        val good = entry(bob, 2, Inbox.sendSql(1, body))
        val got = Inbox.pooledFrom(JSONArray().put(good), alice, 1, chainId).single()
        assertEquals("before the block", got.message.text)
        assertEquals(2L, got.senderAcc)
        assertEquals(good.getString("tx_hash"), got.txHash)
        assertContentEquals(bob.pub, got.senderPub)
        assertEquals(sha256(body).toHex(), got.bodyHash)

        val sig = good.getJSONObject("tx").getString("signature").hexToBytes()
        sig[63] = (sig[63].toInt() xor 1).toByte()
        val copied = entry(carol, 3, Inbox.sendSql(1, body))
        val rejected = listOf(
            copied,                                                                // Bob wrote it, Carol sends it
            copied.with("pub", bob.pub.toHex()),                                   // ... listed with Bob's key
            good.with("tx", good.getJSONObject("tx").with("signature", sig.toHex())),
            good.with("acc_id", 3),
            good.with("tx_hash", "00".repeat(32)),
            good.with("ready", false),                                             // a block would not take it now
            good.with("kind", "transfer"),
            entry(bob, 2, Inbox.sendSql(1, body) + "; SELECT 1"),                  // does more than deliver
            entry(bob, 2, Inbox.sendSql(5, body)),                                 // to another inbox
            entry(bob, 2, Inbox.sendSql(1, MessageV1.sealText(bob, carol.pub, "for Carol", 5))),
        )
        assertEquals(emptyList(), Inbox.pooledFrom(JSONArray(rejected), alice, 1, chainId).map { it.txHash })
        // Signed for another chain.
        assertEquals(emptyList(), Inbox.pooledFrom(JSONArray().put(good), alice, 1, sha256("other".toByteArray())))
        // Kept in order, the bad ones left out.
        val second = entry(bob, 2, Inbox.sendSql(1, MessageV1.sealText(bob, alice.pub, "second", 6)), nonce = 2)
        assertEquals(listOf("before the block", "second"),
            Inbox.pooledFrom(JSONArray(listOf(good, copied, second)), alice, 1, chainId).map { it.message.text })
    }
}
