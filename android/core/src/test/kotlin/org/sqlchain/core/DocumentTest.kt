package org.sqlchain.core

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Documents (docs/MESSAGING.md §5): as sqlchaind/document.py writes and reads them. */
class DocumentTest {
    @Test
    fun aDocumentIsItsHeaderThenItsData() {
        val data = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0)
        val doc = Document.encode(JSONObject().put("type", "image/png").put("name", "ü.png"), data)
        val header = """{"name":"ü.png","type":"image/png"}""".toByteArray()
        assertContentEquals(byteArrayOf(0, header.size.toByte()) + header + data, doc)
        val d = Document.decode(doc)
        assertEquals("image/png", d.type)
        assertEquals("ü.png", d.name)
        assertTrue(d.isImage)
        assertContentEquals(data, d.data)          // its zeros are data, not padding
    }

    @Test
    fun aNoteIsADocumentOfText() {
        val d = Document.decode(Document.text("under the mat", JSONObject().put("kind", "doc")))
        assertTrue(d.isText)
        assertEquals("under the mat", d.text)
        assertEquals("""{"kind":"doc","type":"text/plain"}""", canonicalJson(d.header))
        assertEquals("", Document.decode(Document.text("")).text)
    }

    @Test
    fun whatIsNotADocumentIsRefused() {
        for (bad in listOf("", "00", "0005" + "{}".toByteArray().toHex(), "0002" + "[]".toByteArray().toHex(),
                "0002" + "{x".toByteArray().toHex(), "0002fffe")) {
            assertFailsWith<CryptoException>(bad) { Document.decode(bad.hexToBytes()) }
        }
    }
}
