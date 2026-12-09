package org.sqlchain.core

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.crypto.signers.HMacDSAKCalculator
import org.bouncycastle.math.ec.ECPoint
import java.math.BigInteger
import java.security.SecureRandom

object Secp256k1 {
    private val params = CustomNamedCurves.getByName("secp256k1")
    val domain = ECDomainParameters(params.curve, params.g, params.n, params.h)
    val n: BigInteger = params.n
    private val halfN: BigInteger = n.shiftRight(1)

    /** A public key (33 compressed or 65 uncompressed bytes); throws if it is not on the curve. */
    fun point(pub: ByteArray): ECPoint = domain.curve.decodePoint(pub).also {
        require(!it.isInfinity && it.isValid) { "not a secp256k1 public key" }
    }

    /** A compressed key of a point of the curve: what messages can be encrypted for. */
    fun isPublicKey(pub: ByteArray): Boolean = pub.size == 33 && runCatching { point(pub) }.isSuccess

    /** What the chain takes as an address (sqlchain.valid_pub): 33 bytes that start with 02 or 03.
     *  It need not be a point of the curve: credits sent to such a key can never be spent, and
     *  rent deletes its account when they run out. Only faucets refuse it. */
    fun isAddress(pub: ByteArray): Boolean = pub.size == 33 && (pub[0] == 2.toByte() || pub[0] == 3.toByte())

    fun publicKey(priv: BigInteger): ByteArray = domain.g.multiply(priv).normalize().getEncoded(true)

    /** The x coordinate of priv · pub (32 bytes): the ECDH shared secret. */
    fun ecdh(priv: ByteArray, pub: ByteArray): ByteArray {
        val p = point(pub).multiply(BigInteger(1, priv)).normalize()
        require(!p.isInfinity) { "bad ECDH result" }
        return p.affineXCoord.encoded
    }

    fun lowS(s: BigInteger): BigInteger = if (s > halfN) n - s else s
}

fun BigInteger.to32(): ByteArray {
    val b = toByteArray()
    return when {
        b.size == 32 -> b
        b.size > 32 -> b.copyOfRange(b.size - 32, b.size)     // leading sign byte
        else -> ByteArray(32 - b.size) + b
    }
}

/** A secp256k1 private key. [pub] is the 33-byte compressed public key: the account's address. */
class Key(priv: ByteArray) {
    val priv: ByteArray = priv.copyOf()

    init {
        val d = BigInteger(1, this.priv)
        require(this.priv.size == 32 && d.signum() > 0 && d < Secp256k1.n) { "not a valid private key" }
    }

    val pub: ByteArray by lazy { Secp256k1.publicKey(BigInteger(1, priv)) }

    /** ECDSA over sha256(message), deterministic (RFC 6979) and low-s, as 64 bytes r || s.
     *  The same bytes as sqlchaind/keys.py, and what sqlchain.verify_signature checks. */
    fun sign(message: ByteArray): ByteArray {
        val signer = ECDSASigner(HMacDSAKCalculator(SHA256Digest()))
        signer.init(true, ECPrivateKeyParameters(BigInteger(1, priv), Secp256k1.domain))
        val (r, s) = signer.generateSignature(sha256(message))
        return r.to32() + Secp256k1.lowS(s).to32()
    }

    companion object {
        /** Ethereum's path, as sqlchaind/keys.py uses (decision D6 in TASKS.md). */
        const val DERIVATION_PATH = "m/44'/60'/0'/0/%d"

        fun random(random: SecureRandom = SecureRandom()): Key {
            while (true) {
                val b = ByteArray(32).also { random.nextBytes(it) }
                val d = BigInteger(1, b)
                if (d.signum() > 0 && d < Secp256k1.n) return Key(b)
            }
        }

        fun fromHex(hex: String) = Key(hex.hexToBytes())

        fun fromMnemonic(mnemonic: String, index: Int = 0, passphrase: String = ""): Key =
            Key(Bip32.derive(Bip39.toSeed(mnemonic, passphrase), DERIVATION_PATH.format(index)))
    }
}

fun verify(pub: ByteArray, message: ByteArray, signature: ByteArray): Boolean = runCatching {
    require(signature.size == 64)
    val v = ECDSASigner()
    v.init(false, ECPublicKeyParameters(Secp256k1.point(pub), Secp256k1.domain))
    v.verifySignature(sha256(message), BigInteger(1, signature.copyOfRange(0, 32)), BigInteger(1, signature.copyOfRange(32, 64)))
}.getOrDefault(false)

/** BIP32 private derivation. */
object Bip32 {
    fun derive(seed: ByteArray, path: String): ByteArray {
        val parts = path.split("/")
        require(parts.firstOrNull() == "m") { "a path starts with m" }
        val master = hmacSha512("Bitcoin seed".toByteArray(), seed)
        var k = master.copyOfRange(0, 32)
        var c = master.copyOfRange(32, 64)
        for (p in parts.drop(1)) {
            val hardened = p.endsWith("'") || p.endsWith("h")
            val i = p.trimEnd('\'', 'h').toLong() + if (hardened) 0x80000000L else 0L
            require(i in 0..0xffffffffL) { "bad path element $p" }
            val ser = byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte())
            val data = if (hardened) byteArrayOf(0) + k + ser else Key(k).pub + ser
            val h = hmacSha512(c, data)
            val il = BigInteger(1, h.copyOfRange(0, 32))
            val child = il.add(BigInteger(1, k)).mod(Secp256k1.n)
            require(il < Secp256k1.n && child.signum() != 0) { "invalid child key; use the next index" }
            k = child.to32()
            c = h.copyOfRange(32, 64)
        }
        return k
    }
}
