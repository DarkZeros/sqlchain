package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** An error from the node ({"error": {"code", "message"}}), or "http"/"network" for other failures. */
class ApiException(val status: Int, val code: String, override val message: String) :
    Exception("$code: $message" + if (status > 0) " (HTTP $status)" else "")

/** The node's HTTP API (README.md, "API"). Blocking: call it off the main thread. */
class Api(baseUrl: String, private val timeoutMs: Int = 15_000) {
    val url: String = baseUrl.trim().trimEnd('/')

    fun status(): JSONObject = get("/status") as JSONObject

    /** An account by id or hex public key, or null if there is none. */
    fun account(ref: String): JSONObject? = try {
        get("/account/$ref") as JSONObject
    } catch (e: ApiException) {
        if (e.code == "SQ003") null else throw e
    }

    /** Log entries from [fromSeq] on, oldest first. */
    fun log(fromSeq: Long, limit: Int = 500, kind: String? = null, accId: Long? = null): JSONArray =
        get("/log", mapOf("from_seq" to fromSeq, "limit" to limit, "kind" to kind, "acc_id" to accId)) as JSONArray

    /** Send a signed transaction. A query's result has "status" ok or error; an exec or transfer
     *  is pooled: {"status": "pending", "tx_hash", "accepted", "dry_run"} (see [Wallet.waitFor]). */
    fun submit(tx: Tx): JSONObject = post("/tx", tx.toJson()) as JSONObject

    fun txStatus(txHash: String): JSONObject = get("/tx/$txHash") as JSONObject

    /** The node's pool, oldest first, filtered by [kind] and by text the payload [contains]. Each
     *  entry has its signed transaction ("tx"), the sender's key ("pub") and "ready": whether a
     *  block built now would take it. */
    fun mempool(kind: String? = null, contains: String? = null, limit: Int = 100): JSONArray =
        get("/mempool", mapOf("full" to true, "kind" to kind, "contains" to contains, "limit" to limit)) as JSONArray

    /** What changes on the node, as it happens: GET /events. "pool" events for pooled
     *  transactions of [kind] whose payload has any of [contains] (at most 64), "rows" events for
     *  blocks that wrote to any of [tables] ("schema_<id>.<table>", at most 256; a stream with only
     *  tables gets no pool events), and "block" events. Throws [ApiException] if the node refuses
     *  (404 on nodes older than it, 400 for bad filters, 503 "busy"). The node pings every [pingS]
     *  seconds (its default, 15, if null; older nodes always use theirs). Nothing, not even a ping,
     *  for [readTimeoutMs] ends the stream with a "network" error. */
    fun events(
        kind: String? = null, contains: List<String> = emptyList(), pingS: Int? = null,
        readTimeoutMs: Int = maxOf(45_000, 3_000 * (pingS ?: 15)), tables: List<String> = emptyList(),
    ): EventStream {
        val q = (listOf(query(mapOf("kind" to kind, "ping" to pingS,
            "tables" to tables.takeIf { it.isNotEmpty() }?.joinToString(","))))
            + contains.map { "contains=" + URLEncoder.encode(it, "UTF-8") }).filter { it.isNotEmpty() }.joinToString("&")
        val conn = connection("GET", if (q.isEmpty()) "/events" else "/events?$q")
        try {
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Accept", "text/event-stream")
            val code = conn.responseCode
            if (code >= 400) throw failure(code, conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "")
            return EventStream(conn, conn.inputStream.bufferedReader(Charsets.UTF_8), url)
        } catch (e: IOException) {
            conn.disconnect()
            throw ApiException(0, "network", "cannot reach $url: ${e.message}")
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }

    /** Free read-only SQL, if the node allows it ("free_reads" in /status). */
    fun read(sql: String): JSONObject = post("/read", JSONObject().put("sql", sql)) as JSONObject

    /** Ask the node's faucet for credits for [pubHex] (it creates the account):
     *  {"status": "pending", "tx_hash", "amount"}. Errors: no_faucet (404), rate_limited (429),
     *  faucet_empty (503). */
    fun faucet(pubHex: String): JSONObject = post("/faucet", JSONObject().put("pub", pubHex)) as JSONObject

    /** The nodes this node knows and has verified: [{"url", "node_pub", "height", …}]. */
    fun nodes(limit: Int = 32): JSONArray = get("/p2p/nodes", mapOf("limit" to limit)) as JSONArray

    fun get(path: String, params: Map<String, Any?> = emptyMap()): Any {
        val q = query(params)
        return request("GET", if (q.isEmpty()) path else "$path?$q", null)
    }

    fun post(path: String, body: JSONObject): Any = request("POST", path, body.toString())

    private fun query(params: Map<String, Any?>): String = params.filterValues { it != null }
        .map { (k, v) -> "$k=" + URLEncoder.encode(v.toString(), "UTF-8") }.joinToString("&")

    private fun connection(method: String, path: String): HttpURLConnection {
        val conn = try {
            (URL(url + path).openConnection() as HttpURLConnection)
        } catch (e: Exception) {
            throw ApiException(0, "network", "bad node URL $url: ${e.message}")
        }
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        return conn
    }

    private fun failure(code: Int, text: String): ApiException {
        val err = (runCatching { JSONTokener(text).nextValue() }.getOrNull() as? JSONObject)?.optJSONObject("error")
        return if (err != null) ApiException(code, err.optString("code", "?"), err.optString("message"))
        else ApiException(code, "http", text.take(200))
    }

    private fun request(method: String, path: String, body: String?): Any {
        val conn = connection(method, path)
        try {
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code >= 400) throw failure(code, text)
            return runCatching { JSONTokener(text).nextValue() }.getOrNull()
                ?: throw ApiException(code, "http", "not JSON: ${text.take(200)}")
        } catch (e: IOException) {
            throw ApiException(0, "network", "cannot reach $url: ${e.message}")
        } finally {
            conn.disconnect()
        }
    }
}
