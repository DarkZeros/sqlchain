package org.sqlchain.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.sqlchain.core.Document
import org.sqlchain.core.Network
import org.sqlchain.core.NodeInfo
import org.sqlchain.core.RoomCrypto
import org.sqlchain.core.Sharing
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

/** What the owner shows of itself on the chain (docs/MESSAGING.md §4): the [public] level, for
 *  everyone, and the [contacts] level, for the contacts in [readers] (account ids), sealed with
 *  key [epoch]. Each is {"name", "about"}; an empty field is left out. The private level is
 *  [Profile], in the vault. [onChain]: the chain has this version. */
data class SharedProfile(
    val publicName: String = "", val publicAbout: String = "",
    val contactsName: String = "", val contactsAbout: String = "",
    val readers: List<Long> = emptyList(), val epoch: Int = 0, val onChain: Boolean = true,
) {
    fun publicJson(): JSONObject = fields(publicName, publicAbout)
    fun contactsJson(): JSONObject = fields(contactsName, contactsAbout)

    fun toJson(): JSONObject = JSONObject().put("public", publicJson()).put("contacts", contactsJson())
        .put("readers", JSONArray(readers)).put("epoch", epoch).put("on_chain", onChain)

    companion object {
        private fun fields(name: String, about: String) = JSONObject().apply {
            if (name.isNotBlank()) put("name", name.trim())
            if (about.isNotBlank()) put("about", about.trim())
        }

        fun fromJson(o: JSONObject): SharedProfile {
            val p = o.optJSONObject("public") ?: JSONObject()
            val c = o.optJSONObject("contacts") ?: JSONObject()
            val r = o.optJSONArray("readers") ?: JSONArray()
            return SharedProfile(p.optString("name"), p.optString("about"), c.optString("name"), c.optString("about"),
                List(r.length()) { r.getLong(it) }, o.optInt("epoch"), o.optBoolean("on_chain", true))
        }
    }
}

/** SENDING: being sent to the node. POOLED: in the network's pool, waiting for a block (sent: the
 *  others can read it already; received: read from the pool, docs/ANDROID.md §6). SENT and
 *  RECEIVED: in a block. DELETED: its writer deleted it from their posts (or their account is
 *  gone): the room keeps only a pointer to it. */
enum class MsgState { SENDING, POOLED, SENT, FAILED, RECEIVED, UNREADABLE, DELETED }

/** The key of room ([owner], [room]) in the app's maps and routes. */
fun roomKey(owner: Long, room: Long) = "$owner/$room"

/**
 * A message of room ([owner], [room]) written by account [author]: one of its posts
 * (docs/MESSAGING.md §3). Sent messages are kept here in clear too. [post]: its id in the
 * author's posts table; [seq]: its place in the room's history, once a block has it; [txHash]:
 * the transaction that carries it; [kind]: text, or a document's version.
 */
data class ChatMessage(
    val localId: Long,
    val owner: Long,
    val room: Long,
    val author: Long,
    val outgoing: Boolean,
    val text: String,
    val timeMs: Long,
    val state: MsgState,
    val post: Long = 0,
    val seq: Long? = null,
    val height: Long? = null,
    val error: String? = null,
    val txHash: String? = null,
    val kind: Int = RoomCrypto.KIND_TEXT,
    /** A version of a shared document (kind doc): the document, base64 ([document]); [text] is
     *  then its text or file name. */
    val doc: String? = null,
) {
    val roomKey: String get() = roomKey(owner, room)

    fun toJson(): JSONObject = JSONObject().put("local_id", localId).put("owner", owner).put("room", room)
        .put("author", author).put("out", outgoing).put("text", text).put("time", timeMs).put("state", state.name)
        .put("post", post).put("seq", seq ?: JSONObject.NULL).put("height", height ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL).put("tx_hash", txHash ?: JSONObject.NULL).put("kind", kind)
        .put("doc", doc ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = ChatMessage(
            o.getLong("local_id"), o.getLong("owner"), o.getLong("room"), o.getLong("author"), o.getBoolean("out"),
            o.getString("text"), o.getLong("time"), MsgState.valueOf(o.getString("state")), o.optLong("post"),
            o.optLongOrNull("seq"), o.optLongOrNull("height"), o.optStringOrNull("error"), o.optStringOrNull("tx_hash"),
            o.optInt("kind", RoomCrypto.KIND_TEXT), o.optStringOrNull("doc"),
        )
    }
}

/** A member of a room, as its state said last. */
data class Member(val acc: Long, val role: String) {
    val isAdmin: Boolean get() = role == "owner" || role == "admin"
}

/**
 * A room this account is in, or was ([gone]: deleted by its owner, or this account removed or
 * left; its messages stay on this phone). [kind]: direct, group or doc. [lastSeq]: the latest
 * history position the owner's my_rooms() gave; [readSeq]: the history is downloaded up to there.
 * [name]: from its metadata, readable by members.
 */
