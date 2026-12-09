package org.sqlchain.core

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VaultException(message: String) : Exception(message)

/**
 * The account's own encrypted records, kept on the chain in its schema, so that whoever has the
 * key (the recovery words) gets them back on any phone. The app keeps there its contacts and
 * their notes, and a name and notes for the account itself (docs/ANDROID.md §5). Format
 * SQLCHAIN/vault/v1:
 *
 *     table     vault(id bytea PRIMARY KEY, body bytea NOT NULL), in the account's schema
 *     keys      enc_key = HKDF-SHA256(priv, salt = pub, info = "SQLCHAIN/vault/v1 enc", 32)
 *               id_key  = HKDF-SHA256(priv, salt = pub, info = "SQLCHAIN/vault/v1 id", 32)
 *     id        = HMAC-SHA256(id_key, name)[0..16]       a record's name: "profile", "contact:42"
 *     body      = 0x01 || nonce (12) || AES-256-GCM(enc_key, nonce, plaintext, aad = 0x01 || id) (+16 tag)
 *     plaintext = uint16 length || content || zeros, so that the body is one of [BUCKETS] bytes
 *     content   = a JSON object, UTF-8, whose "record" is the record's name
 *
 * Only the key's owner can read a record or tell which one it is. The nodes see how many records
 * there are, their size buckets, and when they change. A record cannot be moved to another id
 * (the id is authenticated), but a node can serve an older version of one, or leave one out.
 */
class Vault(val wallet: Wallet) {
    private val encKey = derive(wallet.key, "enc")
    private val idKey = derive(wallet.key, "id")
    private val random = SecureRandom()

