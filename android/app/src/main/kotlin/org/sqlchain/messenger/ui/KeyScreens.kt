package org.sqlchain.messenger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.sqlchain.messenger.AppViewModel

@Composable
fun WelcomeScreen(vm: AppViewModel) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("SQLChain Messenger", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))
        Text(
            "Encrypted messages between accounts of a SQLChain network. Your key stays on this phone; " +
                "messages are stored in your account's inbox on the chain until the app downloads them.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(32.dp))
        Button(onClick = vm::newKey, modifier = Modifier.fillMaxWidth()) { Text("Create a new key") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = vm::startImport, modifier = Modifier.fillMaxWidth()) { Text("I have recovery words") }
    }
}

/** Shows the recovery words: once when a key is created (with a confirmation), later from Account. */
@Composable
fun BackupScreen(vm: AppViewModel, mnemonic: String, firstTime: Boolean) {
    var confirmed by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState())) {
        Text("Your recovery words", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "They are your account: anyone who has them can read your messages and spend your credits. " +
                "Write them down in order and keep them offline. Without them, a lost phone is a lost account.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(16.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                mnemonic.split(" ").chunked(2).forEachIndexed { row, words ->
                    Row {
                        words.forEachIndexed { col, w ->
                            Text(
                                "${row * 2 + col + 1}. $w",
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        if (firstTime) {
            Row(
                Modifier.fillMaxWidth().toggleable(confirmed, role = Role.Checkbox) { confirmed = it },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = confirmed, onCheckedChange = null)
                Spacer(Modifier.width(12.dp))
                Text("I have written them down")
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { vm.useMnemonic(mnemonic, 0)?.let { vm.notice = it } },
                enabled = confirmed,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Continue") }
            TextButton(onClick = { vm.back() }) { Text("Back") }
        } else {
            Button(onClick = { vm.back() }, modifier = Modifier.fillMaxWidth()) { Text("Done") }
        }
    }
}

@Composable
fun ImportScreen(vm: AppViewModel) {
    var words by remember { mutableStateOf("") }
    var index by remember { mutableStateOf("0") }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState())) {
        Text("Restore a key", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = words, onValueChange = { words = it; error = null },
            label = { Text("Recovery words") }, minLines = 3, modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = index, onValueChange = { index = it.filter(Char::isDigit).take(4); error = null },
            label = { Text("Account number") },
            supportingText = { Text("0 unless you used other accounts of the same words (path m/44'/60'/0'/0/n)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(16.dp))
        Row {
            TextButton(onClick = { vm.back() }) { Text("Back") }
            Spacer(Modifier.width(8.dp).weight(1f))
            Button(onClick = { error = vm.useMnemonic(words, index.toIntOrNull() ?: 0) }) { Text("Restore") }
        }
    }
}
