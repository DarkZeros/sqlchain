package org.sqlchain.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The messaging kits (apps/messaging/, docs/MESSAGING.md): an account installs only those it
 * uses, each once, as an `exec` transaction. [table] is the table that tells it is installed.
 */
enum class Kit(val file: String, val table: String) {
    /** Requests: contact requests and room invitations (§1). */
    INBOX("inbox", "inbox"),
    /** The messages this account writes, in any room (§3). */
    POSTS("posts", "posts"),
    /** The chats and shared documents this account creates (§3, §5). */
    ROOMS("rooms", "rooms"),
    /** Its profile, public and for chosen contacts (§4). */
    PROFILE("profile", "profile"),
    /** Its notes, documents and links, shared read-only (§5). */
    DATA("data", "items");

    /** The `exec` payload that installs it: the kit's file, packaged with this library. */
    val sql: String by lazy {
        // By absolute path: in a minified app (R8) this class may have another name and package.
        (Kit::class.java.getResourceAsStream("/org/sqlchain/core/$file.sql") ?: error("$file.sql is missing from the resources"))
            .bufferedReader().use { it.readText() }
    }

    companion object {
        /** Read-only SQL (free read or query): the kit tables account [acc] has. */
        fun installedSql(acc: Long): String =
            "SELECT tablename FROM pg_catalog.pg_tables WHERE schemaname = 'schema_$acc' AND tablename IN (" +
                entries.joinToString(", ") { "'${it.table}'" } + ")"

        /** The kits account [acc] has. A table of that name counts, whatever made it. */
        fun installed(wallet: Wallet, acc: Long): Set<Kit> {
            val tables = wallet.readOnly(installedSql(acc)).map { it.getString(0) }.toSet()
            return entries.filter { it.table in tables }.toSet()
        }
    }
}

/**
 * Read-only SQL, answered by the node this wallet talks to: a free read when the node allows them
 * (as nobody: `sqlchain.caller()` is NULL there), otherwise a paid query (as this account). For
 * what anyone may read: kit tables, posts' bodies, profiles, items. Throws [ApiException] or
 * [TxFailed] when the SQL fails.
 */
fun Wallet.readOnly(sql: String): List<JSONArray> =
    if (status(refresh = false).optBoolean("free_reads")) {
        val a = api.read(sql).getJSONArray("rows")
        List(a.length()) { a.getJSONArray(it) }
    } else {
        query(sql).rows()
    }

/** A bytea column as the node returns it ("\x…"), or null if it is NULL or not one. */
fun JSONArray.bytes(i: Int): ByteArray? {
    if (isNull(i)) return null
    val s = opt(i) as? String ?: return null
    return if (s.startsWith("\\x") && isHex(s)) s.hexToBytes() else null
}

/** A JSON object column (jsonb), whether the node sends it as an object or as text. */
fun JSONArray.json(i: Int): JSONObject? = when (val v = opt(i)) {
    is JSONObject -> v
    is String -> runCatching { JSONObject(v) }.getOrNull()
    else -> null
}
