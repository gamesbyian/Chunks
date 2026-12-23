package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.ServerToLocalCopy
import java.net.InetAddress

/** Reads one finished job from its client and plans the same peer copy rTorrent has. Read-only. */
internal object ClientPeerCopy {
    /** Where one running job of this client takes peers. Anything the client does not state exactly is refused. */
    suspend fun source(client: TorrentClient, hash: String, label: String, host: String): RemotePeerSource {
        val job = client.torrent(hash) ?: throw ClientRefusedException("$label no longer lists this transfer.")
        val private = client.privateTorrent(hash) ?: throw ClientRefusedException("$label did not say whether this torrent is private.")
        val port = client.nativeNetwork()?.listenPort?.takeIf { it in 1L..65_535L }
            ?: throw ClientRefusedException("$label did not report one exact BitTorrent listening port.")
        return RemotePeerSource(host, null, port, private,
            isActive = job.runState == ClientRunState.DOWNLOADING || job.runState == ClientRunState.SEEDING, client = label)
    }

    private fun refused(reason: String) = ServerToLocalCopy.Refused(reason)

    suspend fun plan(
        client: TorrentClient, hash: String, label: String, host: String, addressOverride: String? = null,
        resolve: (String) -> List<InetAddress>
    ): ServerToLocalCopy.Plan {
        val job = client.torrent(hash) ?: return refused("$label no longer lists this transfer.")
        // A client counts only the files it was asked for, so its total alone cannot show that it holds everything.
        val files = client.files(hash)
        if (files.isEmpty()) return refused("$label did not report this transfer's files.")
        val held = files.count { it.completedBytes == it.sizeBytes }
        if (held != files.size) return refused("$label has $held of this transfer's ${files.size} files. " +
            "It can only send what it holds, so finish the rest there first.")
        val private = client.seedingFacts(hash)?.takeIf { it.metadataPending != true }?.isPrivate
            ?: return refused("$label did not say whether this torrent is private, so Chunks will not ask it for the files this way.")
        val port = client.nativeNetwork()?.listenPort?.takeIf { it in 1L..65_535L }
            ?: return refused("$label did not report one exact BitTorrent listening port.")
        val size = files.sumOf { it.sizeBytes }
        val transfer = RemoteTransfer(job.hash, job.name, size, size, started = true, directory = "")
        return ServerToLocalCopy.plan(transfer, RemotePeerSource(host, null, port, private,
            isActive = job.runState == ClientRunState.SEEDING, client = label), resolve, addressOverride)
    }
}
