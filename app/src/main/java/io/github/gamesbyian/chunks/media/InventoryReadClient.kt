package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A list-only view of a client that has no typed command client (aria2), built from the same authenticated, identity-checked
 * read-only inventory as Transfers. It can only read. Completion handoffs use it to notice finished transfers; every other
 * call is refused.
 */
internal class InventoryReadClient(
    override val kind: TorrentClientKind,
    private val traffic: suspend () -> io.github.gamesbyian.chunks.rpc.ClientTrafficTotals? = { null },
    private val byJob: suspend () -> io.github.gamesbyian.chunks.rpc.ClientJobTraffic? = { null },
    /** Exact reads for a client whose list does not say where each payload is (rTorrent). */
    private val exact: (suspend (String) -> ClientTorrent?)? = null,
    private val exactFiles: (suspend (String) -> List<ClientFile>)? = null,
    private val exactLabels: (suspend (String) -> List<io.github.gamesbyian.chunks.rpc.ClientLabelField>?)? = null,
    private val read: suspend () -> List<UnifiedTransferObservation>
) : TorrentClient {
    override suspend fun torrents(): List<ClientTorrent> = read().mapNotNull(::row)

    override suspend fun torrent(hash: String): ClientTorrent? =
        if (exact != null) exact.invoke(hash) else torrents().firstOrNull { it.hash == hash }
    override suspend fun trafficTotals() = traffic()
    override suspend fun jobTraffic() = byJob()
    override suspend fun labels(hash: String) = exactLabels?.invoke(hash)
    override suspend fun session(): ClientSessionInfo = refuse()
    override suspend fun files(hash: String): List<ClientFile> = (exactFiles ?: refuse())(hash)
    override suspend fun add(request: ClientAddRequest): Unit = refuse()
    override suspend fun setStarted(hash: String, started: Boolean): Unit = refuse()
    override suspend fun remove(hash: String, deleteData: Boolean): Unit = refuse()
    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): Unit = refuse()
    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean): Unit = refuse()
    override suspend fun recheck(hash: String): Unit = refuse()

    private fun refuse(): Nothing = throw ClientRefusedException(tr("media.inventory_read_client.this_client_is_read_here_only",
        "This client is read here only"))

    companion object {
        /** A transfer still waiting for its metadata is left out: its name, size and files are not known yet. */
        fun row(t: UnifiedTransferObservation): ClientTorrent? {
            if (t.metadataPending == true) return null
            val size = t.sizeBytes?.takeIf { it > 0 }
            val complete = size != null && t.progressPpm == 1_000_000
            val state = when {
                t.hasError -> ClientRunState.ERROR
                complete && t.started == true -> ClientRunState.SEEDING
                complete -> ClientRunState.STOPPED
                t.started == true -> ClientRunState.DOWNLOADING
                else -> ClientRunState.STOPPED
            }
            return ClientTorrent(t.key.infoHash, t.originalName, state, size, if (complete) size else null,
                t.downloadBytesPerSecond, t.uploadBytesPerSecond, t.reportedSaveFolder)
        }
    }
}
