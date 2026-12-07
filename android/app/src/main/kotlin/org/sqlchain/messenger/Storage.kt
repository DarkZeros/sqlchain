package org.sqlchain.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The recovery words, encrypted with an AES key that never leaves the Android Keystore. Anyone who
 * can run code as this app can still use them; locking them behind the screen lock or biometrics
 * is a later step (docs/ANDROID.md §2).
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

/** A known account. [allowed]: what this account's inbox says about it (null: not listed). */
data class Contact(val accId: Long, val pub: String, val name: String, val allowed: Boolean? = null) {
    fun toJson(): JSONObject = JSONObject().put("acc_id", accId).put("pub", pub).put("name", name)
        .put("allowed", allowed ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = Contact(
            o.getLong("acc_id"), o.getString("pub"), o.getString("name"),
            if (o.isNull("allowed")) null else o.getBoolean("allowed"),
        )
    }
}

enum class MsgState { SENDING, SENT, FAILED, RECEIVED, UNREADABLE }

/** A message in a conversation with account [peerAcc]. Sent messages are kept here in clear,
 *  because only the recipient can decrypt what is on the chain. */
data class ChatMessage(
    val localId: Long,
    val peerAcc: Long,
    val outgoing: Boolean,
    val text: String,
    val timeMs: Long,
    val state: MsgState,
    val height: Long? = null,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("local_id", localId).put("peer", peerAcc).put("out", outgoing)
        .put("text", text).put("time", timeMs).put("state", state.name)
        .put("height", height ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = ChatMessage(
            o.getLong("local_id"), o.getLong("peer"), o.getBoolean("out"), o.getString("text"), o.getLong("time"),
            MsgState.valueOf(o.getString("state")),
            if (o.isNull("height")) null else o.getLong("height"),
            if (o.isNull("error")) null else o.getString("error"),
        )
    }
}

/** Settings, sync cursors, contacts and messages, in the app's private storage. */
class LocalStore(context: Context) {
    private val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)
    private val contactsFile = File(context.filesDir, "contacts.json")
    private val messagesFile = File(context.filesDir, "messages.json")

    var nodeUrl: String
        get() = prefs.getString("node_url", BuildConfig.DEFAULT_NODE)!!
        set(v) = prefs.edit().putString("node_url", v).apply()

    /** The highest inbox id downloaded (and deleted from the chain, if [deleteAfterFetch]). */
    var lastInboxId: Long
        get() = prefs.getLong("last_inbox_id", 0)
        set(v) = prefs.edit().putLong("last_inbox_id", v).apply()

    /** Where to continue reading the log for hints of new messages. */
    var nextLogSeq: Long
        get() = prefs.getLong("next_log_seq", -1)
        set(v) = prefs.edit().putLong("next_log_seq", v).apply()

    var deleteAfterFetch: Boolean
        get() = prefs.getBoolean("delete_after_fetch", true)
        set(v) = prefs.edit().putBoolean("delete_after_fetch", v).apply()

    var lastRead: Map<Long, Long>
        get() = prefs.getString("last_read", null)?.let { s ->
            val o = JSONObject(s)
            o.keys().asSequence().associate { it.toLong() to o.getLong(it) }
        } ?: emptyMap()
        set(v) = prefs.edit().putString("last_read", JSONObject(v.mapKeys { it.key.toString() }).toString()).apply()

    fun loadContacts(): List<Contact> = readArray(contactsFile).map { Contact.fromJson(it) }
    fun saveContacts(cs: List<Contact>) = writeArray(contactsFile, cs.map { it.toJson() })
    fun loadMessages(): List<ChatMessage> = readArray(messagesFile).map { ChatMessage.fromJson(it) }
    fun saveMessages(ms: List<ChatMessage>) = writeArray(messagesFile, ms.map { it.toJson() })

    fun clear() {
        prefs.edit().clear().apply()
        contactsFile.delete()
        messagesFile.delete()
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
}