data class RoomInfo(
    val owner: Long,
    val room: Long,
    val kind: String,
    val role: String = "member",
    val epoch: Int = 0,
    val name: String? = null,
    val members: List<Member> = emptyList(),
    val lastSeq: Long = 0,
    val readSeq: Long = 0,
    val gone: Boolean = false,
    /** When this phone first knew of it: orders rooms without messages. */
    val sinceMs: Long = 0,
) {
    val key: String get() = roomKey(owner, room)
    val isAdmin: Boolean get() = role == "owner" || role == "admin"

    fun toJson(): JSONObject = JSONObject().put("owner", owner).put("room", room).put("kind", kind).put("role", role)
        .put("epoch", epoch).put("name", name ?: JSONObject.NULL)
        .put("members", JSONArray(members.map { JSONArray(listOf(it.acc, it.role)) }))
        .put("last_seq", lastSeq).put("read_seq", readSeq).put("gone", gone).put("since", sinceMs)

    companion object {
        fun fromJson(o: JSONObject): RoomInfo {
            val ms = o.optJSONArray("members") ?: JSONArray()
            return RoomInfo(
                o.getLong("owner"), o.getLong("room"), o.getString("kind"), o.optString("role", "member"),
                o.optInt("epoch"), o.optStringOrNull("name"),
                List(ms.length()) { ms.getJSONArray(it).let { m -> Member(m.getLong(0), m.getString(1)) } },
                o.optLong("last_seq"), o.optLong("read_seq"), o.optBoolean("gone"), o.optLong("since"),
            )
        }
    }
}

/**
 * Something written to this account's inbox (docs/MESSAGING.md §1): a request to be a contact,
 * with a note ([room] null), or an invitation to room ([owner], [room]) with a note, a document if
 * [doc] (as the invitation says: the room's own kind decides once it is read). [answered]:
 * accepted, declined or dismissed here. [inboxId]: its row once a block has it; [txHash],
 * [bodyHash]: as read from the pool before (InboxSync.kt).
 */
data class Request(
    val localId: Long,
    val sender: Long,
    val senderPub: String,
    val text: String,
    val timeMs: Long,
    val state: MsgState,
    val owner: Long? = null,
    val room: Long? = null,
    val answered: Boolean = false,
    val inboxId: Long? = null,
    val txHash: String? = null,
    val bodyHash: String? = null,
    val error: String? = null,
    val doc: Boolean = false,
) {
    val isInvitation: Boolean get() = room != null

    /** What an invitation is to, in words: "document" or "chat". */
    val roomNoun: String get() = if (doc) "document" else "chat"

    fun toJson(): JSONObject = JSONObject().put("local_id", localId).put("sender", sender).put("pub", senderPub)
        .put("text", text).put("time", timeMs).put("state", state.name)
        .put("owner", owner ?: JSONObject.NULL).put("room", room ?: JSONObject.NULL).put("answered", answered)
        .put("inbox_id", inboxId ?: JSONObject.NULL).put("tx_hash", txHash ?: JSONObject.NULL)
        .put("body_hash", bodyHash ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL).put("doc", doc)

    companion object {
        fun fromJson(o: JSONObject) = Request(
            o.getLong("local_id"), o.getLong("sender"), o.optString("pub"), o.optString("text"), o.getLong("time"),
            MsgState.valueOf(o.getString("state")), o.optLongOrNull("owner"), o.optLongOrNull("room"),
            o.optBoolean("answered"), o.optLongOrNull("inbox_id"), o.optStringOrNull("tx_hash"),
            o.optStringOrNull("body_hash"), o.optStringOrNull("error"), o.optBoolean("doc"),
        )
    }
}

/**
 * One of this account's own documents or links (docs/MESSAGING.md §5), as stored in its items
 * table: [id] (hex), [version], its content, and the contacts it is shared with ([readers],
 * account ids). [onChain]: the chain has this version. A document is text ([type] text/plain,
 * [text]) or a picture or file ([type], [name], [file]: base64); a link is its [url].
 */
