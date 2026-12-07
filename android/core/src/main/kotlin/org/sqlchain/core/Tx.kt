package org.sqlchain.core

import org.json.JSONObject

enum class TxKind(val code: Int, val wire: String) {
    EXEC(1, "exec"), QUERY(2, "query"), TRANSFER(3, "transfer");

    companion object {
        fun of(wire: String) = entries.first { it.wire == wire }
    }
}

val ZERO_PUB = ByteArray(33)

/**
 * A transaction, encoded as sqlchain.tx_message() (db/20_core.sql) and sqlchaind/tx.py do:
 *
 *     "SQLCHAIN/tx/v1" || chain_id (32) || kind (1) || acc_id || nonce || fee || ref_height
 *     || fee_to (33) || to_pub (33) || amount || sha256(payload as UTF-8)       (integers: 8 bytes)
 */
class Tx(
    val kind: TxKind,
    val accId: Long,
    val nonce: Long,
    val fee: Long,
    val payload: String = "",
    val refHeight: Long = 0,
    val feeTo: ByteArray = ZERO_PUB,
    val toPub: ByteArray = ZERO_PUB,
    val amount: Long = 0,
    val signature: ByteArray? = null,
) {
    init {
        require(feeTo.size == 33 && toPub.size == 33) { "fee_to and to_pub must be 33 bytes" }
    }

    fun message(chainId: ByteArray): ByteArray {
        require(chainId.size == 32) { "chain_id must be 32 bytes" }
        return MAGIC + chainId + byteArrayOf(kind.code.toByte()) + i64(accId) + i64(nonce) + i64(fee) +
            i64(refHeight) + feeTo + toPub + i64(amount) + sha256(payload.toByteArray(Charsets.UTF_8))
    }

    fun txHash(chainId: ByteArray): ByteArray = sha256(message(chainId))

    fun signed(key: Key, chainId: ByteArray) =
        Tx(kind, accId, nonce, fee, payload, refHeight, feeTo, toPub, amount, key.sign(message(chainId)))

    /** The body of POST /tx. */
    fun toJson(): JSONObject = JSONObject().apply {
        put("kind", kind.wire)
        put("acc_id", accId)
        put("nonce", nonce)
        put("fee", fee)
        put("ref_height", refHeight)
        put("payload", payload)
        if (!feeTo.contentEquals(ZERO_PUB)) put("fee_to", feeTo.toHex())
        if (!toPub.contentEquals(ZERO_PUB)) put("to_pub", toPub.toHex())
        if (amount != 0L) put("amount", amount)
        signature?.let { put("signature", it.toHex()) }
    }

    companion object {
        private val MAGIC = "SQLCHAIN/tx/v1".toByteArray(Charsets.US_ASCII)

        fun fromJson(o: JSONObject) = Tx(
            kind = TxKind.of(o.getString("kind")), accId = o.getLong("acc_id"), nonce = o.getLong("nonce"),
            fee = o.getLong("fee"), payload = o.optString("payload", ""), refHeight = o.optLong("ref_height", 0),
            feeTo = o.optString("fee_to", "").let { if (it.isEmpty()) ZERO_PUB else it.hexToBytes() },
            toPub = o.optString("to_pub", "").let { if (it.isEmpty()) ZERO_PUB else it.hexToBytes() },
            amount = o.optLong("amount", 0),
            signature = o.optString("signature", "").let { if (it.isEmpty()) null else it.hexToBytes() },
        )
    }
}
