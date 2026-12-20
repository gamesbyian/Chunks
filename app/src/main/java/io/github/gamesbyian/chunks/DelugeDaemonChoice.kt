package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

/** Only fills the current form. The next explicit Connect verifies the selected ID. */
@Composable
internal fun DelugeDaemonChoice(ids: List<String>, dismiss: () -> Unit, choose: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Choose a Deluge daemon") },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                item {
                    Text("This Web UI reports ${ids.size} daemon IDs. Choose one to fill the form. " +
                        "Connect again to verify the daemon. Nothing has been saved.")
                }
                items(ids, key = { it }) { id ->
                    OutlinedButton(onClick = { choose(id) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(id)
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Enter ID manually") }
        }
    )
}
