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

/**
 * Android notifications: a conversation's new messages (which ones: [conversationsToNotify]), and
 * the background connection's own, which Android requires while it runs (MessageService).
 */
class Notifier(private val context: Context) {
    private val nm = NotificationManagerCompat.from(context)

    /** The conversations with a notification posted by this process. */
    private val shown = mutableSetOf<Long>()

    /** Whether Android lets the app notify: its permission (Android 13 on) and the app's switch in
     *  Android's settings. */
    fun allowed(): Boolean = nm.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    /** Show the [unread] messages of the conversation with [peer] (titled [title]), or take its
     *  notification away if there are none. Tapping it opens the conversation. On the lock screen
     *  only "New message" shows, unless the user lets Android show everything. */
    fun conversation(peer: Long, title: String, unread: List<ChatMessage>) {
        if (unread.isEmpty()) return cancel(peer)
        if (!allowed()) return
        val them = Person.Builder().setName(title).setKey("acc-$peer").build()
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
        unread.forEach { style.addMessage(textOf(it), it.timeMs, them) }
        val open = PendingIntent.getActivity(
            context, peer.hashCode(), MainActivity.openChat(context, peer),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val hidden = NotificationCompat.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (unread.size == 1) "New message" else "${unread.size} new messages")
            .build()
        val n = NotificationCompat.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(style)
            .setContentTitle(title)
            .setContentText(textOf(unread.last()))
            .setWhen(unread.last().timeMs)
            .setNumber(unread.size)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(tag(peer), CONVERSATION_ID, n)
            shown += peer
        } catch (e: SecurityException) {
            // The permission was taken away meanwhile.
        }
    }

    /** Take away the notifications of conversations that have nothing unread any more. */
    fun prune(unread: (Long) -> List<ChatMessage>) {
        shown.filter { unread(it).isEmpty() }.forEach(::cancel)
    }

    fun cancel(peer: Long) {
        nm.cancel(tag(peer), CONVERSATION_ID)
        shown -= peer
    }

    fun cancelAll() {
        shown.toList().forEach(::cancel)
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

    private fun textOf(m: ChatMessage): String =
        if (m.state == MsgState.UNREADABLE) "A message that could not be read" else m.text

    companion object {
        const val MESSAGES = "messages"
        const val CONNECTION = "connection"
        const val CONNECTION_ID = 1
        private const val CONVERSATION_ID = 2

        fun tag(peer: Long) = "chat-$peer"

        /** The channels: users can change each in Android's settings. */
        fun channels(context: Context) {
            NotificationManagerCompat.from(context).createNotificationChannelsCompat(listOf(
                NotificationChannelCompat.Builder(MESSAGES, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName("Messages")
                    .setDescription("New messages")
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
