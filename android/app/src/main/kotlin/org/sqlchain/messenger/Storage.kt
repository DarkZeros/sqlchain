package org.sqlchain.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.sqlchain.core.Network
import org.sqlchain.core.NodeInfo
import org.sqlchain.core.sha256
import org.sqlchain.core.toHex
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The recovery words, encrypted with an AES key that never leaves the Android Keystore. Anyone who
 * can run code as this app can still use them; locking them behind the screen lock or biometrics
 * is a later step (docs/ANDROID.md §8).
 */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("secret", Context.MODE_PRIVATE)

    fun save(mnemonic: String, index: Int) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val plain = JSONObject().put("mnemonic", mnemonic).put("index", index).toString().toByteArray()
        prefs.edit()
            .putString("iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .putString("ct", Base64.encodeToString(c.doFinal(plain), Base64.NO_WRAP))
            .apply()
    }

    /** (mnemonic, account index), or null if there is no key yet. */
    fun load(): Pair<String, Int>? {
        val iv = prefs.getString("iv", null) ?: return null
        val ct = prefs.getString("ct", null) ?: return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        val o = JSONObject(String(c.doFinal(Base64.decode(ct, Base64.NO_WRAP))))
        return o.getString("mnemonic") to o.getInt("index")
    }

    fun clear() {
        prefs.edit().clear().apply()
        KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "sqlchain-seed"
    }
}

/**
 * A known account. [allowed]: what this account's inbox says about it (null: not listed). The
 * name and notes are also kept encrypted on the chain (VaultSync.kt): [updatedMs] is when they
 * last changed, [onChain] whether the chain has that version.
 */
data class Contact(
    val accId: Long, val pub: String, val name: String, val allowed: Boolean? = null,
    val notes: String = "", val updatedMs: Long = 0, val onChain: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("acc_id", accId).put("pub", pub).put("name", name)
        .put("allowed", allowed ?: JSONObject.NULL).put("notes", notes).put("updated_ms", updatedMs).put("on_chain", onChain)

    companion object {
        fun fromJson(o: JSONObject) = Contact(
            o.getLong("acc_id"), o.getString("pub"), o.getString("name"),
            if (o.isNull("allowed")) null else o.getBoolean("allowed"),
            o.optString("notes"), o.optLong("updated_ms"), o.optBoolean("on_chain"),
        )
    }
}

/** What the owner says about their own account: a name and notes, kept like a contact's. */
data class Profile(val name: String = "", val notes: String = "", val updatedMs: Long = 0, val onChain: Boolean = false) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("notes", notes).put("updated_ms", updatedMs)
        .put("on_chain", onChain)

    companion object {
        fun fromJson(o: JSONObject) = Profile(o.optString("name"), o.optString("notes"), o.optLong("updated_ms"), o.optBoolean("on_chain"))
    }
}

/** SENDING: being sent to the node. POOLED: in the network's pool, waiting for a block (sent: the
 *  recipient can read it already; received: read from the pool, docs/ANDROID.md §6). SENT and
 *  RECEIVED: in a block. */
enum class MsgState { SENDING, POOLED, SENT, FAILED, RECEIVED, UNREADABLE }

/** A message in a conversation with account [peerAcc]. Sent messages are kept here in clear,
 *  because only the recipient can decrypt what is on the chain. [txHash]: the transaction that
 *  carries it; [bodyHash]: sha256 of a received body, which matches a message read from the pool
 *  with its inbox row. */
data class ChatMessage(
    val localId: Long,
    val peerAcc: Long,
    val outgoing: Boolean,
    val text: String,
    val timeMs: Long,
    val state: MsgState,
    val height: Long? = null,
    val error: String? = null,
    /** A received message's row in the inbox. */
    val inboxId: Long? = null,
    val txHash: String? = null,
    val bodyHash: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("local_id", localId).put("peer", peerAcc).put("out", outgoing)
        .put("text", text).put("time", timeMs).put("state", state.name)
        .put("height", height ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL)
        .put("inbox_id", inboxId ?: JSONObject.NULL)
        .put("tx_hash", txHash ?: JSONObject.NULL).put("body_hash", bodyHash ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = ChatMessage(
            o.getLong("local_id"), o.getLong("peer"), o.getBoolean("out"), o.getString("text"), o.getLong("time"),
            MsgState.valueOf(o.getString("state")),
            if (o.isNull("height")) null else o.getLong("height"),
            if (o.isNull("error")) null else o.getString("error"),
            if (o.isNull("inbox_id")) null else o.getLong("inbox_id"),
            if (o.isNull("tx_hash")) null else o.getString("tx_hash"),
            if (o.isNull("body_hash")) null else o.getString("body_hash"),
        )
    }
}

