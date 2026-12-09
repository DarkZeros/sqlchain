package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** A transaction that ran and failed: {"status": "error"}. The fee was still paid. */
class TxFailed(val result: JSONObject) : Exception(result.optString("error", "transaction failed"))

/** How long [Wallet.waitFor] waits for a block by default. A node keeps a pooled exec or
 *  transfer until a block includes it or it becomes invalid ("dropped"), and blocks can be
 *  minutes apart: a shorter wait reported writes as failed that a block included later. */
const val WAIT_FOR_BLOCK_MS = 30 * 60_000L

/** The rows of an `ok` result (a query, or an exec sent with wait = true); throws [TxFailed]
 *  for an `error` result. */
fun JSONObject.rows(): List<JSONArray> {
    if (optString("status") != "ok") throw TxFailed(this)
    val rows = optJSONObject("result")?.optJSONArray("rows") ?: return emptyList()
    return List(rows.length()) { rows.getJSONArray(it) }
}

/**
 * Builds, signs and sends transactions for one key, as sqlchaind/client.py does:
 * fees from the chain config, the next nonce from the node, queries paid to the serving node.
 *
 * A query is answered at once. An exec or transfer is checked, dry-run and pooled by the node
 * ({"status": "pending", "tx_hash", "dry_run"}) and takes effect when a block includes it, on
 * whichever node built that block: [waitFor] polls the node until then.
 */
class Wallet(val api: Api, val key: Key) {
    private var status: JSONObject? = null
    private var nextNonce = 0L
    private val random = SecureRandom()

    fun status(refresh: Boolean = true): JSONObject {
        if (refresh || status == null) status = api.status()
        return status!!
    }

    val chainId: ByteArray get() = status(refresh = false).getString("chain_id").hexToBytes()
    val config: JSONObject get() = status(refresh = false).getJSONObject("config")

    /** This key's ledger row, or null until someone sends it credits. */
    fun account(): JSONObject? = api.account(key.pub.toHex())

    fun minFee(kind: TxKind, payload: String = ""): Long =
        config.getLong("min_fee_${kind.wire}") + payload.toByteArray(Charsets.UTF_8).size * config.getLong("fee_per_byte")

    /** A query is served by (and paid to) the node this wallet talks to, on its state. */
    fun build(kind: TxKind, payload: String = "", toPub: ByteArray = ZERO_PUB, amount: Long = 0): Tx {
        val acc = account() ?: throw ApiException(404, "SQ003", "this key has no account yet: someone has to send it credits")
        var refHeight = 0L
        var feeTo = ZERO_PUB
        val nonce: Long
        if (kind == TxKind.QUERY) {
            val st = status()
            refHeight = st.getLong("open_height")
            feeTo = st.optString("node_pub", "").takeIf { isHex(it, 33) }?.hexToBytes()
                ?: throw ApiException(503, "SQ008", "this node has no node_pub: it serves no queries")
            nonce = random.nextLong() ushr 8                       // any unused value
        } else {
            nonce = maxOf(acc.getLong("next_nonce"), nextNonce)
        }
        return Tx(kind, acc.getLong("id"), nonce, minFee(kind, payload), payload, refHeight, feeTo, toPub, amount)
            .signed(key, chainId)
    }

    /** Send [tx]. With [wait], an exec or transfer returns once a block includes it:
     *  {"status", "error", "height", "seq", "tx_hash", "result"}, where "result" is the dry run's
     *  (the rows as the node computed them when it was sent). */
    fun send(tx: Tx, wait: Boolean = false, timeoutMs: Long = WAIT_FOR_BLOCK_MS): JSONObject {
        val r = api.submit(tx)
        if (tx.kind == TxKind.QUERY) return r
        nextNonce = maxOf(nextNonce, tx.nonce + 1)
        if (!wait) return r
        val e = waitFor(r.getString("tx_hash"), timeoutMs)
        val out = JSONObject()
        for (k in listOf("status", "error", "height", "seq", "tx_hash")) if (e.has(k)) out.put(k, e.get(k))
        val dry = r.optJSONObject("dry_run")
        if (e.optString("status") == "ok" && dry != null && dry.has("result")) out.put("result", dry.get("result"))
        return out
    }

    /** The log entry of transaction [txHash] once a block includes it. Throws [ApiException] with
     *  code "dropped" if the node no longer has it (it timed out where a block was built, or
     *  became invalid), or "timeout". Blocking: call it off the main thread. */
    fun waitFor(txHash: String, timeoutMs: Long = WAIT_FOR_BLOCK_MS, pollMs: Long = 1_000): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val st = try {
                api.txStatus(txHash)
            } catch (e: ApiException) {
                if (e.code == "not_found") throw ApiException(410, "dropped", "the transaction was not included in a block")
                throw e
            }
            if (st.optString("in") == "block") return st.getJSONObject("entry")
            if (System.currentTimeMillis() > deadline) {
                throw ApiException(504, "timeout", "the transaction is not in a block after ${timeoutMs / 1000} s")
            }
            Thread.sleep(pollMs)
        }
    }

    fun exec(sql: String, wait: Boolean = false): JSONObject = send(build(TxKind.EXEC, sql), wait)

    /** A paid read-only query, served by (and paid to) the node this wallet talks to. */
    fun query(sql: String): JSONObject = send(build(TxKind.QUERY, sql))

    fun transfer(toPub: ByteArray, amount: Long, wait: Boolean = false): JSONObject =
        send(build(TxKind.TRANSFER, toPub = toPub, amount = amount), wait)
}
