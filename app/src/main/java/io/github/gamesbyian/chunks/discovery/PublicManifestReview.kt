package io.github.gamesbyian.chunks.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.ExternalAddSource
import io.github.gamesbyian.chunks.create.PublicShareManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PublicManifestReview(gate: DiscoveryGate, onReview: (ExternalAddSource) -> Unit) {
    var permission by remember(gate) { mutableStateOf<DiscoveryGate.Ticket?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(modifier = button, onClick = { permission = gate.begin() }) {
        Text("Read a shared JSON collection")
    }
    val ticket = permission?.takeIf(gate::stillAllowed) ?: return
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var text by remember(ticket) { mutableStateOf("") }
    var reading by remember(ticket) { mutableStateOf(false) }
    var error by remember(ticket) { mutableStateOf<String?>(null) }
    var rows by remember(ticket) { mutableStateOf<List<PublicShareManifest.Preview>?>(null) }
    fun current() = permission === ticket && gate.stillAllowed(ticket) &&
        !DiscoveryResults.changingEnabled.value && lifecycle.currentState == Lifecycle.State.RESUMED
    val entries = rows
    AlertDialog(onDismissRequest = { permission = null }, title = { Text("Shared collection") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (entries == null) {
                Text("Paste a Chunks public share JSON export with up to 32 entries. Reading it stays offline and saves nothing.")
                OutlinedTextField(text, {
                    text = it.takeIf { value -> value.length <= PublicShareManifest.MAX_INPUT }.orEmpty()
                    error = if (it.length > PublicShareManifest.MAX_INPUT) "Collection too large." else null
                }, enabled = !reading, maxLines = 5, label = { Text("Public share JSON") },
                    modifier = Modifier.fillMaxWidth())
                error?.let { Text(it) }
            } else {
                Text("Sender, contents and availability are unverified. Confirm the complete hash with the sender before adding.")
                entries.forEachIndexed { index, item ->
                    HorizontalDivider()
                    Text("Item ${index + 1} of ${entries.size}")
                    Text(item.title, style = MaterialTheme.typography.titleMedium)
                    if (item.description.isNotEmpty()) Text(item.description)
                    Text(item.magnet)
                    OutlinedButton(modifier = button, onClick = {
                        gate.publishIfAllowed(ticket) {
                            if (current() && rows === entries) {
                                permission = null
                                onReview(ExternalAddSource.Magnet(item.magnet))
                            }
                        }
                    }) { Text("Review item ${index + 1} in Add") }
                }
            }
        }
    }, confirmButton = {
        if (entries == null) TextButton(modifier = button, enabled = !reading && text.isNotEmpty(), onClick = {
            if (!current() || reading) return@TextButton
            val input = text
            reading = true
            error = null
            scope.launch {
                try {
                    val parsed = withContext(Dispatchers.Default) { PublicShareManifest.previews(input) }
                    if (current() && text == input) {
                        rows = parsed
                        if (parsed == null) error = "Could not read a complete Chunks collection. Check the original export."
                    }
                } finally { reading = false }
            }
        }) { Text(if (reading) "Reading…" else "Read offline") }
    }, dismissButton = {
        TextButton(modifier = button, onClick = { permission = null }) { Text("Close") }
    })
}
