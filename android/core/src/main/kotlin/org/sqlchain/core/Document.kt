package org.sqlchain.core

import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * A document of messaging v1.1 (docs/MESSAGING.md §5; reference: sqlchaind/document.py): text, a
 * picture or any file, in a data item of kind "doc" and in each version of a shared document
 * (a post of kind [RoomCrypto.KIND_DOC]):
 *
 *     document = uint16 n || header (n bytes: UTF-8 JSON object, keys sorted, no spaces) || data
 *
 * The header's "type" is the data's MIME type ([TEXT] for text, in UTF-8: a note is a document of
 * text) and "name" its file name, when it has one. An item's header also holds the item's fields.
 */
class Document(val header: JSONObject, val data: ByteArray) {
    val type: String get() = header.optString("type", "")
    val name: String get() = header.optString("name", "")
    val isText: Boolean get() = type == TEXT
    val isImage: Boolean get() = type.startsWith("image/")
    val text: String get() = String(data, Charsets.UTF_8)

    fun encode(): ByteArray = encode(header, data)

    companion object {
        const val TEXT = "text/plain"

        fun encode(header: JSONObject, data: ByteArray = ByteArray(0)): ByteArray {
            val h = canonicalJson(header).toByteArray(Charsets.UTF_8)
            if (h.size > 0xFFFF) throw CryptoException("the header is over 65535 bytes")
            return ByteBuffer.allocate(2 + h.size + data.size).putShort(h.size.toShort()).put(h).put(data).array()
        }

        fun decode(doc: ByteArray): Document {
            if (doc.size < 2) throw CryptoException("not a document")
            val n = ((doc[0].toInt() and 0xFF) shl 8) or (doc[1].toInt() and 0xFF)
            if (2 + n > doc.size) throw CryptoException("not a document: the header is cut")
            val json = try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(doc, 2, n)).toString()
            } catch (e: CharacterCodingException) {
                throw CryptoException("not a document: the header is not JSON", e)
            }
            val header = try {
                JSONObject(json)
            } catch (e: JSONException) {
                throw CryptoException("not a document: the header is not a JSON object", e)
            }
            return Document(header, doc.copyOfRange(2 + n, doc.size))
        }

        /** A document of text (what a note is). */
        fun text(t: String, header: JSONObject = JSONObject()): ByteArray =
            encode(JSONObject(header.toString()).put("type", TEXT), t.toByteArray(Charsets.UTF_8))
    }
}
