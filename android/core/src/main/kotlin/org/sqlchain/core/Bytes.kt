package org.sqlchain.core

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

fun sha256(vararg parts: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    for (p in parts) md.update(p)
    return md.digest()
}

fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA512")
    mac.init(SecretKeySpec(key, "HmacSHA512"))
    return mac.doFinal(data)
}

/** 8 bytes, signed big-endian: how the chain encodes every integer it hashes. */
fun i64(v: Long): ByteArray = ByteBuffer.allocate(8).putLong(v).array()

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val b = this[i].toInt() and 0xff
        out[2 * i] = HEX_DIGITS[b ushr 4]
        out[2 * i + 1] = HEX_DIGITS[b and 0x0f]
    }
    return String(out)
}

/** Hex to bytes. Accepts the `0x` and `\x` (PostgreSQL bytea) prefixes. */
fun String.hexToBytes(): ByteArray {
    val s = trim().removePrefix("0x").removePrefix("\\x")
    require(s.length % 2 == 0) { "odd-length hex" }
    return ByteArray(s.length / 2) { i ->
        val hi = Character.digit(s[2 * i], 16)
        val lo = Character.digit(s[2 * i + 1], 16)
        require(hi >= 0 && lo >= 0) { "not hex: $this" }
        ((hi shl 4) or lo).toByte()
    }
}

fun isHex(s: String, bytes: Int? = null): Boolean {
    val t = s.trim().removePrefix("0x").removePrefix("\\x")
    return t.length % 2 == 0 && t.all { Character.digit(it, 16) >= 0 } && (bytes == null || t.length == 2 * bytes)
}
