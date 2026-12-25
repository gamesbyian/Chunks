package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind

/**
 * O013: connected aria2 and BiglyBT clients as destinations of a job Copy. Chunks holds only Add authority there, so a copy
 * is always added stopped, and a Move removes the original only after this same client still shows the copied job.
 */
internal fun stoppedCopyTargets(
    profiles: List<CombinedReadOnlyProtocolProfile>, allowed: Set<EnvironmentId>, aliasScopes: Map<EnvironmentId, String>,
    ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
): List<ProtocolMoveTarget> = profiles.filter { it.operations == null && it.addOnly != null && it.environment in allowed }
    .distinctBy { it.id }.map { profile ->
        ProtocolMoveTarget(profile.id, profile.label, aliasScopes[profile.environment],
            connectionWitness = profile.identityWitness, ownerCurrent = { ownerCurrent(profile) }, host = profile.host,
            stoppedOnly = true) { ClientOperations(sessionFirst(requireNotNull(profile.addOnly)().client)) }
    }

/**
 * An Add client binds itself to the running client process when its session is read, and BiglyBT must be told a folder by
 * name. A Copy reads the job before it adds one and leaves the folder to the client, so both are settled here.
 */
internal fun sessionFirst(client: TorrentClient): TorrentClient = object : TorrentClient by client {
    private var read = false
    override suspend fun session() = client.session().also { read = true }
    override suspend fun torrent(hash: String): ClientTorrent? {
        if (!read) session()
        return client.torrent(hash)
    }
    override suspend fun add(request: ClientAddRequest) = client.add(
        if (request.directory != null || client.kind != TorrentClientKind.BIGLYBT) request
        else request.copy(directory = client.session().defaultDownloadDirectory))
}