data class MyItem(
    val id: String,
    val version: Int,
    val kind: String,
    val title: String,
    val text: String = "",
    val url: String = "",
    val readers: List<Long> = emptyList(),
    val updatedMs: Long = 0,
    val onChain: Boolean = false,
    val type: String = Document.TEXT,
    val name: String = "",
    val file: String = "",
) {
    val isLink: Boolean get() = kind == Sharing.KIND_LINK

    /** What the document holds (nothing for a link). */
    fun document(): Document =
        if (type == Document.TEXT) textDocument(text, name) else fileDocument(type, name, unb64(file))

    /** Its header on the chain; [data] goes with it. */
    fun content(): JSONObject = JSONObject().put("kind", kind).put("title", title).apply {
        if (updatedMs > 0) put("updated", updatedMs)
        if (isLink) put("url", url) else {
            put("type", type)
            if (name.isNotEmpty()) put("name", name)
        }
    }

    fun data(): ByteArray = if (isLink) ByteArray(0) else document().data

    fun toJson(): JSONObject = JSONObject().put("id", id).put("version", version).put("kind", kind).put("title", title)
        .put("readers", JSONArray(readers)).put("updated", updatedMs).put("on_chain", onChain).apply {
            if (isLink) put("url", url) else {
                put("type", type).put("name", name)
                if (type == Document.TEXT) put("text", text) else put("file", file)
            }
        }

    companion object {
        /** A document or link of [kind], holding [doc] (a document) or [url] (a link). */
        fun of(id: String, version: Int, kind: String, title: String, doc: Document?, url: String, readers: List<Long>,
               updatedMs: Long, onChain: Boolean): MyItem =
            if (kind == Sharing.KIND_LINK || doc == null) {
                MyItem(id, version, Sharing.KIND_LINK, title, url = url, readers = readers, updatedMs = updatedMs, onChain = onChain)
            } else {
                MyItem(id, version, Sharing.KIND_DOC, title, if (doc.isText) doc.text else "", readers = readers,
                    updatedMs = updatedMs, onChain = onChain, type = doc.type, name = doc.name,
                    file = if (doc.isText) "" else b64(doc.data))
            }

        /** As the chain holds it ([Shared.myItems]). */
        fun of(item: Sharing.Item, readers: List<Long>): MyItem =
            of(item.idHex, item.version, item.kind, item.title, item.document.takeIf { item.kind != Sharing.KIND_LINK },
                item.content.optString("url"), readers, item.content.optLong("updated"), onChain = true)

        /** Items stored before documents could be pictures or files: a note or a document is a
         *  document of text. */
        fun fromJson(o: JSONObject): MyItem {
            val r = o.optJSONArray("readers") ?: JSONArray()
            val kind = if (o.optString("kind") == Sharing.KIND_LINK) Sharing.KIND_LINK else Sharing.KIND_DOC
            return MyItem(
                o.getString("id"), o.getInt("version"), kind, o.optString("title"),
                o.optString("text"), o.optString("url"), List(r.length()) { r.getLong(it) }, o.optLong("updated"),
                o.optBoolean("on_chain"), o.optString("type").ifEmpty { Document.TEXT }, o.optString("name"),
                o.optString("file"),
            )
        }
    }
}

private fun JSONObject.optLongOrNull(k: String): Long? = if (isNull(k)) null else optLong(k)
private fun JSONObject.optStringOrNull(k: String): String? = if (isNull(k)) null else optString(k)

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

    /** The last message read in each room (its local id), by room key ([roomKey]). */
    var lastRead: Map<String, Long>
        get() = prefs.getString("last_read@$space", null)?.let { s ->
            val o = JSONObject(s)
            o.keys().asSequence().associateWith { o.getLong(it) }
        } ?: emptyMap()
        set(v) = prefs.edit().putString("last_read@$space", JSONObject(v).toString()).apply()

    /** When the app last deleted its posts of rooms it is no longer in (Rooms.cleanUp). */
    var lastCleanUpMs: Long
        get() = prefs.getLong("last_clean_up@$space", 0)
        set(v) = prefs.edit().putLong("last_clean_up@$space", v).apply()

    var sharedProfile: SharedProfile
        get() = prefs.getString("shared_profile@$space", null)?.let { SharedProfile.fromJson(JSONObject(it)) } ?: SharedProfile()
        set(v) = prefs.edit().putString("shared_profile@$space", v.toJson().toString()).apply()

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
    /** The rooms' messages: "posts", not the v1 conversations' file ("messages"), which v1.1 does
     *  not read. */
    fun loadMessages(): List<ChatMessage> = readArray(file("posts")).map { ChatMessage.fromJson(it) }
    fun saveMessages(ms: List<ChatMessage>) = writeArray(file("posts"), ms.map { it.toJson() })
    /** Each room once (a list saved with one twice would crash the chat list, keyed by room). */
    fun loadRooms(): List<RoomInfo> = readArray(file("rooms")).map { RoomInfo.fromJson(it) }.distinctBy { it.key }
    fun saveRooms(rs: List<RoomInfo>) = writeArray(file("rooms"), rs.map { it.toJson() })
    fun loadRequests(): List<Request> = readArray(file("requests")).map { Request.fromJson(it) }
    fun saveRequests(rs: List<Request>) = writeArray(file("requests"), rs.map { it.toJson() })
    fun loadItems(): List<MyItem> = readArray(file("items")).map { MyItem.fromJson(it) }
    fun saveItems(xs: List<MyItem>) = writeArray(file("items"), xs.map { it.toJson() })

    /** Forget everything: every network's data. */
    fun clear() {
        prefs.edit().clear().apply()
        dir.listFiles()?.filter { f -> FILES.any { f.name.startsWith(it) } }?.forEach { it.delete() }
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

    private companion object {
        /** The per-network files ([file]); "messages" is v1's. */
        val FILES = listOf("contacts", "messages", "posts", "rooms", "requests", "items")
    }
}
