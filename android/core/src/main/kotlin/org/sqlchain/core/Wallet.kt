package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** A transaction that ran and failed: {"status": "error"}. The fee was still paid. */
class TxFailed(val result: JSONObject) : Exception(result.optString("error", "transaction failed"))

/** The rows of an `ok` result; throws [TxFailed] for an `error` result. */
fun JSONObject.rows(): List<JSONArray> {
    if (optString("status") != "ok") throw TxFailed(this)
    val rows = optJSONObject("result")?.optJSONArray("rows") ?: return emptyList()
    return List(rows.length()) { rows.getJSONArray(it) }
}

/**
 * Builds, signs and sends transactions for one key, as sqlchaind/client.py does:
 * fees from the chain config, the next nonce from the node, queries paid to the serving node.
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

    /** For a query, [fresh] = true asks the producer to serve it (a follower forwards it), on the
     *  latest state; otherwise the node this wallet talks to serves it, on its own state, which on
     *  a follower is up to a block behind. */
    fun build(kind: TxKind, payload: String = "", toPub: ByteArray = ZERO_PUB, amount: Long = 0, fresh: Boolean = false): Tx {
        val acc = account() ?: throw ApiException(404, "SQ003", "this key has no account yet: someone has to send it credits")
        var refHeight = 0L
        var feeTo = ZERO_PUB
        val nonce: Long
        if (kind == TxKind.QUERY) {
            val st = status()
            refHeight = st.getLong("open_height")
            if (!fresh) st.optString("node_pub", "").takeIf { isHex(it, 33) }?.let { feeTo = it.hexToBytes() }
            nonce = random.nextLong() ushr 8                       // any unused value
        } else {
            nonce = maxOf(acc.getLong("next_nonce"), nextNonce)
        }
        return Tx(kind, acc.getLong("id"), nonce, minFee(kind, payload), payload, refHeight, feeTo, toPub, amount)
            .signed(key, chainId)
    }

    fun send(tx: Tx): JSONObject {
        val r = api.submit(tx)
        if (tx.kind != TxKind.QUERY) nextNonce = maxOf(nextNonce, tx.nonce + 1)
        return r
    }

    fun exec(sql: String): JSONObject = send(build(TxKind.EXEC, sql))

    /** A paid read-only query, served by (and paid to) the node this wallet talks to, or by the
     *  producer if [fresh] (see [build]). */
    fun query(sql: String, fresh: Boolean = false): JSONObject = send(build(TxKind.QUERY, sql, fresh = fresh))

    fun transfer(toPub: ByteArray, amount: Long): JSONObject = send(build(TxKind.TRANSFER, toPub = toPub, amount = amount))
}
