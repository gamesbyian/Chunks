package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun AriaPeerActivity(
    registration: Aria2Rpc.RegistrationRead, torrent: Aria2Rpc.Torrent, ownerCurrent: () -> Boolean
) {
    key(registration, torrent) {
        val scope = rememberCoroutineScope()
        val current by rememberUpdatedState(ownerCurrent)
        var reading by remember { mutableStateOf(false) }
        var report by remember { mutableStateOf<String?>(null) }
        OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (!reading && current()) {
                reading = true
                report = null
                scope.launch {
                    try {
                        val peers = withTimeoutOrNull(39_000) { registration.peers(torrent) }
                        if (current()) report = peers?.summary() ?: "Peer check timed out. Refresh this transfer."
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (current()) report = "Peer activity unavailable. Refresh the active transfer."
                    } finally {
                        reading = false
                    }
                }
            }
        }) { Text(if (reading) "Checking peers…" else "Check connected peers") }
        report?.let {
            SelectionContainer { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}

private fun Aria2Rpc.PeerActivity.summary() =
    "aria2 at ${DateFormat.getDateTimeInstance().format(Date())} · $connected connected peers, including $seeds seeds. " +
        "These counts cover this client only.\nIncoming: $incoming · Outgoing: ${connected - incoming}\n" +
        "Sending to you: $sendingToUs · Receiving from you: $receivingFromUs\n" +
        "Blocking uploads to you (choking): $chokingUs · Choked by your client: $chokedByUs"
