package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Document
import org.sqlchain.core.RoomCrypto
import org.sqlchain.core.Sharing
import org.sqlchain.messenger.ui.formatBytes
import java.util.Base64
import kotlin.math.roundToInt

/*
 * Documents (docs/MESSAGING.md §5): text, a picture or any file, as one of this account's data
 * items and as each version of a shared document. A note is a document of text.
 */

/** Bytes kept in the app's JSON files. */
fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)

const val OCTET_STREAM = "application/octet-stream"

/** Room the header leaves in a document for a picture or file (the title, type and name). */
private const val HEADER_ROOM = 1024

/** The most a picture or file may be in a data item, and in a shared document's version. */
val MAX_ITEM_FILE = Sharing.MAX_DOCUMENT - HEADER_ROOM
val MAX_VERSION_FILE = RoomCrypto.MAX_CONTENT - HEADER_ROOM

/** A document of text; [name]: the file it came from, if any. */
fun textDocument(text: String, name: String = ""): Document =
    fileDocument(Document.TEXT, name, text.toByteArray(Charsets.UTF_8))

/** A picture or file: [type] its MIME type, [name] its file name. */
fun fileDocument(type: String, name: String, data: ByteArray): Document =
    Document(JSONObject().put("type", type.ifBlank { OCTET_STREAM }).apply { if (name.isNotBlank()) put("name", name) }, data)

/** A shared document's version: the document's type, name and data, and nothing else. */
fun versionContent(d: Document): ByteArray = Document.encode(fileDocument(d.type, d.name, d.data).header, d.data)

/** One line for a document: its text, or its file's name. */
fun docLine(d: Document): String = when {
    d.isText -> d.text
    d.name.isNotEmpty() -> d.name
    d.isImage -> "Picture"
    else -> "File"
}

/** What a message keeps of a post: its text and, for a version of a shared document, the
 *  document (base64). Null: a document version that is not a document, so not readable. */
fun postFields(kind: Int, content: ByteArray): Pair<String, String?>? {
    if (kind != RoomCrypto.KIND_DOC) return String(content, Charsets.UTF_8) to null
    val d = runCatching { Document.decode(content) }.getOrNull() ?: return null
    return docLine(d) to b64(content)
}

/** A version of a shared document (kind doc): what it holds. Versions kept on this phone from
 *  before documents could be pictures or files are text. */
val ChatMessage.document: Document?
    get() {
        if (kind != RoomCrypto.KIND_DOC) return null
        val d = doc ?: return textDocument(text)
        return runCatching { Document.decode(unb64(d)) }.getOrNull()
    }

/** "cat.jpg" → "cat.webp". */
fun renamed(name: String, extension: String): String {
    val base = name.substringBeforeLast('.', name).ifBlank { "picture" }
    return "$base.$extension"
}

/**
 * A picture of [width] × [height] made to fit [budget] bytes: its longest side at most [maxSide]
 * pixels, at a lower quality, then smaller, until it fits. [encode] (width, height, quality)
 * gives its bytes. Null: it does not fit even at [minSide] pixels.
 */
fun fitPicture(
    width: Int, height: Int, budget: Int, maxSide: Int = 800, minSide: Int = 120,
    qualities: IntArray = intArrayOf(80, 65, 50), encode: (Int, Int, Int) -> ByteArray,
): ByteArray? {
    val longest = maxOf(width, height)
    if (longest <= 0) return null
    var side = minOf(maxSide, longest)
    while (side >= minOf(minSide, longest)) {
        val scale = side.toDouble() / longest
        val w = maxOf(1, (width * scale).roundToInt())
        val h = maxOf(1, (height * scale).roundToInt())
        for (q in qualities) {
            val b = encode(w, h, q)
            if (b.size <= budget) return b
        }
        if (side == minOf(minSide, longest)) break
        side = maxOf(side * 4 / 5, minOf(minSide, longest))
    }
    return null
}

/** Why a file is not taken: [size] (null: not known, over [budget]). */
fun tooBig(name: String, size: Long?, budget: Int): String =
    "“$name” is ${size?.let { formatBytes(it) } ?: "larger"}: a document holds at most ${formatBytes(budget.toLong())}. " +
        "Keep the file elsewhere and save a link to it."

/**
 * This account's items after reading its data table: those on the [chain] that it reads, those of
 * [local] not saved yet (pending, kept over an older version on the chain), and those the chain
 * still holds ([held]: ids) but this build cannot read, written in the format of an earlier
 * build: the phone's copy stays, and saving it again writes it as a document.
 */
fun mergeItems(local: List<MyItem>, chain: List<MyItem>, held: Set<String>): List<MyItem> {
    val pending = local.filter { !it.onChain && chain.none { c -> c.id == it.id && c.version >= it.version } }
    val unreadable = local.filter { it.onChain && it.id in held && chain.none { c -> c.id == it.id } }
    return chain.filter { c -> pending.none { it.id == c.id } } + pending + unreadable
}
