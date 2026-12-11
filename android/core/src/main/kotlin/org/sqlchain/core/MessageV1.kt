package org.sqlchain.core

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class MessageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A decrypted message. Check [senderPub] against the sending account's key before trusting it. */
class Message(val senderPub: ByteArray, val sentMs: Long, val kind: Int, val content: ByteArray) {
    val text: String get() = String(content, Charsets.UTF_8)
}

/**
 * The encrypted message format SQLCHAIN/msg/v1 (docs/MESSAGING.md §2; reference: sqlchaind/messaging.py):
 *
 *     body      = 0x01 || ephemeral_pub (33) || nonce (12) || AES-256-GCM(key, nonce, plaintext, aad) (+16 tag)
 *     key       = HKDF-SHA256(x(ephemeral_priv · recipient_pub), salt = ephemeral_pub || recipient_pub,
 *                             info = "SQLCHAIN/msg/v1", 32)
 *     aad       = 0x01 || ephemeral_pub || recipient_pub
 *     plaintext = sender_pub (33) || int8 sent_ms || kind (1) || uint16 length || content || zeros
 *
 * Bodies are padded to one of [BUCKETS] bytes.
 */
object MessageV1 {
    const val VERSION = 1
    const val KIND_TEXT = 1
    /** An invitation to a chat: int8 owner || int8 room || UTF-8 note ([inviteContent]). */
    const val KIND_INVITE = 2
    /** The same, to a document (a room of kind doc): the app says so before it reads the room. */
    const val KIND_INVITE_DOC = 3
    val BUCKETS = intArrayOf(256, 512, 1024, 2048, 4096)
    const val HEADER = 1 + 33 + 12
    const val TAG = 16
    const val INNER = 33 + 8 + 1 + 2
    val MAX_CONTENT = BUCKETS.last() - HEADER - TAG - INNER
    private val INFO = "SQLCHAIN/msg/v1".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    /** Encrypt to [recipientPub]. [ephemeral] and [nonce] are given only by test vectors. */
    fun seal(
        sender: Key, recipientPub: ByteArray, content: ByteArray, sentMs: Long, kind: Int = KIND_TEXT,
        ephemeral: Key = Key.random(random), nonce: ByteArray = ByteArray(12).also { random.nextBytes(it) },
    ): ByteArray {
        if (content.size > MAX_CONTENT) throw MessageException("the message is ${content.size} bytes; at most $MAX_CONTENT")
        require(nonce.size == 12 && recipientPub.size == 33) { "nonce must be 12 bytes and recipient_pub 33" }
        val ephPub = ephemeral.pub
        val inner = ByteBuffer.allocate(INNER + content.size)
            .put(sender.pub).putLong(sentMs).put(kind.toByte()).putShort(content.size.toShort()).put(content).array()
        val size = BUCKETS.first { it >= HEADER + TAG + inner.size }
        val plaintext = inner + ByteArray(size - HEADER - TAG - inner.size)
        val key = sharedKey(ephemeral.priv, recipientPub, ephPub, recipientPub)
        val aad = byteArrayOf(VERSION.toByte()) + ephPub + recipientPub
        return byteArrayOf(VERSION.toByte()) + ephPub + nonce + aes(Cipher.ENCRYPT_MODE, key, nonce, aad, plaintext)
    }

    fun sealText(sender: Key, recipientPub: ByteArray, text: String, sentMs: Long = System.currentTimeMillis()) =
        seal(sender, recipientPub, text.toByteArray(Charsets.UTF_8), sentMs)

    /** The content of a [KIND_INVITE] or [KIND_INVITE_DOC] request: the room ([owner], [room]) and a note. */
    fun inviteContent(owner: Long, room: Long, note: String = ""): ByteArray =
        i64(owner) + i64(room) + note.toByteArray(Charsets.UTF_8)

    /** (owner, room, note) of an invitation's content. Only a hint: the room itself says whether
     *  the recipient is in it (room_state). */
    fun parseInvite(content: ByteArray): Triple<Long, Long, String> {
        if (content.size < 16) throw MessageException("not an invitation")
        val b = ByteBuffer.wrap(content)
        return Triple(b.long, b.long, String(content, 16, content.size - 16, Charsets.UTF_8))
    }

    /** Decrypt a body sent to [recipient]; throws [MessageException] if it is not one. */
    fun open(recipient: Key, body: ByteArray): Message {
        if (body.size !in BUCKETS || body[0].toInt() != VERSION) throw MessageException("not a version 1 message")
        val ephPub = body.copyOfRange(1, 34)
        val nonce = body.copyOfRange(34, HEADER)
        val plaintext = try {
            val key = sharedKey(recipient.priv, ephPub, ephPub, recipient.pub)
            aes(Cipher.DECRYPT_MODE, key, nonce, byteArrayOf(VERSION.toByte()) + ephPub + recipient.pub,
                body.copyOfRange(HEADER, body.size))
        } catch (e: GeneralSecurityException) {
            throw MessageException("cannot decrypt: not for this key, or changed", e)
        } catch (e: IllegalArgumentException) {
            throw MessageException("cannot decrypt: bad ephemeral key", e)
        }
        val b = ByteBuffer.wrap(plaintext)
        val senderPub = ByteArray(33).also { b.get(it) }
        val sentMs = b.long
        val kind = b.get().toInt() and 0xff
        val n = b.short.toInt() and 0xffff
        if (INNER + n > plaintext.size || (INNER + n until plaintext.size).any { plaintext[it].toInt() != 0 }) {
            throw MessageException("malformed plaintext")
        }
        return Message(senderPub, sentMs, kind, plaintext.copyOfRange(INNER, INNER + n))
    }

    private fun sharedKey(priv: ByteArray, pub: ByteArray, ephPub: ByteArray, recipientPub: ByteArray): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(Secp256k1.ecdh(priv, pub), ephPub + recipientPub, INFO))
        return ByteArray(32).also { hkdf.generateBytes(it, 0, 32) }
    }

    private fun aes(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
        c.updateAAD(aad)
        return c.doFinal(data)
    }
}
