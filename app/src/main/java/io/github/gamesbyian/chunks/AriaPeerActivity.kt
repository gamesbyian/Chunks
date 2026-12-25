package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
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
import io.github.gamesbyian.chunks.model.remoteTrackerLines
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
    ConnectedPeerActivity(registration, torrent, ownerCurrent) { registration.peers(torrent).summary() }
}

@Composable
internal fun BiglyPeerActivity(reports: BiglyBtRpc.Reports, job: BiglyBtRpc.Job, ownerCurrent: () -> Boolean) {
    ConnectedPeerActivity(reports, job, ownerCurrent) {
        val peers = reports.peers(job)
        "BiglyBT at ${DateFormat.getDateTimeInstance().format(Date())} · ${peers.connected} connected peers. " +
            "These counts cover this client only.\nIncoming: ${peers.incoming} · Outgoing: ${peers.connected - peers.incoming}\n" +
            "Sending to you: ${peers.sending} · Receiving from you: ${peers.receiving} · µTP: ${peers.utp}"
    }
}

/** Asked once per press. Only counts of the latest announce results are shown, never a tracker address. */
@Composable
internal fun BiglyTrackerResults(reports: BiglyBtRpc.Reports, job: BiglyBtRpc.Job, ownerCurrent: () -> Boolean) {
    ConnectedPeerActivity(reports, job, ownerCurrent, TRACKER_CHECK) {
        remoteTrackerLines(reports.trackers(job), "BiglyBT").joinToString("\n")
    }
}

private class CheckWords(val check: String, val busy: String, val timeout: String, val failed: String, val copy: String)
private val PEER_CHECK = CheckWords("Check connected peers", "Checking peers…", "Peer check timed out. Refresh this transfer.",
    "Peer activity unavailable. Refresh the active transfer.", "Copy peer activity")
private val TRACKER_CHECK = CheckWords("Check tracker results", "Checking trackers…",
    "Tracker check timed out. Refresh this transfer.",
    "BiglyBT did not give complete tracker results. Refresh this transfer, or look in BiglyBT.", "Copy tracker results")

@Composable
private fun ConnectedPeerActivity(registration: Any, torrent: Any, ownerCurrent: () -> Boolean,
    words: CheckWords = PEER_CHECK, load: suspend () -> String) {
    val owner = RemoteAddPlaceCopyOwner(registration to torrent, ownerCurrent)
    key(owner.generation) {
        val scope = rememberCoroutineScope()
        val current by rememberUpdatedState(owner.current)
        var reading by remember { mutableStateOf(false) }
        var report by remember { mutableStateOf<String?>(null) }
        OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (!reading && current()) {
                reading = true
                report = null
                scope.launch {
                    try {
                        val peers = withTimeoutOrNull(39_000) { load() }
                        if (current()) report = peers ?: words.timeout
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (current()) report = words.failed
                    } finally {
                        reading = false
                    }
                }
            }
        }) { Text(if (reading) words.busy else words.check) }
        report?.let {
            val clipboard = rememberInformationClipboard(owner.generation to it, sensitive = true) {
                current() && report == it && !reading
            }
            SelectableInformation(clipboard) { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            OutlinedButton(onClick = { clipboard.copy(it) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(words.copy)
            }
        }
    }
}

private fun Aria2Rpc.PeerActivity.summary() =
    "aria2 at ${DateFormat.getDateTimeInstance().format(Date())} · $connected connected peers, including $seeds seeds. " +
        "These counts cover this client only.\nIncoming: $incoming · Outgoing: ${connected - incoming}\n" +
        "Sending to you: $sendingToUs · Receiving from you: $receivingFromUs\n" +
        "Blocking uploads to you (choking): $chokingUs · Choked by your client: $chokedByUs"
