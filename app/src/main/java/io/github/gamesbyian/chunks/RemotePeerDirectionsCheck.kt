package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.model.remotePeerDirectionLines
import io.github.gamesbyian.chunks.rpc.TorrentClient

/**
 * F08.07 for a typed remote client: one read-only peer-direction read of the exact transfer, only when the person
 * asks, off the main thread, through the same signed-in client. It changes nothing and contacts no one else.
 */
@Composable
internal fun RemotePeerDirectionsCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) = RemoteDetailDiagnostic(
    hash, client, current, copyOwner,
    title = "Incoming connections", button = "Check incoming connections", repeatButton = "Check incoming connections again",
    progress = "Reading peer connections on $clientLabel…", unavailable = "$clientLabel does not report peer direction.",
    failed = "Incoming connections could not be read:", copyLabel = "Copy connection check", tag = ChunksSemantics.PROTOCOL_PEER_DIRECTIONS
) {
    client.peerDirections(hash)?.let { remotePeerDirectionLines(it, clientLabel) }
}
