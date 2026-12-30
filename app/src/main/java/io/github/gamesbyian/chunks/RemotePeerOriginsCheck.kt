package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.model.peerOriginLines
import io.github.gamesbyian.chunks.rpc.TorrentClient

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
    title = "Peer sources and verified data", button = "Check peer sources and verified data",
    progress = "Reading peer sources on $clientLabel…", unavailable = "$clientLabel does not report peer sources.",
    failed = "Peer sources could not be read:", copyLabel = "Copy peer source check", tag = null
) {
    client.peerOrigins(hash)?.takeIf { it.reportsAnything }?.let {
        peerOriginLines(it, clientLabel) + "Observed ${outcomeTime(System.currentTimeMillis())}."
    }
}
