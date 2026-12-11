package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Document
import org.sqlchain.core.PooledPost
import org.sqlchain.core.Post
import org.sqlchain.core.RoomCrypto
import org.sqlchain.core.RoomEntry
import org.sqlchain.core.Sharing
import org.sqlchain.core.canonicalJson
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Documents (Documents.kt, docs/MESSAGING.md §5): one kind for text, pictures and files, in the
 * account's items and in shared documents' versions. No device, no node.
 */
class DocumentLogicTest {
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0, 0)

    // items ----------------------------------------------------------------------------------------

    /** Notes and documents stored before were text: they come back as documents of text. */
    @Test
    fun aNoteStoredBeforeIsADocumentOfText() {
        val old = JSONObject("""{"id":"ab","version":2,"kind":"note","title":"keys","text":"under the mat",""" +
            """"url":"","readers":[9],"updated":5,"on_chain":true}""")
        val i = MyItem.fromJson(old)
        assertEquals(Sharing.KIND_DOC, i.kind)
        assertEquals(Document.TEXT, i.type)
        assertEquals("under the mat", i.document().text)
        assertEquals(listOf(9L), i.readers)
        val doc = MyItem.fromJson(JSONObject(old.toString().replace("\"note\"", "\"doc\"")))
        assertEquals(Sharing.KIND_DOC, doc.kind)
        assertEquals(Sharing.KIND_LINK, MyItem.fromJson(old.put("kind", "link").put("url", "https://x")).kind)
    }

    /** A picture is kept as it is, stored and read back, and goes to the chain as header and data. */
    @Test
    fun aPictureItemIsKeptAndSentAsItIs() {
        val i = MyItem.of("ab", 1, Sharing.KIND_DOC, "cat", fileDocument("image/png", "cat.png", png), "", listOf(9), 1_000, false)
        val back = MyItem.fromJson(i.toJson())
        assertEquals(i, back)
        assertContentEquals(png, back.data())
        assertEquals("""{"kind":"doc","name":"cat.png","title":"cat","type":"image/png","updated":1000}""", canonicalJson(back.content()))
        // As the chain gives it back (the owner reading its own items after a restore).
        val onChain = MyItem.of(Sharing.Item(ByteArray(16), 1, back.content(), back.data()), listOf(9))
        assertEquals(back.copy(id = "00".repeat(16), onChain = true), onChain)
    }

    @Test
    fun aTextItemAndALink() {
        val t = MyItem.of("ab", 1, Sharing.KIND_DOC, "keys", textDocument("under the mat"), "", emptyList(), 0, false)
        assertEquals("under the mat", t.text)
        assertEquals("""{"kind":"doc","title":"keys","type":"text/plain"}""", canonicalJson(t.content()))
        assertContentEquals("under the mat".toByteArray(), t.data())
        val l = MyItem.of("cd", 1, Sharing.KIND_LINK, "film", null, "https://x/f", emptyList(), 0, false)
        assertEquals("""{"kind":"link","title":"film","url":"https://x/f"}""", canonicalJson(l.content()))
        assertEquals(0, l.data().size)
        assertEquals(l, MyItem.fromJson(l.toJson()))
    }

    // shared documents' versions -------------------------------------------------------------------

    @Test
    fun aVersionHoldsTheDocumentOnly() {
        val d = Document(JSONObject().put("type", "image/png").put("name", "a.png").put("kind", "doc").put("title", "x"), png)
        val v = Document.decode(versionContent(d))
        assertEquals("""{"name":"a.png","type":"image/png"}""", canonicalJson(v.header))
        assertContentEquals(png, v.data)
        assertEquals("""{"type":"text/plain"}""", canonicalJson(Document.decode(versionContent(textDocument("hi"))).header))
    }

    /** A version's message keeps the document; its text is the document's text or file name. */
    @Test
    fun aVersionMessageKeepsItsDocument() {
        val content = versionContent(fileDocument("image/png", "a.png", png))
        val (text, doc) = postFields(RoomCrypto.KIND_DOC, content)!!
        assertEquals("a.png", text)
        val m = ChatMessage(1, 7, 1, 9, false, text, 1, MsgState.RECEIVED, kind = RoomCrypto.KIND_DOC, doc = doc)
        val back = ChatMessage.fromJson(m.toJson())
        assertEquals(m, back)
        assertContentEquals(png, back.document!!.data)
        assertEquals("tent" to null, postFields(RoomCrypto.KIND_TEXT, "tent".toByteArray()))
        assertNull(postFields(RoomCrypto.KIND_DOC, "tent".toByteArray()), "not a document")
        assertNull(m.copy(kind = RoomCrypto.KIND_TEXT).document)
    }

    /** Versions kept on the phone from before were text. */
    @Test
    fun aVersionStoredBeforeIsText() {
        val o = ChatMessage(1, 7, 1, 9, false, "tent, stove", 1, MsgState.RECEIVED, kind = RoomCrypto.KIND_DOC).toJson()
        o.remove("doc")
        val m = ChatMessage.fromJson(o)
        assertEquals("tent, stove", m.document!!.text)
        assertTrue(m.document!!.isText)
    }

    private fun entry(seq: Long, author: Long, post: Long, content: ByteArray) =
        RoomEntry(seq, author, post, 10 + seq, "2026-12-11 10:00:00+00", ByteArray(8), Post(1, RoomCrypto.KIND_DOC, 1_000, content), "ok")

    /** From the history: a version that is a document is kept whole; one that is not is unreadable. */
    @Test
    fun versionsFromTheHistory() {
        val pic = versionContent(fileDocument("image/png", "a.png", png))
        val ms = mergeEntries(emptyList(), 7, 1, 5, listOf(entry(1, 9, 77, pic), entry(2, 9, 78, "raw text".toByteArray())), 1, 0)
        assertEquals(listOf(MsgState.RECEIVED, MsgState.UNREADABLE), ms.map { it.state })
        assertContentEquals(png, ms[0].document!!.data)
        assertEquals("not a document", ms[1].error)
        assertEquals(ms[0], latestVersion(ms, "7/1"))
        // This phone's own version, sent: the history completes it and keeps its document.
        val mine = ChatMessage(9, 7, 1, 5, true, "a.png", 1, MsgState.POOLED, post = 41, kind = RoomCrypto.KIND_DOC,
            doc = postFields(RoomCrypto.KIND_DOC, pic)!!.second)
        val done = mergeEntries(listOf(mine), 7, 1, 5, listOf(entry(3, 5, 41, pic)), 10, 0).single()
        assertEquals(MsgState.SENT, done.state)
        assertEquals(mine.doc, done.doc)
    }

    @Test
    fun versionsFromThePool() {
        val ok = PooledPost("t1", 9, 77, ByteArray(8), Post(1, RoomCrypto.KIND_DOC, 1, versionContent(textDocument("tent"))))
        val bad = PooledPost("t2", 9, 78, ByteArray(8), Post(1, RoomCrypto.KIND_DOC, 1, "tent".toByteArray()))
        val ms = mergePooledPosts(emptyList(), 7, 1, 5, listOf(ok, bad), 1)
        assertEquals(listOf("tent"), ms.map { it.text })
        assertEquals("tent", ms.single().document!!.text)
    }

    // pictures ------------------------------------------------------------------------------------

    /** A picture is made smaller in quality, then in size, until it fits: at most 800 pixels. */
    @Test
    fun aPictureIsShrunkUntilItFits() {
        val tried = mutableListOf<Triple<Int, Int, Int>>()
        // A fake encoder: 800 × 600 takes 96,000 bytes at quality 80, less at lower quality.
        val encode = { w: Int, h: Int, q: Int -> tried += Triple(w, h, q); ByteArray(w * h * q / 400) }
        val b = fitPicture(4000, 3000, 30_000, encode = encode)!!
        assertTrue(b.size <= 30_000)
        assertEquals(listOf(Triple(800, 600, 80), Triple(800, 600, 65), Triple(800, 600, 50)), tried.take(3),
            "first at 800 pixels, at lower quality")
        assertEquals(Triple(512, 384, 50), tried.last(), "then smaller")
        // A small one is not made larger; one that cannot fit gives nothing.
        tried.clear()
        fitPicture(200, 100, 30_000, encode = encode)!!
        assertEquals(Triple(200, 100, 80), tried.single())
        assertNull(fitPicture(4000, 3000, 10, encode = encode))
        assertNull(fitPicture(0, 0, 30_000, encode = encode))
    }

    @Test
    fun namesAndLimits() {
        assertEquals("cat.webp", renamed("cat.jpg", "webp"))
        assertEquals("cat.webp", renamed("cat", "webp"))
        assertEquals("picture.webp", renamed(".jpg", "webp"))
        assertTrue(MAX_ITEM_FILE < Sharing.MAX_DOCUMENT && MAX_VERSION_FILE < RoomCrypto.MAX_CONTENT)
        assertTrue("link" in tooBig("film.mp4", 5_000_000, MAX_ITEM_FILE))
        assertTrue("larger" in tooBig("film.mp4", null, MAX_ITEM_FILE))
    }
}
