package org.sqlchain.messenger

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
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
        enableEdgeToEdge()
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
                Surface(Modifier.fillMaxSize()) {
                    when (val r = vm.route) {
                        Route.Welcome -> Surface(Modifier.safeDrawingPadding()) { WelcomeScreen(vm) }
                        Route.Import -> Surface(Modifier.safeDrawingPadding()) { ImportScreen(vm) }
                        is Route.Backup -> Surface(Modifier.safeDrawingPadding()) { BackupScreen(vm, r.mnemonic, r.firstTime) }
                        Route.Home -> HomeScreen(vm, snackbar)
                        is Route.Chat -> ChatScreen(vm, r.peerAcc, snackbar)
                    }
                }
            }
        }
    }
}
