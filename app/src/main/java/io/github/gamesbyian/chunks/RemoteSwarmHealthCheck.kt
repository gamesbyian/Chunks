package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.rpc.TorrentClient

/**
 * F08.11 for a client whose list read carries no swarm counts (rTorrent): one read-only read of the exact
 * transfer's swarm counts, only when the person asks, off the main thread, through the same signed-in client.
 */
@Composable
internal fun RemoteSwarmHealthCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) = RemoteDetailDiagnostic(
    hash, client, current, copyOwner,
    title = "Swarm", button = "Check swarm", repeatButton = "Check swarm again",
    progress = "Reading swarm counts on $clientLabel…", unavailable = "$clientLabel does not report swarm counts.",
    failed = "Swarm counts could not be read:", copyLabel = "Copy swarm check", tag = ChunksSemantics.PROTOCOL_SWARM_HEALTH
) {
    client.swarmHealth(hash)?.let { swarmHealthLines(it, current = true, observedAtMillis = System.currentTimeMillis()) }
}
