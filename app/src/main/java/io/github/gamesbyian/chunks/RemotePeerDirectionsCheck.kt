package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.model.remotePeerDirectionLines
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.07 for a typed remote client: one read-only peer-direction read of the exact transfer, only when the person
 * asks, off the main thread, through the same signed-in client. It changes nothing and contacts no one else.
 */
@Composable
internal fun RemotePeerDirectionsCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) = RemoteDetailDiagnostic(
    hash, client, current, copyOwner,
    title = tr("common.incoming_connections", "Incoming connections"), button = tr("common.check_incoming_connections", "Check incoming connections"), repeatButton = tr("common.check_incoming_connections_again",
        "Check incoming connections again"),
    progress = tr("remote_peer_directions_check.reading_peer_connections_on", "Reading peer connections on {clientLabel}…", clientLabel), unavailable = tr("remote_peer_directions_check.does_not_report_peer_direction",
        "{clientLabel} does not report peer direction.",
        clientLabel),
    failed = tr("remote_peer_directions_check.incoming_connections_could_not_be_read", "Incoming connections could not be read:"), copyLabel = tr("common.copy_connection_check", "Copy connection check"), tag = ChunksSemantics.PROTOCOL_PEER_DIRECTIONS
) {
    client.peerDirections(hash)?.let { remotePeerDirectionLines(it, clientLabel) }
}
