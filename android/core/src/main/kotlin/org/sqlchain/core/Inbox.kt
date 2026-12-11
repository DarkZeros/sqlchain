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
    /** sha256 of the body (hex): the same message seen earlier in the pool has it ([Pooled]). */
    val bodyHash: String? = null,
) {
    val ok: Boolean get() = message != null && problem == null
}

/**
 * A message to this account that waits in the node's pool for its block (docs/MESSAGING.md §3):
 * signed by the key of account [senderAcc], and written by that key. A block may still leave it
 * out, or the inbox refuse it there: [txHash] tells which ([Api.txStatus]).
 */
class Pooled(val txHash: String, val senderAcc: Long, val senderPub: ByteArray, val body: ByteArray, val message: Message) {
    val bodyHash: String get() = sha256(body).toHex()
}

/** inbox_info(): the kit's [version] ("1.1"), whether everyone may write, and the body size limit. */
class InboxInfo(val version: String, val open: Boolean, val maxBodyBytes: Int)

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
            wallet.readOnly(sql)
        } catch (e: Exception) {
            val msg = (e as? TxFailed)?.message ?: (e as? ApiException)?.message ?: throw e
            if ("does not exist" in msg || "permission denied for schema" in msg) return null
            throw e
        }
        val r = rows.firstOrNull() ?: return null
        return InboxInfo(r.get(0).toString(), r.getBoolean(1), r.getInt(2))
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

    /** Tell account [toAcc] that it was added to room ([owner], [room]), a document if [doc]: an
     *  invitation request. */
    fun invite(toAcc: Long, toPub: ByteArray, owner: Long, room: Long, note: String = "",
               sentMs: Long = System.currentTimeMillis(), wait: Boolean = false, doc: Boolean = false): JSONObject =
        wallet.exec(sendSql(toAcc, MessageV1.seal(wallet.key, toPub, MessageV1.inviteContent(owner, room, note), sentMs,
            if (doc) MessageV1.KIND_INVITE_DOC else MessageV1.KIND_INVITE)), wait)

    /** Messages with id > [afterId], decrypted and checked (docs/MESSAGING.md §2, "Receiving"). */
    fun fetch(afterId: Long, limit: Int = 100): List<Received> =
        wallet.query(fetchSql(afterId, limit)).rows().map { r ->
            val senderPub = if (r.isNull(2)) null else r.getString(2).hexToBytes()
            val body = r.getString(5).hexToBytes()
            var msg: Message? = null
            var problem: String? = null
            try {
                msg = MessageV1.open(wallet.key, body)
                if (senderPub == null || !msg.senderPub.contentEquals(senderPub)) {
                    problem = "written by another account than the one that sent it"
                }
            } catch (e: MessageException) {
                problem = e.message
            }
            Received(r.getLong(0), r.getLong(1), senderPub, r.getLong(3), r.getString(4), msg, problem, sha256(body).toHex())
        }

    /** Messages to this account (number [myAccId]) still in the node's pool: shown before their
     *  block, which then puts them in the inbox. A free read of the pool. */
    fun pooled(myAccId: Long): List<Pooled> =
        pooledFrom(wallet.api.mempool(kind = "exec", contains = sendCall(myAccId), limit = 500),
            wallet.key, myAccId, wallet.chainId)

    /** The node's events for this account: each transaction that may be a message to it, as it
     *  comes into the pool, and every new block ([Api.events]). Read [pooled] or the inbox when
     *  told. [pingS]: as [Api.events]. */
    fun events(myAccId: Long, pingS: Int? = null): EventStream =
        wallet.api.events(kind = "exec", contains = listOf(sendCall(myAccId)), pingS = pingS)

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
        val needle = sendCall(myAccId)
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            next = maxOf(next, e.getLong("seq") + 1)
            if (e.optString("status") == "ok" && needle in e.optString("payload")) found = true
        }
        return found to next
    }

    companion object {
        val INSTALL_SQL: String get() = Kit.INBOX.sql

        fun sendSql(toAcc: Long, body: ByteArray) = "SELECT schema_$toAcc.send('\\x${body.toHex()}'::bytea)"

        private val SEND_SQL = Regex("""SELECT schema_([1-9][0-9]{0,18})\.send\('\\x((?:[0-9a-f]{2})+)'::bytea\)""")

        /** (recipient account, body) of a payload exactly as [sendSql] writes it, else null: only
         *  such a transaction is sure to do nothing but deliver that body. */
        fun parseSend(payload: String): Pair<Long, ByteArray>? {
            val m = SEND_SQL.matchEntire(payload) ?: return null
            val acc = m.groupValues[1].toLongOrNull() ?: return null
            return acc to m.groupValues[2].hexToBytes()
        }

        /** What a payload that sends to [accId]'s inbox has in it (the pool and log filters). */
        fun sendCall(accId: Long): String = "schema_$accId.send("

        /**
         * The messages to account [myAccId] (key [key]) among pool entries (GET /mempool?full=true),
         * as sqlchaind/messaging.py's pooled_messages() keeps them: those a block would take now
         * ("ready"), whose payload is exactly [sendSql]'s, whose transaction is signed by the
         * sender's key ("pub") and hashes to its "tx_hash", and whose content that key wrote
         * (check 3 of MESSAGING.md §2). The node is not trusted for these: it cannot make up a
         * message. The others come with their block, through the inbox.
         */

        fun pooledFrom(entries: JSONArray, key: Key, myAccId: Long, chainId: ByteArray): List<Pooled> {
            val out = mutableListOf<Pooled>()
            for (i in 0 until entries.length()) {
                val e = entries.optJSONObject(i) ?: continue
                if (e.optString("kind") != "exec" || !e.optBoolean("ready")) continue
                runCatching { pooledEntry(e, key, myAccId, chainId) }.getOrNull()?.let { out.add(it) }
            }
            return out
        }

        private fun pooledEntry(e: JSONObject, key: Key, myAccId: Long, chainId: ByteArray): Pooled? {
            val tx = Tx.fromJson(e.getJSONObject("tx"))
            val pub = e.getString("pub").hexToBytes()
            val (to, body) = parseSend(tx.payload) ?: return null
            val msg = tx.message(chainId)
            val sig = tx.signature ?: return null
            if (to != myAccId || tx.kind != TxKind.EXEC || tx.accId != e.getLong("acc_id")) return null
            if (sha256(msg).toHex() != e.getString("tx_hash") || !verify(pub, msg, sig)) return null
            val m = MessageV1.open(key, body)
            if (!m.senderPub.contentEquals(pub)) return null
            return Pooled(e.getString("tx_hash"), tx.accId, pub, body, m)
        }

        fun fetchSql(afterId: Long, limit: Int) =
            "SELECT i.id, i.sender, l.pub, i.height, i.sent_at, i.body FROM inbox i " +
                "LEFT JOIN sqlchain.ledger l ON l.id = i.sender " +
                "WHERE i.id > $afterId ORDER BY i.id LIMIT $limit"
    }
}
