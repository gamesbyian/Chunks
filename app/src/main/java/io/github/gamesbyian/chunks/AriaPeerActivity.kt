package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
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
import io.github.gamesbyian.chunks.l10n.tr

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
        tr("aria_peer_activity.biglybt_at_connected_peers_these_counts_cover",
            "BiglyBT at {getDateTimeInstanceFormat} · {connected} connected peers. These counts cover this client only.\nIncoming: " +
            "{incoming} · Outgoing: {connected2}\nSending to you: {sending} · Receiving from you: {receiving} · µTP: {utp}",
            DateFormat.getDateTimeInstance().format(Date()), peers.connected, peers.incoming, peers.connected - peers.incoming, peers.sending, peers.receiving, peers.utp)
    }
}

@Composable
private fun ConnectedPeerActivity(registration: Any, torrent: Any, ownerCurrent: () -> Boolean, load: suspend () -> String) {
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
                        if (current()) report = peers ?: tr("aria_peer_activity.peer_check_timed_out_refresh_this_transfer",
                            "Peer check timed out. Refresh this transfer.")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (current()) report = tr("aria_peer_activity.peer_activity_unavailable_refresh_the_active_transfer",
                            "Peer activity unavailable. Refresh the active transfer.")
                    } finally {
                        reading = false
                    }
                }
            }
        }) { Text(if (reading) tr("aria_peer_activity.checking_peers", "Checking peers…") else tr("aria_peer_activity.check_connected_peers", "Check connected peers")) }
        report?.let {
            val clipboard = rememberInformationClipboard(owner.generation to it, sensitive = true) {
                current() && report == it && !reading
            }
            SelectableInformation(clipboard) { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            OutlinedButton(onClick = { clipboard.copy(it) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("aria_peer_activity.copy_peer_activity", "Copy peer activity"))
            }
        }
    }
}

private fun Aria2Rpc.PeerActivity.summary() =
    tr("aria_peer_activity.aria2_at_connected_peers_including_seeds_these",
        "aria2 at {getDateTimeInstanceFormat} · {connected} connected peers, including {seeds} seeds. These counts cover this client " +
        "only.\nIncoming: {incoming} · Outgoing: {connected2}\nSending to you: {sendingToUs} · Receiving from you: " +
        "{receivingFromUs}\nBlocking uploads to you (choking): {chokingUs} · Choked by your client: {chokedByUs}",
        DateFormat.getDateTimeInstance().format(Date()), connected, seeds, incoming, connected - incoming, sendingToUs, receivingFromUs, chokingUs, chokedByUs)
