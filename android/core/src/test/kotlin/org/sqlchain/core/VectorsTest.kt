package org.sqlchain.core

import org.json.JSONObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The vectors written by the Python reference (tests/vectors/): this code must give the same bytes. */
class VectorsTest {
    private val dir = File(System.getProperty("sqlchain.vectors") ?: "../../tests/vectors")
    private val client = JSONObject(File(dir, "client_v1.json").readText())
    private val messages = JSONObject(File(dir, "messaging_v1.json").readText()).getJSONArray("vectors")

    @Test
    fun mnemonicsFromEntropy() {
        val a = client.getJSONArray("mnemonics")
        for (i in 0 until a.length()) {
            val v = a.getJSONObject(i)
            assertEquals(v.getString("mnemonic"), Bip39.fromEntropy(v.getString("entropy").hexToBytes()))
            assertTrue(Bip39.isValid(v.getString("mnemonic")))
        }
        assertFalse(Bip39.isValid("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"))
        assertFalse(Bip39.isValid("hello world"))
        assertTrue(Bip39.isValid(Bip39.generate()))
    }

    @Test
    fun keysFromMnemonics() {
        val a = client.getJSONArray("keys")
        for (i in 0 until a.length()) {
            val v = a.getJSONObject(i)
            val k = Key.fromMnemonic(v.getString("mnemonic"), v.getInt("index"))
            assertEquals(v.getString("path"), Key.DERIVATION_PATH.format(v.getInt("index")))
            assertEquals(v.getString("priv"), k.priv.toHex())
            assertEquals(v.getString("pub"), k.pub.toHex())
        }
    }

    @Test
    fun signedTransactions() {
        val chainId = client.getString("chain_id").hexToBytes()
        val signer = Key.fromHex(client.getString("signer_priv"))
        assertEquals(client.getString("signer_pub"), signer.pub.toHex())
        val a = client.getJSONArray("transactions")
        for (i in 0 until a.length()) {
            val v = a.getJSONObject(i)
            val expected = v.getJSONObject("tx")
            val unsigned = Tx.fromJson(JSONObject(expected.toString()).apply { remove("signature") })
            assertEquals(v.getString("message"), unsigned.message(chainId).toHex())
            assertEquals(v.getString("tx_hash"), unsigned.txHash(chainId).toHex())
            val tx = unsigned.signed(signer, chainId)
            assertEquals(expected.getString("signature"), tx.signature!!.toHex(), "RFC 6979, low s")
            assertTrue(tx.toJson().similar(expected), "${tx.toJson()} != $expected")
            assertTrue(verify(signer.pub, tx.message(chainId), tx.signature!!))
            assertFalse(verify(signer.pub, tx.message(chainId) + byteArrayOf(0), tx.signature!!))
        }
    }

    @Test
    fun messageVectors() {
        for (i in 0 until messages.length()) {
            val v = messages.getJSONObject(i)
            val sender = Key.fromHex(v.getString("sender_priv"))
            val recipient = Key.fromHex(v.getString("recipient_priv"))
            val body = MessageV1.seal(
                sender, recipient.pub, v.getString("content_hex").hexToBytes(), v.getLong("sent_ms"), v.getInt("kind"),
                ephemeral = Key.fromHex(v.getString("ephemeral_priv")), nonce = v.getString("nonce").hexToBytes(),
            )
            assertEquals(v.getString("body_hex"), body.toHex(), v.getString("name"))
            val m = MessageV1.open(recipient, body)
            assertEquals(v.getString("sender_pub"), m.senderPub.toHex())
            assertEquals(v.getLong("sent_ms"), m.sentMs)
            assertEquals(v.getString("content_hex"), m.content.toHex())
        }
    }

    @Test
    fun messagesOnlyOpenForTheRecipient() {
        val (alice, bob, carol) = listOf(Key.random(), Key.random(), Key.random())
        val body = MessageV1.sealText(bob, alice.pub, "for alice ✓")
        assertEquals("for alice ✓", MessageV1.open(alice, body).text)
        assertContentEquals(bob.pub, MessageV1.open(alice, body).senderPub)
        assertFailsWith<MessageException> { MessageV1.open(carol, body) }
        for (pos in listOf(0, 1, 34, 46, 100, body.size - 1)) {
            val changed = body.copyOf().also { it[pos] = (it[pos].toInt() xor 1).toByte() }
            assertFailsWith<MessageException> { MessageV1.open(alice, changed) }
        }
        assertNotEquals(body.toHex(), MessageV1.sealText(bob, alice.pub, "for alice ✓").toHex())
        assertFailsWith<MessageException> { MessageV1.sealText(bob, alice.pub, "x".repeat(MessageV1.MAX_CONTENT + 1)) }
    }

    @Test
    fun theKitIsPackaged() {
        assertTrue("CREATE FUNCTION send(p_body bytea)" in Inbox.INSTALL_SQL)
        assertEquals(File(dir, "../../apps/messaging/inbox.sql").readText(), Inbox.INSTALL_SQL)
    }
}
