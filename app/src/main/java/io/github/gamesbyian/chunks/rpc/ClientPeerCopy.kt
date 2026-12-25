package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.ServerToLocalCopy
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.net.InetAddress

/** Reads one finished job from its client and plans the same peer copy rTorrent has. Read-only. */
internal object ClientPeerCopy {
    /** Where one running job of this client takes peers. Anything the client does not state exactly is refused. */
    suspend fun source(client: TorrentClient, hash: String, label: String, host: String): RemotePeerSource {
        val job = client.torrent(hash) ?: throw ClientRefusedException("$label no longer lists this transfer.")
        val private = client.privateTorrent(hash) ?: throw ClientRefusedException("$label did not say whether this torrent is private.")
        val port = client.peerPort()?.takeIf { it in 1L..65_535L }
            ?: throw ClientRefusedException("$label did not report one exact BitTorrent listening port.")
        return RemotePeerSource(host, null, port, private,
            isActive = job.runState == ClientRunState.DOWNLOADING || job.runState == ClientRunState.SEEDING, client = label)
    }

    private fun refused(reason: String) = ServerToLocalCopy.Refused(reason)

    /** The same plan for a qBittorrent v2 or hybrid job. Its exact registration is confirmed before and after the reads. */
    suspend fun reportedPlan(
        client: QBittorrentClient, registration: QBittorrentReportedIdentity, label: String, host: String,
        addressOverride: String? = null, resolve: (String) -> List<InetAddress>
    ): ServerToLocalCopy.Plan {
        val planned = plan(client, registration.locator, label, host, addressOverride, registration.identity,
            { client.reportedTransfer(registration) }, { client.reportedPrivacy(registration) }, resolve)
        return if (client.reportedTransfer(registration) == null) refused("$label no longer lists this transfer.") else planned
    }

    suspend fun plan(
        client: TorrentClient, hash: String, label: String, host: String, addressOverride: String? = null,
        registered: TorrentIdentity? = null, transfer: suspend () -> ClientTorrent? = { client.torrent(hash) },
        privacy: suspend () -> Boolean? = { client.seedingFacts(hash)?.takeIf { it.metadataPending != true }?.isPrivate },
        resolve: (String) -> List<InetAddress>
    ): ServerToLocalCopy.Plan {
        val job = transfer() ?: return refused("$label no longer lists this transfer.")
        // A client counts only the files it was asked for, so its total alone cannot show that it holds everything.
        val files = client.reportedFiles(hash)
        if (files.isEmpty()) return refused("$label did not report this transfer's files.")
        val held = files.count { it.completedBytes == it.sizeBytes }
        if (held != files.size) return refused("$label has $held of this transfer's ${files.size} files. " +
            "It can only send what it holds, so finish the rest there first.")
        if (job.runState == ClientRunState.QUEUED) return refused("$label keeps this transfer waiting in its queue, so it cannot send it yet. " +
            "It starts when $label gives it a place.")
        val private = privacy()
            ?: return refused("$label did not say whether this torrent is private, so Chunks will not ask it for the files this way.")
        val port = client.peerPort()?.takeIf { it in 1L..65_535L }
            ?: return refused("$label did not report one exact BitTorrent listening port.")
        val size = files.sumOf { it.sizeBytes }
        val transfer = RemoteTransfer(job.hash, job.name, size, size, started = true, directory = "")
        return ServerToLocalCopy.plan(transfer, RemotePeerSource(host, null, port, private,
            isActive = job.runState == ClientRunState.SEEDING, client = label), resolve, addressOverride, registered)
    }
}
