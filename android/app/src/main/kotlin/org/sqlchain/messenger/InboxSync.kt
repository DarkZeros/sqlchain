package org.sqlchain.messenger

import org.sqlchain.core.Received
import java.time.OffsetDateTime

/*
 * Receiving (docs/ANDROID.md §6): downloaded inbox rows are saved on the phone before the cursor
 * moves past them, and deleted from the chain only later: after the delay chosen in Account →
 * Inbox. Until then the recovery words bring them back on another phone.
 */

const val NEVER = -1L

/** How often the app asks its node for the status and for new messages (a free read of the log;
 *  a paid fetch when the log shows one, and every 5 minutes anyway). */
val CHECK_INTERVALS = listOf(5_000L, 10_000L, 30_000L, 60_000L, 300_000L)
const val DEFAULT_CHECK_EVERY_MS = 10_000L

fun checkIntervalLabel(ms: Long): String = when {
    ms == 60_000L -> "Every minute"
    ms % 60_000L == 0L -> "Every ${ms / 60_000} minutes"
    else -> "Every ${ms / 1000} s"
}
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24 * HOUR_MS

/** The delays offered, and the default. */
val DELETE_DELAYS = listOf(0L, HOUR_MS, DAY_MS, 7 * DAY_MS, 30 * DAY_MS, NEVER)
const val DEFAULT_DELETE_AFTER_MS = DAY_MS

/** The inbox refuses a sender with max_pending (50) stored messages: delete before that. */
const val DELETE_AT_PER_SENDER = 40

fun deleteDelayLabel(ms: Long): String = when (ms) {
    NEVER -> "Never"
    0L -> "Right after download"
    HOUR_MS -> "After 1 hour"
    DAY_MS -> "After 1 day"
    else -> if (ms % DAY_MS == 0L) "After ${ms / DAY_MS} days" else "After ${ms / HOUR_MS} hours"
}

/** An inbox row downloaded and saved on this phone, still on the chain. */
data class Downloaded(val id: Long, val sender: Long, val atMs: Long)

/**
 * The highest inbox id to delete now (one `DELETE … WHERE id <= n`), or null: rows downloaded
 * at least [delayMs] ago; all of them if one sender has [DELETE_AT_PER_SENDER] rows stored, so
 * that the inbox keeps taking their messages. Never with [NEVER].
 */
fun deletionDue(rows: List<Downloaded>, delayMs: Long, now: Long): Long? {
    if (delayMs == NEVER || rows.isEmpty()) return null
    if (rows.groupingBy { it.sender }.eachCount().values.any { it >= DELETE_AT_PER_SENDER }) return rows.maxOf { it.id }
    return rows.filter { now - it.atMs >= delayMs }.maxOfOrNull { it.id }
}

/** Downloaded rows as chat messages, without those already on the phone (a download repeated
 *  because the app stopped before it moved its cursor). */
fun receivedMessages(got: List<Received>, existing: List<ChatMessage>, firstLocalId: Long, now: Long): List<ChatMessage> {
    val have = existing.mapNotNullTo(HashSet()) { it.inboxId }
    var localId = firstLocalId
    return got.filter { it.id !in have }.map { r ->
        val time = r.message?.sentMs?.takeIf { r.ok }
            ?: runCatching { OffsetDateTime.parse(r.sentAt.replace(' ', 'T')).toInstant().toEpochMilli() }.getOrDefault(now)
        ChatMessage(
            localId = localId++, peerAcc = r.senderAcc, outgoing = false,
            text = if (r.ok) r.message!!.text else "",
            timeMs = time, state = if (r.ok) MsgState.RECEIVED else MsgState.UNREADABLE,
            height = r.height, error = r.problem, inboxId = r.id,
        )
    }
}
