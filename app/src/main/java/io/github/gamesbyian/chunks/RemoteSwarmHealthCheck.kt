package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.11 for a client whose list read carries no swarm counts (rTorrent): one read-only read of the exact
 * transfer's swarm counts, only when the person asks, off the main thread, through the same signed-in client.
 */
@Composable
internal fun RemoteSwarmHealthCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) = RemoteDetailDiagnostic(
    hash, client, current, copyOwner,
    title = tr("remote_swarm_health_check.swarm", "Swarm"), button = tr("remote_swarm_health_check.check_swarm", "Check swarm"), repeatButton = tr("remote_swarm_health_check.check_swarm_again", "Check swarm again"),
    progress = tr("remote_swarm_health_check.reading_swarm_counts_on", "Reading swarm counts on {clientLabel}…", clientLabel), unavailable = tr("remote_swarm_health_check.does_not_report_swarm_counts",
        "{clientLabel} does not report swarm counts.",
        clientLabel),
    failed = tr("remote_swarm_health_check.swarm_counts_could_not_be_read", "Swarm counts could not be read:"), copyLabel = tr("remote_swarm_health_check.copy_swarm_check", "Copy swarm check"), tag = ChunksSemantics.PROTOCOL_SWARM_HEALTH
) {
    client.swarmHealth(hash)?.let { swarmHealthLines(it, current = true, observedAtMillis = System.currentTimeMillis()) }
}
