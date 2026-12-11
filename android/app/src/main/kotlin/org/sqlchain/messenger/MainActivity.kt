package org.sqlchain.messenger

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import org.sqlchain.messenger.ui.BackupScreen
import org.sqlchain.messenger.ui.DocScreen
import org.sqlchain.messenger.ui.NetworkScreen
import org.sqlchain.messenger.ui.RoomScreen
import org.sqlchain.messenger.ui.HomeScreen
import org.sqlchain.messenger.ui.ImportScreen
import org.sqlchain.messenger.ui.SqlchainTheme
import org.sqlchain.messenger.ui.WelcomeScreen

class MainActivity : ComponentActivity() {
    /** The process's state: the background service uses it too (MessengerApp). */
    private val vm: AppViewModel get() = messenger

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The top bars are dark teal (or dark grey at night): light status bar icons.
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        // On screen, the app syncs; off screen only if the background service runs (MessageService).
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = vm.screenShown(true)
            override fun onStop(owner: LifecycleOwner) = vm.screenShown(false)
        })
        if (savedInstanceState == null) openFrom(intent)  // not again when recreated (a rotation)
        setContent {
            SqlchainTheme {
                val snackbar = remember { SnackbarHostState() }
                // Android's permission to notify (Android 13 on): asked once, when the inbox exists.
                val askToNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                    vm.notificationsAnswered()
                }
                LaunchedEffect(vm.askForNotifications) {
                    if (vm.askForNotifications) {
                        vm.askingForNotifications()
                        askToNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                // A notice shows once: taken as it shows, so that another screen of the app (opened
                // from a notification) does not show it again. Only on screen: one given while the
                // app was away shows when it comes back. A newer one replaces it.
                LaunchedEffect(Unit) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        snapshotFlow { vm.notice }.filterNotNull().collectLatest {
                            vm.notice = null
                            snackbar.showSnackbar(it)
                        }
                    }
                }
                BackHandler(enabled = vm.route !is Route.Home && vm.route !is Route.Welcome) { vm.back() }
                // Each screen keeps its saved state (the home tab, scroll positions) while another is shown.
                val saved = rememberSaveableStateHolder()
                Surface(Modifier.fillMaxSize()) {
                    val r = vm.route
                    saved.SaveableStateProvider(screenKey(r)) {
                        when (r) {
                            Route.Welcome -> WelcomeScreen(vm)
                            Route.Import -> ImportScreen(vm)
                            is Route.Backup -> BackupScreen(vm, r.mnemonic, r.firstTime, r.faucet)
                            Route.Home -> HomeScreen(vm, snackbar)
                            is Route.Room -> RoomScreen(vm, r.owner, r.room, snackbar)
                            is Route.Doc -> DocScreen(vm, r.owner, r.room, snackbar)
                            Route.Network -> NetworkScreen(vm, snackbar)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    /** A notification's room ([openRoom]) or requests ([openRequests]); once: not again when the
     *  screen is recreated. */
    private fun openFrom(intent: Intent?) {
        val owner = intent?.getLongExtra(EXTRA_OWNER, 0) ?: 0
        val room = intent?.getLongExtra(EXTRA_ROOM, 0) ?: 0
        if (owner > 0 && room != 0L) vm.openRoom(owner, room)
        if (intent?.getBooleanExtra(EXTRA_REQUESTS, false) == true) vm.openRequests()
        intent?.removeExtra(EXTRA_OWNER)
        intent?.removeExtra(EXTRA_ROOM)
        intent?.removeExtra(EXTRA_REQUESTS)
    }

    companion object {
        private const val EXTRA_OWNER = "org.sqlchain.messenger.OWNER"
        private const val EXTRA_ROOM = "org.sqlchain.messenger.ROOM"
        private const val EXTRA_REQUESTS = "org.sqlchain.messenger.REQUESTS"

        private fun open(context: Context): Intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** Open the app on room ([owner], [room]) (from its notification). */
        fun openRoom(context: Context, owner: Long, room: Long): Intent =
            open(context).putExtra(EXTRA_OWNER, owner).putExtra(EXTRA_ROOM, room)

        /** Open the app on its requests (from their notification). */
        fun openRequests(context: Context): Intent = open(context).putExtra(EXTRA_REQUESTS, true)
    }
}

/** The key a screen's saved state is kept under. Not the route's toString(): a Backup route holds the
 *  recovery words, and saved state may be written out of the app's process. */
internal fun screenKey(r: Route): String = when (r) {
    is Route.Backup -> "backup"
    is Route.Room -> "room-${r.key}"
    is Route.Doc -> "doc-${r.key}"
    Route.Network -> "network"
    Route.Welcome -> "welcome"
    Route.Import -> "import"
    Route.Home -> "home"
}
