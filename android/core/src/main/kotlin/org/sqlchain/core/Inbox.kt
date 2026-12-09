package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject

/** One row of the inbox, decrypted if it could be. */
class Received(
    val id: Long,
    val senderAcc: Long,
    val senderPub: ByteArray?,
    val height: Long,
    val sentAt: String,
    val message: Message?,
    /** Why [message] is null, or why it must not be shown as coming from [senderAcc]. */
    val problem: String?,
) {
    val ok: Boolean get() = message != null && problem == null
}

class InboxInfo(val version: Int, val open: Boolean, val maxBodyBytes: Int)

/**
 * The messaging kit (apps/messaging/inbox.sql, docs/MESSAGING.md §1), for one wallet: the SQL is
 * the same as sqlchaind/messaging.py sends.
 */
class Inbox(val wallet: Wallet) {

    /** Does account [accId] have an inbox, and may others write to it? Null if it has none.
     *  A free read when the node allows them, otherwise a paid query. */
    fun info(accId: Long): InboxInfo? {
        val sql = "SELECT * FROM schema_$accId.inbox_info()"
        val rows: List<JSONArray> = try {
            if (wallet.status(refresh = false).optBoolean("free_reads")) {
                val r = wallet.api.read(sql)
                val a = r.getJSONArray("rows")
                List(a.length()) { a.getJSONArray(it) }
            } else {
                wallet.query(sql).rows()
            }
        } catch (e: Exception) {
            val msg = (e as? TxFailed)?.message ?: (e as? ApiException)?.message ?: throw e
            if ("does not exist" in msg || "permission denied for schema" in msg) return null
            throw e
        }
        val r = rows.firstOrNull() ?: return null
        return InboxInfo(r.getInt(0), r.getBoolean(1), r.getInt(2))
    }

    /** Create this account's inbox (once). With [wait], returns when a block includes it;
     *  otherwise the node's answer (as for every write here, see [Wallet.send]). */
    fun install(wait: Boolean = true): JSONObject = wallet.exec(INSTALL_SQL, wait).also { if (wait) it.rows() }

    /** Encrypt [text] to [toPub] and deliver it to account [toAcc]'s inbox. Returns the node's
     *  answer: {"status": "pending", "tx_hash", "dry_run"}, or with [wait] the result once a block
     *  includes it (see [Wallet.send]). */
    fun send(toAcc: Long, toPub: ByteArray, text: String, sentMs: Long = System.currentTimeMillis(),
             wait: Boolean = false): JSONObject =
        wallet.exec(sendSql(toAcc, MessageV1.sealText(wallet.key, toPub, text, sentMs)), wait)

    /** Messages with id > [afterId], decrypted and checked (docs/MESSAGING.md §2, "Receiving"). */
    fun fetch(afterId: Long, limit: Int = 100): List<Received> =
        wallet.query(fetchSql(afterId, limit)).rows().map { r ->
            val senderPub = if (r.isNull(2)) null else r.getString(2).hexToBytes()
            var msg: Message? = null
            var problem: String? = null
            try {
                msg = MessageV1.open(wallet.key, r.getString(5).hexToBytes())
                if (senderPub == null || !msg.senderPub.contentEquals(senderPub)) {
                    problem = "written by another account than the one that sent it"
                }
            } catch (e: MessageException) {
                problem = e.message
            }
            Received(r.getLong(0), r.getLong(1), senderPub, r.getLong(3), r.getString(4), msg, problem)
        }

    /** Delete messages up to [upToId] (stops their rent). With [wait], returns when a block
     *  includes it; otherwise the node's answer (see [Wallet.send]). */
    fun delete(upToId: Long, wait: Boolean = true): JSONObject =
        wallet.exec("DELETE FROM inbox WHERE id <= $upToId", wait).also { if (wait) it.rows() }

    fun setOpen(open: Boolean, wait: Boolean = true): JSONObject =
        wallet.exec("UPDATE inbox_config SET open = $open", wait).also { if (wait) it.rows() }

    /** Allow (true) or block (false) account [accId]; null removes it from the list. */
    fun setContact(accId: Long, allowed: Boolean?, wait: Boolean = true): JSONObject = wallet.exec(
        if (allowed == null) "DELETE FROM contacts WHERE acc_id = $accId"
        else "INSERT INTO contacts VALUES ($accId, $allowed) ON CONFLICT (acc_id) DO UPDATE SET allowed = $allowed",
        wait,
    ).also { if (wait) it.rows() }

    /**
     * A free hint that new messages may be waiting: successful log entries from [fromSeq] on that
     * call this account's send(). Returns (found, next fromSeq). Messages sent through another
     * account's function are not seen here, so fetch now and then anyway.
     */
    fun hint(myAccId: Long, fromSeq: Long): Pair<Boolean, Long> {
        val entries = wallet.api.log(fromSeq, limit = 1000, kind = "exec")
        var next = fromSeq
        var found = false
        val needle = "schema_$myAccId.send("
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            next = maxOf(next, e.getLong("seq") + 1)
            if (e.optString("status") == "ok" && needle in e.optString("payload")) found = true
        }
        return found to next
    }

    companion object {
        val INSTALL_SQL: String by lazy {
            (Inbox::class.java.getResourceAsStream("inbox.sql") ?: error("inbox.sql is missing from the resources"))
                .bufferedReader().use { it.readText() }
        }

        fun sendSql(toAcc: Long, body: ByteArray) = "SELECT schema_$toAcc.send('\\x${body.toHex()}'::bytea)"

        fun fetchSql(afterId: Long, limit: Int) =
            "SELECT i.id, i.sender, l.pub, i.height, i.sent_at, i.body FROM inbox i " +
                "LEFT JOIN sqlchain.ledger l ON l.id = i.sender " +
                "WHERE i.id > $afterId ORDER BY i.id LIMIT $limit"
    }
}
