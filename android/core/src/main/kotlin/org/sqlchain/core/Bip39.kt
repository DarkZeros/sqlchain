package org.sqlchain.core

import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import java.security.SecureRandom
import java.text.Normalizer

/** BIP39 mnemonics (English word list), as the Python `mnemonic` package and eth-account use them. */
object Bip39 {
    val words: List<String> by lazy {
        // By absolute path: in a minified app (R8) this class may have another name and package.
        val stream = Bip39::class.java.getResourceAsStream("/org/sqlchain/core/bip39-english.txt")
            ?: error("bip39-english.txt is missing from the resources")
        stream.bufferedReader().use { r -> r.readLines().map { it.trim() }.filter { it.isNotEmpty() } }
            .also { check(it.size == 2048) { "the word list must have 2048 words" } }
    }
    private val index: Map<String, Int> by lazy { words.withIndex().associate { it.value to it.index } }

    fun normalize(mnemonic: String): String =
        Normalizer.normalize(mnemonic, Normalizer.Form.NFKD).trim().lowercase().split(Regex("\\s+")).joinToString(" ")

    /** 16 bytes of entropy give 12 words, 32 give 24. */
    fun fromEntropy(entropy: ByteArray): String {
        require(entropy.size in 16..32 && entropy.size % 4 == 0) { "entropy must be 16, 20, 24, 28 or 32 bytes" }
        val bits = bits(entropy, entropy.size * 8) + bits(sha256(entropy), entropy.size * 8 / 32)
        return (0 until bits.size / 11).joinToString(" ") { w ->
            var n = 0
            for (j in 0 until 11) n = (n shl 1) or (if (bits[w * 11 + j]) 1 else 0)
            words[n]
        }
    }

    fun generate(random: SecureRandom = SecureRandom()): String =
        fromEntropy(ByteArray(16).also { random.nextBytes(it) })

    /** Known words, a valid length and a matching checksum. */
    fun isValid(mnemonic: String): Boolean {
        val ws = normalize(mnemonic).split(" ")
        if (ws.size !in setOf(12, 15, 18, 21, 24) || ws.any { it !in index }) return false
        val bits = BooleanArray(ws.size * 11)
        ws.forEachIndexed { i, w ->
            val n = index.getValue(w)
            for (j in 0 until 11) bits[i * 11 + j] = (n shr (10 - j)) and 1 == 1
        }
        val entBits = ws.size * 11 * 32 / 33
        val entropy = ByteArray(entBits / 8)
        for (i in 0 until entBits) if (bits[i]) entropy[i / 8] = (entropy[i / 8].toInt() or (0x80 ushr (i % 8))).toByte()
        return fromEntropy(entropy) == ws.joinToString(" ")
    }

    /** The 64-byte seed: PBKDF2-HMAC-SHA512, 2048 rounds, salt "mnemonic" + passphrase. */
    fun toSeed(mnemonic: String, passphrase: String = ""): ByteArray {
        val gen = PKCS5S2ParametersGenerator(SHA512Digest())
        val salt = Normalizer.normalize("mnemonic$passphrase", Normalizer.Form.NFKD).toByteArray(Charsets.UTF_8)
        gen.init(normalize(mnemonic).toByteArray(Charsets.UTF_8), salt, 2048)
        return (gen.generateDerivedParameters(512) as KeyParameter).key
    }

    private fun bits(data: ByteArray, n: Int) = BooleanArray(n) { i -> (data[i / 8].toInt() shr (7 - i % 8)) and 1 == 1 }
}