/**
 * Settings, sync cursors, contacts and messages, in the app's private storage. Each network
 * (main, test, or a custom address) has its own [space]: an account, its contacts and its
 * messages exist on one chain only.
 */
class LocalStore(context: Context) {
    private val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)
    private val dir = context.filesDir

    init {
        migrate()
    }

    /** "main", "test" or "custom". */
    var networkId: String
        get() = prefs.getString("network", Network.MAIN.id)!!
        set(v) = prefs.edit().putString("network", v).apply()

    /** The address typed for a custom network (a URL, host or IP, with or without a port). */
    var customAddress: String
        get() = prefs.getString("custom_address", BuildConfig.DEFAULT_NODE)!!
        set(v) = prefs.edit().putString("custom_address", v).apply()

    /** Where this network's data is kept. */
    val space: String
        get() = when (networkId) {
            "custom" -> "custom-" + sha256(customAddress.trim().lowercase().toByteArray()).toHex().take(12)
            else -> networkId
        }

    /** The node last used on this network, if any. */
    var nodeUrl: String?
        get() = prefs.getString("node_url@$space", null)
        set(v) = prefs.edit().putString("node_url@$space", v).apply()

    /** The chain this network's data belongs to, once a node told it. */
    var chainId: String?
        get() = prefs.getString("chain_id@$space", null)
        set(v) = prefs.edit().putString("chain_id@$space", v).apply()

    /** The nodes found last time, best first (to fail over without asking the seed). */
    var nodes: List<NodeInfo>
        get() = prefs.getString("nodes@$space", null)?.let { s ->
            val a = JSONArray(s)
            List(a.length()) { nodeFromJson(a.getJSONObject(it)) }
        } ?: emptyList()
        set(v) = prefs.edit().putString("nodes@$space", JSONArray(v.map(::nodeToJson)).toString()).apply()

    /** The highest inbox id downloaded and saved in the messages. */
    var lastInboxId: Long
        get() = prefs.getLong("last_inbox_id@$space", 0)
        set(v) = prefs.edit().putLong("last_inbox_id@$space", v).apply()

    /** Where to continue reading the log for hints of new messages. */
    var nextLogSeq: Long
        get() = prefs.getLong("next_log_seq@$space", -1)
        set(v) = prefs.edit().putLong("next_log_seq@$space", v).apply()

    /** How long downloaded messages stay on the chain ([NEVER]: kept). It replaced a switch,
     *  "delete after download": on became the default delay. */
    var deleteAfterMs: Long
        get() = when {
            prefs.contains("delete_after_ms") -> prefs.getLong("delete_after_ms", DEFAULT_DELETE_AFTER_MS)
            prefs.getBoolean("delete_after_fetch", true) -> DEFAULT_DELETE_AFTER_MS
            else -> NEVER
        }
        set(v) = prefs.edit().putLong("delete_after_ms", v).apply()

    var checkEveryMs: Long
        get() = prefs.getLong("check_every_ms", DEFAULT_CHECK_EVERY_MS)
        set(v) = prefs.edit().putLong("check_every_ms", v).apply()

    /** Notifications of new messages, also while the app is closed (Account → Inbox): on unless
     *  turned off. */
    var notifications: Boolean
        get() = prefs.getBoolean("notifications", true)
        set(v) = prefs.edit().putBoolean("notifications", v).apply()

    /** Whether Android's permission to notify was asked for (once, when the inbox exists). */
    var askedNotifications: Boolean
        get() = prefs.getBoolean("asked_notifications", false)
        set(v) = prefs.edit().putBoolean("asked_notifications", v).apply()

    /** Inbox rows downloaded and saved here that are still on the chain. */
    var downloaded: List<Downloaded>
        get() = prefs.getString("downloaded@$space", null)?.let { s ->
            val a = JSONArray(s)
            List(a.length()) { a.getJSONArray(it).let { r -> Downloaded(r.getLong(0), r.getLong(1), r.getLong(2)) } }
        } ?: emptyList()
        set(v) = prefs.edit().putString("downloaded@$space", JSONArray(v.map { JSONArray(listOf(it.id, it.sender, it.atMs)) }).toString()).apply()

    var lastRead: Map<Long, Long>
        get() = prefs.getString("last_read@$space", null)?.let { s ->
            val o = JSONObject(s)
            o.keys().asSequence().associate { it.toLong() to o.getLong(it) }
        } ?: emptyMap()
        set(v) = prefs.edit().putString("last_read@$space", JSONObject(v.mapKeys { it.key.toString() }).toString()).apply()

    var profile: Profile
        get() = prefs.getString("profile@$space", null)?.let { Profile.fromJson(JSONObject(it)) } ?: Profile()
        set(v) = prefs.edit().putString("profile@$space", v.toJson().toString()).apply()

    /** Records removed on this phone that the chain may still have (VaultSync.kt). */
    var vaultRemoved: Set<String>
        get() = prefs.getString("vault_removed@$space", null)?.let { s ->
            val a = JSONArray(s)
            List(a.length()) { a.getString(it) }.toSet()
        } ?: emptySet()
        set(v) = prefs.edit().putString("vault_removed@$space", JSONArray(v.toList()).toString()).apply()

    fun loadContacts(): List<Contact> = readArray(file("contacts")).map { Contact.fromJson(it) }
    fun saveContacts(cs: List<Contact>) = writeArray(file("contacts"), cs.map { it.toJson() })
    fun loadMessages(): List<ChatMessage> = readArray(file("messages")).map { ChatMessage.fromJson(it) }
    fun saveMessages(ms: List<ChatMessage>) = writeArray(file("messages"), ms.map { it.toJson() })

    /** Forget everything: every network's data. */
    fun clear() {
        prefs.edit().clear().apply()
        dir.listFiles()?.filter { it.name.startsWith("contacts") || it.name.startsWith("messages") }?.forEach { it.delete() }
    }

    private fun file(what: String) = File(dir, "$what-$space.json")

    /** Before networks, the app had one node URL and one set of contacts and messages: they
     *  become the custom network of that URL. */
    private fun migrate() {
        val oldContacts = File(dir, "contacts.json")
        val oldMessages = File(dir, "messages.json")
        if (prefs.contains("network") || (!oldContacts.exists() && !oldMessages.exists() && !prefs.contains("node_url"))) return
        val oldUrl = prefs.getString("node_url", null) ?: BuildConfig.DEFAULT_NODE
        val ed = prefs.edit().putString("network", "custom").putString("custom_address", oldUrl)
        ed.commit()
        val e = prefs.edit()
        for (k in listOf("last_inbox_id", "next_log_seq")) if (prefs.contains(k)) e.putLong("$k@$space", prefs.getLong(k, 0)).remove(k)
        prefs.getString("last_read", null)?.let { e.putString("last_read@$space", it).remove("last_read") }
        e.putString("node_url@$space", oldUrl).remove("node_url").apply()
        oldContacts.takeIf { it.exists() }?.renameTo(file("contacts"))
        oldMessages.takeIf { it.exists() }?.renameTo(file("messages"))
    }

    private fun readArray(f: File): List<JSONObject> {
        if (!f.exists()) return emptyList()
        val a = JSONArray(f.readText())
        return List(a.length()) { a.getJSONObject(it) }
    }

    private fun writeArray(f: File, items: List<JSONObject>) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(JSONArray(items).toString())
        tmp.renameTo(f)
    }

    private fun nodeToJson(n: NodeInfo) = JSONObject().put("url", n.url).put("ms", n.latencyMs)
        .put("network", n.network ?: JSONObject.NULL).put("chain_id", n.chainId).put("height", n.height)
        .put("peers", n.peers).put("faucet", n.faucet).put("version", n.version)

    private fun nodeFromJson(o: JSONObject) = NodeInfo(
        o.getString("url"), o.optLong("ms"), if (o.isNull("network")) null else o.optString("network"),
        o.optString("chain_id"), o.optLong("height"), o.optInt("peers"), o.optBoolean("faucet"), o.optString("version"),
    )
}
