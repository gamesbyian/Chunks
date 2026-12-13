package io.github.gamesbyian.chunks.rpc

import java.io.IOException

/** One Details registration. Never a general-purpose hash-to-GID resolver or an Add target. */
internal class Aria2LifecycleClient(
    private val read: Aria2Rpc.RegistrationRead,
    private val reviewed: Aria2Rpc.Torrent
) : TorrentClient {
    override val kind = TorrentClientKind.ARIA2

    private val selectable = reviewed.state == Aria2Rpc.State.PAUSED && read.canReadFiles(reviewed)

    override suspend fun session() = ClientSessionInfo(kind, read.snapshot.version, null,
        if (selectable) setOf(ClientCapability.START_STOP, ClientCapability.FILE_PRIORITIES, ClientCapability.REMOVE)
        else if (reviewed.state in setOf(Aria2Rpc.State.ACTIVE, Aria2Rpc.State.PAUSED))
            setOf(ClientCapability.START_STOP) else emptySet(),
        if (selectable) setOf(ClientFilePriority.SKIP, ClientFilePriority.NORMAL) else emptySet())

    private fun observed(row: Aria2Rpc.Torrent) = ClientTorrent(row.infoHash, row.name, when (row.state) {
        Aria2Rpc.State.ACTIVE -> if (row.seeder == true) ClientRunState.SEEDING else ClientRunState.DOWNLOADING
        Aria2Rpc.State.PAUSED -> ClientRunState.STOPPED
        Aria2Rpc.State.WAITING -> ClientRunState.QUEUED
        Aria2Rpc.State.ERROR -> ClientRunState.ERROR
        else -> ClientRunState.UNKNOWN
    }, row.totalBytes, row.completedBytes, row.downloadBytesPerSecond, row.uploadBytesPerSecond, row.reportedDirectory)

    override suspend fun torrents() = read.refresh().torrents.map(::observed)

    override suspend fun torrent(hash: String): ClientTorrent? {
        if (hash != reviewed.infoHash) unsupported()
        val rows = read.refresh().torrents
        val current = rows.singleOrNull { it.infoHash == hash }
        if (current == null && rows.none { it.gid == reviewed.gid }) return null
        if (current == null || current.gid != reviewed.gid || current.name != reviewed.name ||
            current.reportedDirectory != reviewed.reportedDirectory) throw IOException("aria2 registration changed")
        return observed(current)
    }

    override suspend fun setStarted(hash: String, started: Boolean) {
        if (hash != reviewed.infoHash || kotlinx.coroutines.currentCoroutineContext()[ClientOperationWriteBoundary] == null) unsupported()
        read.change(reviewed, started)
    }

    private fun unsupported(): Nothing = throw ClientRefusedException("Unavailable for this aria2 registration")
    override suspend fun files(hash: String): List<ClientFile> {
        if (!selectable || hash != reviewed.infoHash) unsupported()
        return read.selection(reviewed)
    }

    override suspend fun setFilePriorities(
        hash: String, priorities: Map<Int, ClientFilePriority>, validateSnapshot: (List<ClientFile>) -> Boolean
    ) {
        if (!selectable || hash != reviewed.infoHash ||
            kotlinx.coroutines.currentCoroutineContext()[ClientOperationWriteBoundary] == null) unsupported()
        read.select(reviewed, priorities, validateSnapshot)
    }

    override suspend fun add(request: ClientAddRequest): Unit = unsupported()
    override suspend fun remove(hash: String, deleteData: Boolean) {
        if (deleteData || !selectable || hash != reviewed.infoHash) unsupported()
        read.removePaused(reviewed)
    }
    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): Unit = unsupported()
    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean): Unit = unsupported()
    override suspend fun recheck(hash: String): Unit = unsupported()
}
