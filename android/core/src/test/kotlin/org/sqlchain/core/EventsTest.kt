package org.sqlchain.core

import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class EventsTest {
    private fun parse(vararg lines: String): List<Pair<String, String>> {
        val p = SseParser()
        return lines.mapNotNull { p.line(it) }.map { it.event to it.data.toString() }
    }

    @Test
    fun eventsEndAtABlankLine() {
        assertEquals(
            listOf("hello" to """{"height":3}""", "pool" to """{"a":1}""", "message" to "{}"),
            parse("event: hello", """data: {"height":3}""", "", ": ping", "", "event: pool\r", """data: {"a":""",
                "data: 1}", "id: 7", "retry: 5", "", "data: {}", "", "event: cut"),
        )
    }

    @Test
    fun pingsAloneAreNoEvents() {
        assertEquals(emptyList(), parse(": ping", "", ": ping", "", ""))
    }

    private fun stream(text: String) = EventStream(
        URL("http://127.0.0.1:9/events").openConnection() as HttpURLConnection, text.reader().buffered(), "test")

    /** The app's listener treats this as a lost connection: it must not escape as a crash. */
    @Test
    fun malformedDataIsAnApiError() {
        val s = stream("event: hello\ndata: {}\n\nevent: pool\ndata: {not json\n\n")
        assertEquals("hello", s.next()?.event)
        assertEquals("http", assertFailsWith<ApiException> { s.next() }.code)
    }

    @Test
    fun aClosedStreamEnds() {
        val s = stream("event: hello\ndata: {}\n\nevent: block\ndata: {\"height\":2}\n\n")
        assertEquals("hello", s.next()?.event)
        s.close()
        assertNull(s.next())
        assertNull(stream("event: hello\ndata: {}\n\n").apply { next() }.next(), "the node ended it")
    }
}
