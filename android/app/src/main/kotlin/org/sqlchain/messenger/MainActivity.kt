package org.sqlchain.messenger

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import org.sqlchain.messenger.ui.BackupScreen
import org.sqlchain.messenger.ui.ChatScreen
import org.sqlchain.messenger.ui.HomeScreen
import org.sqlchain.messenger.ui.ImportScreen
import org.sqlchain.messenger.ui.SqlchainTheme
import org.sqlchain.messenger.ui.WelcomeScreen

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The top bars are dark teal (or dark grey at night): light status bar icons.
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        // Sync with the node only while the app is on screen (no background work yet).
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = vm.startSync()
            override fun onStop(owner: LifecycleOwner) = vm.stopSync()
        })
        setContent {
            SqlchainTheme {
                val snackbar = remember { SnackbarHostState() }
                LaunchedEffect(vm.notice) {
                    vm.notice?.let {
                        snackbar.showSnackbar(it)
                        vm.notice = null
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
                            is Route.Chat -> ChatScreen(vm, r.peerAcc, snackbar)
                        }
                    }
                }
            }
        }
    }
}

/** The key a screen's saved state is kept under. Not the route's toString(): a Backup route holds the
 *  recovery words, and saved state may be written out of the app's process. */
internal fun screenKey(r: Route): String = when (r) {
    is Route.Backup -> "backup"
    is Route.Chat -> "chat-${r.peerAcc}"
    Route.Welcome -> "welcome"
    Route.Import -> "import"
    Route.Home -> "home"
}
