package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Secp256k1
import org.sqlchain.core.hexToBytes
import org.sqlchain.core.isHex

/*
 * The contacts and the profile, kept encrypted on the chain in the account's own schema
 * (org.sqlchain.core.Vault), so that the recovery words bring them back on another phone.
 *
 * The phone keeps its copy and writes each change through to the chain. When the app starts,
 * after a restore, and on Refresh, it reads the chain's records and merges them:
 * - the newer version of a record wins (its "updated" time); the phone uploads its newer ones;
 * - a record only on the chain is added to the phone; one only on the phone is uploaded (a node
 *   that is behind can leave records out: the phone does not delete what it does not see);
 * - a record removed on this phone is removed from the chain, and not brought back.
 */

const val PROFILE = "profile"

fun contactRecordName(accId: Long) = "contact:$accId"

val Contact.recordName: String get() = contactRecordName(accId)

fun Contact.record(): JSONObject = JSONObject().put("acc", accId).put("pub", pub).put("name", name)
    .put("notes", notes).put("updated", updatedMs)

fun Profile.record(): JSONObject = JSONObject().put("name", name).put("notes", notes).put("updated", updatedMs)

/** The phone's contacts and profile after a merge, and what to write to the chain. */
data class VaultMerge(
    val contacts: List<Contact>, val profile: Profile,
    val put: Map<String, JSONObject>, val remove: Set<String>,
)

/** Merge the chain's [records] (name → content) into the phone's [contacts] and [profile];
 *  [removed]: records removed on this phone. */
fun mergeVault(contacts: List<Contact>, profile: Profile, removed: Set<String>, records: Map<String, JSONObject>): VaultMerge {
    val put = mutableMapOf<String, JSONObject>()
    val merged = mutableListOf<Contact>()
    val seen = mutableSetOf<String>()
    for (c in contacts) {
        seen += c.recordName
        val r = records[c.recordName]?.let { contactOf(c.recordName, it) }
        merged += when {
            r == null || c.updatedMs > r.updatedMs -> {
                put[c.recordName] = c.record()
                c.copy(onChain = false)
            }
            else -> c.copy(pub = r.pub, name = r.name, notes = r.notes, updatedMs = r.updatedMs, onChain = true)
        }
    }
    for ((name, content) in records) {
        if (name in seen || name in removed) continue
        contactOf(name, content)?.let { merged += it.copy(onChain = true) }
    }
    val chainProfile = records[PROFILE]?.let { Profile(it.optString("name"), it.optString("notes"), it.optLong("updated")) }
    val newProfile = when {
        chainProfile != null && chainProfile.updatedMs >= profile.updatedMs -> chainProfile.copy(onChain = true)
        profile.updatedMs == 0L -> profile                     // nothing set on this phone yet
        else -> profile.copy(onChain = false).also { put[PROFILE] = it.record() }
    }
    return VaultMerge(merged, newProfile, put, removed.filter { it in records }.toSet())
}

/** A contact record, if it is one and is well formed (its key must be one messages can be
 *  encrypted for). */
private fun contactOf(name: String, r: JSONObject): Contact? {
    val acc = name.removePrefix("contact:").takeIf { name.startsWith("contact:") }?.toLongOrNull() ?: return null
    val pub = r.optString("pub")
    if (r.optLong("acc", -1) != acc || !isHex(pub, 33) || !Secp256k1.isPublicKey(pub.hexToBytes())) return null
    return Contact(acc, pub, r.optString("name").ifEmpty { "Account #$acc" }, null, r.optString("notes"), r.optLong("updated"))
}