    /** The id of record [name]: the same for a key on every phone, opaque to others. */
    fun id(name: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(idKey, "HmacSHA256"))
        return mac.doFinal(name.toByteArray(Charsets.UTF_8)).copyOf(ID_SIZE)
    }

    /** Encrypt [content] as record [name] (its "record" is set to [name]). [nonce]: tests only. */
    fun seal(name: String, content: JSONObject, nonce: ByteArray = ByteArray(12).also { random.nextBytes(it) }): ByteArray {
        require(nonce.size == 12) { "the nonce must be 12 bytes" }
        val bytes = JSONObject(content.toString()).put("record", name).toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_CONTENT) throw VaultException("the record is ${bytes.size} bytes; at most $MAX_CONTENT")
        val size = BUCKETS.first { it >= HEADER + TAG + 2 + bytes.size }
        val plaintext = ByteBuffer.allocate(size - HEADER - TAG).putShort(bytes.size.toShort()).put(bytes).array()
        val id = id(name)
        return byteArrayOf(VERSION.toByte()) + nonce + aes(Cipher.ENCRYPT_MODE, nonce, byteArrayOf(VERSION.toByte()) + id, plaintext)
    }

    /** The record stored under [id]: its name and content. Throws [VaultException] if [body] was
     *  not written by this key for this id. */
    fun open(id: ByteArray, body: ByteArray): Pair<String, JSONObject> {
        if (body.size < HEADER + TAG + 2 || body[0].toInt() != VERSION) throw VaultException("not a vault record (v$VERSION)")
        val nonce = body.copyOfRange(1, HEADER)
        val plaintext = try {
            aes(Cipher.DECRYPT_MODE, nonce, byteArrayOf(VERSION.toByte()) + id, body.copyOfRange(HEADER, body.size))
        } catch (e: java.security.GeneralSecurityException) {
            throw VaultException("cannot decrypt: another key wrote it, or it was changed")
        }
        val n = ByteBuffer.wrap(plaintext).short.toInt() and 0xffff
        if (2 + n > plaintext.size || (2 + n until plaintext.size).any { plaintext[it].toInt() != 0 }) {
            throw VaultException("malformed plaintext")
        }
        val content = try {
            JSONObject(String(plaintext, 2, n, Charsets.UTF_8))
        } catch (e: org.json.JSONException) {
            throw VaultException("the content is not a JSON object")
        }
        val name = content.optString("record")
        if (!id(name).contentEquals(id)) throw VaultException("the record's name does not match its id")
        return name to content
    }

    /**
     * Every record of the account (a paid query): name → content, and how many rows could not be
     * read. Empty if the account never stored one.
     */
    fun load(): Pair<Map<String, JSONObject>, Int> {
        val rows = try {
            wallet.query(LOAD_SQL).rows()
        } catch (e: Exception) {
            if (e !is TxFailed && e !is ApiException) throw e
            if ("relation \"vault\" does not exist" in (e.message ?: "")) return emptyMap<String, JSONObject>() to 0
            throw e
        }
        val out = mutableMapOf<String, JSONObject>()
        var bad = 0
        for (r in rows) {
            try {
                val (name, content) = open(r.getString(0).hexToBytes(), r.getString(1).hexToBytes())
                out[name] = content
            } catch (e: VaultException) {
                bad++
            }
        }
        return out to bad
    }

    /**
     * Store [put] (name → content, replacing what is there) and delete the records named in
     * [remove]: one exec per [maxPayload] bytes of SQL. With [wait], returns once blocks include
     * them, and throws [TxFailed] if one failed (those before it are stored); otherwise returns
     * the node's answers ({"status": "pending", "tx_hash", …}: see [Wallet.waitFor]).
     */
    fun write(put: Map<String, JSONObject>, remove: Collection<String> = emptyList(), wait: Boolean = true,
              maxPayload: Int = wallet.config.optInt("max_payload_bytes", 65536)): List<JSONObject> =
        writeSql(put.map { (name, c) -> id(name) to seal(name, c) }, remove.map(::id), maxPayload)
            .map { wallet.exec(it, wait).also { r -> if (wait) r.rows() } }

    companion object {
        const val VERSION = 1
        const val ID_SIZE = 16
        const val HEADER = 1 + 12
        const val TAG = 16
        val BUCKETS = intArrayOf(128, 256, 512, 1024, 2048, 4096, 8192, 16384)
        val MAX_CONTENT = BUCKETS.last() - HEADER - TAG - 2
        const val LOAD_SQL = "SELECT id, body FROM vault ORDER BY id"
        private const val CREATE = "CREATE TABLE IF NOT EXISTS vault (id bytea PRIMARY KEY, body bytea NOT NULL)"

        private fun derive(key: Key, what: String): ByteArray {
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(key.priv, key.pub, "SQLCHAIN/vault/v1 $what".toByteArray(Charsets.US_ASCII)))
            return ByteArray(32).also { hkdf.generateBytes(it, 0, 32) }
        }

        private fun bytea(b: ByteArray) = "'\\x${b.toHex()}'::bytea"

        /** The statements that store [rows] (id, body) and delete [remove] (ids), each under
         *  [maxPayload] bytes; each starts by creating the table if needed. */
        fun writeSql(rows: List<Pair<ByteArray, ByteArray>>, remove: List<ByteArray>, maxPayload: Int): List<String> {
            val upsert = " ON CONFLICT (id) DO UPDATE SET body = excluded.body"
            val out = mutableListOf<String>()
            var values = mutableListOf<String>()
            var ids = mutableListOf<String>()
            fun sql(): String = buildString {
                append(CREATE)
                if (values.isNotEmpty()) append("; INSERT INTO vault VALUES ").append(values.joinToString(", ")).append(upsert)
                if (ids.isNotEmpty()) append("; DELETE FROM vault WHERE id IN (").append(ids.joinToString(", ")).append(")")
            }
            fun flush() {
                if (values.isNotEmpty() || ids.isNotEmpty()) out += sql()
                values = mutableListOf()
                ids = mutableListOf()
            }
            for ((id, body) in rows) {
                values += "(${bytea(id)}, ${bytea(body)})"
                if (sql().length > maxPayload) {
                    val last = values.removeAt(values.size - 1)
                    flush()
                    values += last
                    check(sql().length <= maxPayload) { "a record does not fit in $maxPayload bytes" }
                }
            }
            for (id in remove) {
                ids += bytea(id)
                if (sql().length > maxPayload) {
                    val last = ids.removeAt(ids.size - 1)
                    flush()
                    ids += last
                }
            }
            flush()
            return out
        }
    }

    private fun aes(mode: Int, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, SecretKeySpec(encKey, "AES"), GCMParameterSpec(TAG * 8, nonce))
        c.updateAAD(aad)
        return c.doFinal(data)
    }
}
