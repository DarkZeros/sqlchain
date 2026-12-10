package org.sqlchain.core

import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection

/** One event of GET /events: "hello" {height, pow_hash, ping} first, then "pool" {tx_hash, kind,
 *  acc_id, nonce} and "block" {height, pow_hash} (README.md, "API"). */
data class NodeEvent(val event: String, val data: JSONObject)

/** Server-Sent Events, a line at a time: [line] returns an event when a blank line ends one.
 *  Comment lines (the node's pings) and fields other than event and data are skipped. */
class SseParser {
    private var event: String? = null
    private val data = StringBuilder()
    private var hasData = false

    fun line(raw: String): NodeEvent? {
        val line = raw.removeSuffix("\r")
        if (line.isEmpty()) {
            val out = if (event != null || hasData) {
                NodeEvent(event ?: "message", if (hasData) JSONObject(data.toString()) else JSONObject())
            } else null
            event = null
            data.setLength(0)
            hasData = false
            return out
        }
        if (line.startsWith(":")) return null
        val name = line.substringBefore(':')
        val value = line.substringAfter(':', "").removePrefix(" ")
        when (name) {
            "event" -> event = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
        }
        return null
    }
}

/** An open GET /events ([Api.events]). [next] blocks until the next event, and returns null
 *  once the stream has ended or was [close]d; [close] may be called from any thread. A lost
 *  connection, or an event whose data is not JSON, throws [ApiException]. */
class EventStream internal constructor(
    private val conn: HttpURLConnection,
    private val reader: BufferedReader,
    private val url: String,
) : Closeable {
    private val parser = SseParser()
    @Volatile private var closed = false

    fun next(): NodeEvent? {
        try {
            while (!closed) {
                val line = reader.readLine() ?: return null
                parser.line(line)?.let { return it }
            }
            return null
        } catch (e: IOException) {
            if (closed) return null
            throw ApiException(0, "network", "lost $url: ${e.message}")
        } catch (e: JSONException) {
            throw ApiException(0, "http", "malformed event from $url: ${e.message}")
        }
    }

    override fun close() {
        closed = true
        conn.disconnect()
        runCatching { reader.close() }
    }
}
