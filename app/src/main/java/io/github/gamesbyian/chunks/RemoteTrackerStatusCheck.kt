package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.model.latestTrackerLines
import io.github.gamesbyian.chunks.model.remoteTrackerLines
import io.github.gamesbyian.chunks.rpc.TorrentClient

/**
 * F08.12 for a typed remote client: one read-only read of the exact transfer's tracker outcomes, only when the
 * person asks, off the main thread, through the same signed-in client. It sends no announce and changes nothing.
 */
@Composable
internal fun RemoteTrackerStatusCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) = RemoteDetailDiagnostic(
    hash, client, current, copyOwner,
    title = "Tracker results", button = "Check trackers", repeatButton = "Check trackers again",
    progress = "Reading tracker results on $clientLabel…", unavailable = "$clientLabel does not report tracker results.",
    failed = "Tracker results could not be read:", copyLabel = "Copy tracker check", tag = ChunksSemantics.PROTOCOL_TRACKER_STATUS
) {
    client.trackerStatus(hash)?.let { remoteTrackerLines(it, clientLabel) }
        ?: client.latestTrackerAnnounce(hash)?.let { latestTrackerLines(it, clientLabel) }
}
