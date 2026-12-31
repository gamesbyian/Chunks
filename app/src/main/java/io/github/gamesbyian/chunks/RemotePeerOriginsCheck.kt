package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.model.peerOriginLines
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.l10n.tr

/** The read-only peer checks that this client can answer, each only when the person asks. */
@Composable
internal fun RemotePeerChecks(hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null) {
    if (client.reportsPeerDirections) RemotePeerDirectionsCheck(hash, clientLabel, current, client, copyOwner)
    if (client.reportsPeerOrigins) RemotePeerOriginsCheck(hash, clientLabel, current, client, copyOwner)
}

/** F08.11: how this transfer's peers were found, the client's DHT nodes and the bytes that passed a hash check. */
@Composable
internal fun RemotePeerOriginsCheck(
    hash: String, clientLabel: String, current: Boolean, client: TorrentClient, copyOwner: DetailCopyOwner? = null
) = RemoteDetailDiagnostic(
    hash, client, current, copyOwner,
    title = tr("remote_peer_origins_check.peer_sources_and_verified_data", "Peer sources and verified data"), button = tr("remote_peer_origins_check.check_peer_sources_and_verified_data",
        "Check peer sources and verified data"),
    progress = tr("remote_peer_origins_check.reading_peer_sources_on", "Reading peer sources on {clientLabel}…", clientLabel), unavailable = tr("remote_peer_origins_check.does_not_report_peer_sources",
        "{clientLabel} does not report peer sources.",
        clientLabel),
    failed = tr("remote_peer_origins_check.peer_sources_could_not_be_read", "Peer sources could not be read:"), copyLabel = tr("remote_peer_origins_check.copy_peer_source_check", "Copy peer source check"), tag = null
) {
    client.peerOrigins(hash)?.takeIf { it.reportsAnything }?.let {
        peerOriginLines(it, clientLabel) + tr("remote_peer_origins_check.observed",
            "Observed {outcomeTime}.",
            outcomeTime(System.currentTimeMillis()))
    }
}
