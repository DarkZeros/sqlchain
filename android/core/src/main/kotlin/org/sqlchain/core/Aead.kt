package org.sqlchain.core

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A version 1.1 body or key copy that is malformed, not for this key, or tampered with. */
class CryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** What the v1.1 formats are built from: HKDF-SHA256, HMAC-SHA256 and AES-256-GCM. */
internal object Aead {
    const val TAG = 16
    private val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info))
        return ByteArray(length).also { g.generateBytes(it, 0, length) }
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plaintext)

    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray, what: String): ByteArray = try {
        cipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(ciphertext)
    } catch (e: GeneralSecurityException) {
        throw CryptoException("cannot decrypt $what: not for this key, or tampered with", e)
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher {
        require(key.size == 32 && nonce.size == 12) { "AES-256-GCM takes a 32-byte key and a 12-byte nonce" }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
            updateAAD(aad)
        }
    }

    /** x of ECDH(priv, pub); a [CryptoException] if [pub] is not a key of the curve. */
    fun ecdh(priv: ByteArray, pub: ByteArray): ByteArray = try {
        Secp256k1.ecdh(priv, pub)
    } catch (e: IllegalArgumentException) {
        throw CryptoException("not a public key of the curve", e)
    }
}

/** 4 bytes, big-endian: epochs and versions in the v1.1 formats. */
internal fun u32(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()

/** JSON with sorted keys and no spaces, as the Python reference writes it (`sort_keys=True`). */
fun canonicalJson(v: Any?): String = StringBuilder().also { writeJson(v, it) }.toString()

private fun writeJson(v: Any?, out: StringBuilder) {
    when (v) {
        null, JSONObject.NULL -> out.append("null")
        is JSONObject -> {
            out.append('{')
            v.keySet().sorted().forEachIndexed { i, k ->
                if (i > 0) out.append(',')
                quote(k, out)
                out.append(':')
                writeJson(v.opt(k), out)
            }
            out.append('}')
        }
        is Map<*, *> -> writeJson(JSONObject(v), out)
        is JSONArray -> {
            out.append('[')
            for (i in 0 until v.length()) {
                if (i > 0) out.append(',')
                writeJson(v.opt(i), out)
            }
            out.append(']')
        }
        is Collection<*> -> writeJson(JSONArray(v), out)
        is String -> quote(v, out)
        is Boolean, is Int, is Long -> out.append(v.toString())
        is Number -> out.append(JSONObject.numberToString(v))
        else -> quote(v.toString(), out)
    }
}

/** As Python's json.dumps(ensure_ascii=False): only quotes, backslashes and control characters
 *  are escaped. */
private fun quote(s: String, out: StringBuilder) {
    out.append('"')
    for (c in s) when {
        c == '"' -> out.append("\\\"")
        c == '\\' -> out.append("\\\\")
        c == '\n' -> out.append("\\n")
        c == '\r' -> out.append("\\r")
        c == '\t' -> out.append("\\t")
        c == '\b' -> out.append("\\b")
        c == '\u000c' -> out.append("\\f")
        c < ' ' -> out.append("\\u%04x".format(c.code))
        else -> out.append(c)
    }
    out.append('"')
}
