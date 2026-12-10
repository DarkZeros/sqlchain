package org.sqlchain.messenger

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Keeps the app in touch with its node while it is not on screen, so that new messages are
 * notified as they come (docs/ANDROID.md §6). It only keeps the process and its sync running
 * ([AppViewModel.setBackground]): the node's events (GET /events, pinging every
 * [BACKGROUND_PING_S] s), and a check every [BACKGROUND_CHECK_EVERY_MS] at least. Android
 * requires a foreground service, with its own notification, for a connection that lasts.
 *
 * It runs while [backgroundWanted]: a key, and notifications on and allowed. Started when the
 * app comes on screen or the setting changes, after a reboot and after an update ([StartReceiver]).
 */
class MessageService : Service() {
    override fun onCreate() {
        super.onCreate()
        // At once: Android stops an app whose foreground service has not done so within seconds.
        val n = Notifier(this).connection()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.CONNECTION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } else {
            startForeground(Notifier.CONNECTION_ID, n)                 // the manifest's type
        }
        messenger.setBackground(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Started again by Android after it stopped the process, the key may be gone meanwhile.
        if (!messenger.backgroundWanted) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        messenger.setBackground(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** Run the service if [wanted], stop it if not. Android lets an app start one only from
         *  the foreground (or a reboot, an update): elsewhere the start is skipped. */
        fun update(context: Context, wanted: Boolean) {
            val intent = Intent(context, MessageService::class.java)
            if (!wanted) {
                context.stopService(intent)
                return
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {          // ForegroundServiceStartNotAllowedException
                Log.w("MessageService", "not started: ${e.message}")
            }
        }
    }
}

/** After a reboot or an update of the app, the background service again, if wanted. */
class StartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            MessageService.update(context, context.messenger.backgroundWanted)
        }
    }
}
