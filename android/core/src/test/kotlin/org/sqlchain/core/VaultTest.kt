package org.sqlchain.core

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.json.JSONObject
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The account's encrypted records (SQLCHAIN/vault/v1): what only its key can read. */
class VaultTest {
    private val dev = "remember always you liberty human group will win over abuse govern virus"
    private val alice = Key.fromMnemonic(dev, 1)
    private val bob = Key.fromMnemonic(dev, 2)
    private fun vault(k: Key) = Vault(Wallet(Api("http://127.0.0.1:1"), k))   // no node needed

    @Test
    fun recordsComeBackWithTheirName() {
        val v = vault(alice)
        val content = JSONObject().put("name", "Bob ✓").put("notes", "met at the meetup\nlikes tea").put("acc", 42)
        val body = v.seal("contact:42", content)
        assertTrue(body.size in Vault.BUCKETS.toList(), "${body.size} bytes")
        val (name, back) = v.open(v.id("contact:42"), body)
        assertEquals("contact:42", name)
        assertEquals("Bob ✓", back.getString("name"))
        assertEquals("met at the meetup\nlikes tea", back.getString("notes"))
        assertEquals(42, back.getInt("acc"))
        assertFalse(body.contentEquals(v.seal("contact:42", content)), "a new nonce each time")
        assertContentEquals(v.id("profile"), vault(alice).id("profile"), "the same ids on every phone")
    }

    /** The format as docs/ANDROID.md and Vault's comment give it, computed here without Vault. */
    @Test
    fun formatIsTheDocumentedOne() {
        fun hkdf(info: String) = ByteArray(32).also {
            val g = HKDFBytesGenerator(SHA256Digest())
            g.init(HKDFParameters(alice.priv, alice.pub, info.toByteArray()))
            g.generateBytes(it, 0, 32)
        }
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(hkdf("SQLCHAIN/vault/v1 id"), "HmacSHA256")) }
        val id = mac.doFinal("profile".toByteArray()).copyOf(16)
        val v = vault(alice)
        assertContentEquals(id, v.id("profile"))

        val nonce = ByteArray(12) { it.toByte() }
        val body = v.seal("profile", JSONObject().put("name", "Alice"), nonce)
        assertEquals(128, body.size)
        assertEquals(1, body[0].toInt())
        assertContentEquals(nonce, body.copyOfRange(1, 13))
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(hkdf("SQLCHAIN/vault/v1 enc"), "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(byteArrayOf(1) + id)
        val plain = c.doFinal(body.copyOfRange(13, body.size))
        val n = ByteBuffer.wrap(plain).short.toInt()
        val json = JSONObject(String(plain, 2, n))
        assertEquals("profile", json.getString("record"))
        assertEquals("Alice", json.getString("name"))
        assertTrue((2 + n until plain.size).all { plain[it].toInt() == 0 }, "zero padding")
    }

    @Test
    fun onlyTheKeyReadsItsRecordsWhereTheyWereWritten() {
        val v = vault(alice)
        val body = v.seal("profile", JSONObject().put("name", "Alice"))
        assertFalse(v.id("profile").contentEquals(vault(bob).id("profile")), "ids depend on the key")
        assertFailsWith<VaultException> { vault(bob).open(vault(bob).id("profile"), body) }
        assertFailsWith<VaultException> { v.open(v.id("contact:1"), body) }          // moved to another id
        val changed = body.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }
        assertFailsWith<VaultException> { v.open(v.id("profile"), changed) }
        assertFailsWith<VaultException> { v.open(v.id("profile"), body.copyOf(20)) }
    }

    @Test
    fun sizesAreBuckets() {
        val v = vault(alice)
        fun size(chars: Int) = v.seal("profile", JSONObject().put("notes", "x".repeat(chars))).size
        assertEquals(128, size(1))
        assertEquals(256, size(100))
        assertEquals(16384, size(16000))
        assertFailsWith<VaultException> { size(Vault.MAX_CONTENT) }
    }

    @Test
    fun writesFitInTransactions() {
        val v = vault(alice)
        val rows = (1..40).map { v.id("contact:$it") to v.seal("contact:$it", JSONObject().put("name", "n$it")) }
        val one = Vault.writeSql(rows.take(2), listOf(v.id("contact:99")), 65536)
        assertEquals(1, one.size)
        assertTrue(one[0].startsWith("CREATE TABLE IF NOT EXISTS vault "), one[0])
        assertTrue("ON CONFLICT (id) DO UPDATE SET body = excluded.body" in one[0])
        assertTrue("DELETE FROM vault WHERE id IN ('\\x${v.id("contact:99").toHex()}'::bytea)" in one[0], one[0])

        val many = Vault.writeSql(rows, (100..140).map { v.id("contact:$it") }, 4000)
        assertTrue(many.size > 3)
        assertTrue(many.all { it.length <= 4000 && it.startsWith("CREATE TABLE IF NOT EXISTS vault ") })
        rows.forEach { (id, body) -> assertEquals(1, many.count { "'\\x${id.toHex()}'::bytea, '\\x${body.toHex()}'::bytea" in it }) }
        assertEquals(emptyList(), Vault.writeSql(emptyList(), emptyList(), 65536))
    }
}
