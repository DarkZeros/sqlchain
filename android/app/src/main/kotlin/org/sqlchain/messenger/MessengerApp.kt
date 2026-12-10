package org.sqlchain.messenger

import android.app.Application
import android.content.Context

/**
 * The app's process. Its one [AppViewModel] serves the screen (MainActivity) and the background
 * service (MessageService) alike: the same key, messages and sync, whether the app is on screen
 * or not. It lives as long as the process.
 */
class MessengerApp : Application() {
    val state: AppViewModel by lazy { AppViewModel(this) }

    override fun onCreate() {
        super.onCreate()
        Notifier.channels(this)
    }
}

/** The app's state ([MessengerApp.state]). */
val Context.messenger: AppViewModel get() = (applicationContext as MessengerApp).state
