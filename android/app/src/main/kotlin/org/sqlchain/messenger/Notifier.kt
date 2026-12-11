package org.sqlchain.messenger

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import org.sqlchain.core.RoomCrypto

/**
 * Android notifications: a room's new messages (which ones: [roomsToNotify]), requests, and
 * the background connection's own, which Android requires while it runs (MessageService).
 */
class Notifier(private val context: Context) {
    private val nm = NotificationManagerCompat.from(context)

    /** The rooms (keys) with a notification posted by this process. */
    private val shown = mutableSetOf<String>()

    /** Whether Android lets the app notify: its permission (Android 13 on) and the app's switch in
     *  Android's settings. */
    fun allowed(): Boolean = nm.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    /** Show the [unread] messages of room ([owner], [room]) (titled [title]; a [group] names each
     *  message's author), or take its notification away if there are none. Tapping it opens the
     *  room. On the lock screen only "New message" shows, unless the user lets Android show
     *  everything. */
    fun room(owner: Long, room: Long, title: String, group: Boolean, unread: List<ChatMessage>, nameOf: (Long) -> String) {
        val key = roomKey(owner, room)
        if (unread.isEmpty()) return cancel(key)
        if (!allowed()) return
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
        if (group) style.setConversationTitle(title).setGroupConversation(true)
        unread.forEach { m ->
            val who = Person.Builder().setName(nameOf(m.author)).setKey("acc-${m.author}").build()
            style.addMessage(textOf(m), m.timeMs, who)
        }
        val open = PendingIntent.getActivity(
            context, key.hashCode(), MainActivity.openRoom(context, owner, room),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(tag(key), CONVERSATION_ID, title, textOf(unread.last()), unread.last().timeMs, unread.size, style, open,
            if (unread.size == 1) "New message" else "${unread.size} new messages")
        shown += key
    }

    /** The requests and invitations not answered yet: one notification; tapping it opens the
     *  chat list, which shows them. */
    fun requests(pending: List<Request>, nameOf: (Long) -> String) {
        if (pending.isEmpty()) return cancelRequests()
        if (!allowed()) return
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
            .setConversationTitle("Requests")
        pending.take(8).reversed().forEach { r ->
            val who = Person.Builder().setName(nameOf(r.sender)).setKey("acc-${r.sender}").build()
            style.addMessage(requestText(r), r.timeMs, who)
        }
        val open = PendingIntent.getActivity(
            context, REQUESTS_ID, MainActivity.openRequests(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (pending.size == 1) "A request from ${nameOf(pending.first().sender)}" else "${pending.size} requests"
        post(REQUESTS_TAG, REQUESTS_ID, title, requestText(pending.first()), pending.first().timeMs, pending.size, style, open,
            if (pending.size == 1) "New request" else "${pending.size} new requests")
    }

    private fun post(tag: String, id: Int, title: String, text: String, whenMs: Long, number: Int,
                     style: NotificationCompat.Style, open: PendingIntent, hiddenTitle: String) {
        val hidden = NotificationCompat.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(hiddenTitle)
            .build()
        val n = NotificationCompat.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(style)
            .setContentTitle(title)
            .setContentText(text)
            .setWhen(whenMs)
            .setNumber(number)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(tag, id, n)
        } catch (e: SecurityException) {
            // The permission was taken away meanwhile.
        }
    }

    /** Take away the notifications of rooms that have nothing unread any more. */
    fun prune(unread: (String) -> List<ChatMessage>) {
        shown.filter { unread(it).isEmpty() }.forEach(::cancel)
    }

    fun cancel(key: String) {
        nm.cancel(tag(key), CONVERSATION_ID)
        shown -= key
    }

    fun cancelRequests() = nm.cancel(REQUESTS_TAG, REQUESTS_ID)

    fun cancelAll() {
        shown.toList().forEach(::cancel)
        cancelRequests()
    }

    /** The background service's notification: Android shows a service that keeps running. Its
     *  channel is the quietest; users can hide it in Android's settings. */
    fun connection(): Notification = NotificationCompat.Builder(context, CONNECTION)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Receiving messages")
        .setContentText("Connected to your node, to tell you of new messages")
        .setOngoing(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setContentIntent(
            PendingIntent.getActivity(
                context, 0, context.packageManager.getLaunchIntentForPackage(context.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        )
        .build()

    private fun textOf(m: ChatMessage): String = when {
        m.state == MsgState.UNREADABLE -> "A message that could not be read"
        m.kind == RoomCrypto.KIND_DOC -> "A new version of the document"
        else -> m.text
    }

    private fun requestText(r: Request): String = when {
        r.error != null -> "A request that could not be read"
        r.isInvitation -> "Invites you to a ${r.roomNoun}" + if (r.text.isNotBlank()) ": ${r.text}" else ""
        else -> r.text.ifBlank { "Wants to be your contact" }
    }

    companion object {
        const val MESSAGES = "messages"
        const val CONNECTION = "connection"
        const val CONNECTION_ID = 1
        private const val CONVERSATION_ID = 2
        private const val REQUESTS_ID = 3
        private const val REQUESTS_TAG = "requests"

        fun tag(key: String) = "room-$key"

        /** The channels: users can change each in Android's settings. */
        fun channels(context: Context) {
            NotificationManagerCompat.from(context).createNotificationChannelsCompat(listOf(
                NotificationChannelCompat.Builder(MESSAGES, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName("Messages")
                    .setDescription("New messages, contact requests and invitations")
                    .build(),
                NotificationChannelCompat.Builder(CONNECTION, NotificationManagerCompat.IMPORTANCE_MIN)
                    .setName("Connection to your node")
                    .setDescription("Shown while the app receives messages in the background")
                    .setShowBadge(false)
                    .build(),
            ))
        }
    }
}
