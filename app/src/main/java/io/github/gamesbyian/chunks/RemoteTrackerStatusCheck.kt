package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.model.latestTrackerLines
import io.github.gamesbyian.chunks.model.remoteTrackerLines
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.12 for a typed remote client: one read-only read of the exact transfer's tracker outcomes, only when the
 * person asks, off the main thread, through the same signed-in client. It sends no announce and changes nothing.
 */
@Composable
internal fun RemoteTrackerStatusCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) = RemoteDetailDiagnostic(
    hash, client, current, copyOwner,
    title = tr("remote_tracker_status_check.tracker_results", "Tracker results"), button = tr("remote_tracker_status_check.check_trackers", "Check trackers"), repeatButton = tr("remote_tracker_status_check.check_trackers_again",
        "Check trackers again"),
    progress = tr("remote_tracker_status_check.reading_tracker_results_on", "Reading tracker results on {clientLabel}…", clientLabel), unavailable = tr("remote_tracker_status_check.does_not_report_tracker_results",
        "{clientLabel} does not report tracker results.",
        clientLabel),
    failed = tr("remote_tracker_status_check.tracker_results_could_not_be_read", "Tracker results could not be read:"), copyLabel = tr("remote_tracker_status_check.copy_tracker_check", "Copy tracker check"), tag = ChunksSemantics.PROTOCOL_TRACKER_STATUS
) {
    client.trackerStatus(hash)?.let { remoteTrackerLines(it, clientLabel) }
        ?: client.latestTrackerAnnounce(hash)?.let { latestTrackerLines(it, clientLabel) }
}
