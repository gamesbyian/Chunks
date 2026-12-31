package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One v2 or hybrid qBittorrent job, seen by the panels and checked workflows that take a client and a 40-digit hash.
 * qBittorrent addresses such a job by a shortened v2 hash, which could later name another job, so every read of it is
 * kept only while the exact [registration] is present before and after, and every change is sent only while it is.
 * Commands with their own verified route for these jobs (Start, Stop, Remove, folders, priorities) are refused here.
 */
internal class QBittorrentRegisteredView(
    private val client: QBittorrentClient, val registration: QBittorrentReportedIdentity
) : TorrentClient, AssignedClientLabels {
    private val locator = registration.locator
    override val actionEnvironment get() = client.actionEnvironment
    private class Changed : IOException(tr("rpc.q_bittorrent_registered_view.qbittorrent_no_longer_lists_this_exact_transfer",
        "qBittorrent no longer lists this exact transfer"))

    private fun own(hash: String) { if (!hash.equals(locator, ignoreCase = true)) throw Changed() }

    private suspend fun <T> read(hash: String, block: suspend () -> T): T {
        own(hash)
        if (!client.registered(registration)) throw Changed()
        return block().also { if (!client.registered(registration)) throw Changed() }
    }

    private suspend fun write(hash: String, block: suspend () -> Unit) {
        own(hash)
        if (!client.registered(registration)) throw ClientRefusedException(tr("rpc.q_bittorrent_registered_view.the_transfer_changed_nothing_was_sent",
            "The transfer changed. Nothing was sent"))
        block()
    }

    override val kind get() = client.kind
    override suspend fun session() = client.session()
    override suspend fun torrents() = client.torrents()
    override suspend fun torrent(hash: String) =
        if (hash.equals(locator, ignoreCase = true)) client.reportedTransfer(registration) else client.torrent(hash)
    /** Other jobs' files are read only to find a shared name before a rename. */
    override suspend fun files(hash: String) =
        if (hash.equals(locator, ignoreCase = true)) read(hash) { client.files(hash) } else client.files(hash)

    override suspend fun metainfo(hash: String) = read(hash) { client.metainfo(hash) }

    override suspend fun privateTorrent(hash: String): Boolean? { own(hash); return client.reportedPrivacy(registration) }

    override val reportsPeerDirections get() = client.reportsPeerDirections
    override suspend fun peerDirections(hash: String) = read(hash) { client.peerDirections(hash) }
    override val supportsPeerAdd get() = client.supportsPeerAdd
    override suspend fun addPeer(hash: String, address: String, port: Int) = write(hash) { client.addPeer(hash, address, port) }
    override suspend fun connectedPeers(hash: String) = read(hash) { client.connectedPeers(hash) }
    override val supportsPeerBans get() = client.supportsPeerBans
    override suspend fun bannedPeerAddresses() = client.bannedPeerAddresses()
    override suspend fun banPeerAddress(address: String) = client.banPeerAddress(address)
    override suspend fun unbanPeerAddress(address: String) = client.unbanPeerAddress(address)

    override val reportsPeerOrigins get() = client.reportsPeerOrigins
    override suspend fun peerOrigins(hash: String) = read(hash) { client.peerOrigins(hash) }
    override val reportsTrackerStatus get() = client.reportsTrackerStatus
    override suspend fun trackerStatus(hash: String) = read(hash) { client.trackerStatus(hash) }
    override suspend fun freeSpaceFor(hash: String) = read(hash) { client.reportedTransfer(registration)?.let { client.freeSpaceOf(it) } }
    override val reportsLabels get() = client.reportsLabels
    override suspend fun labels(hash: String) = read(hash) { client.labels(hash) }
    override suspend fun assignedLabelValues(hash: String, word: String) = read(hash) { client.assignedLabelValues(hash, word) }
    override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) =
        write(hash) { client.changeLabel(hash, fresh, label, on) }
    override val sourceKinds get() = client.sourceKinds
    override suspend fun sources(hash: String, kind: ClientSourceKind) = read(hash) { client.sources(hash, kind) }
    override suspend fun changeSource(
        hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?
    ) = write(hash) { client.changeSource(hash, kind, fresh, add, remove) }

    override val renamesFiles get() = client.renamesFiles
    override suspend fun renameProblem() = client.renameProblem()
    override suspend fun showsOnlyFirst(existing: String, absent: String) = client.showsOnlyFirst(existing, absent)
    override suspend fun rename(hash: String, change: ClientRename) = write(hash) { client.rename(hash, change) }

    private fun elsewhere(): Nothing = throw ClientRefusedException(tr("rpc.q_bittorrent_registered_view.this_transfer_has_its_own_verified_control",
        "This transfer has its own verified control for that"))
    override suspend fun add(request: ClientAddRequest) = elsewhere()
    override suspend fun setStarted(hash: String, started: Boolean) = elsewhere()
    override suspend fun remove(hash: String, deleteData: Boolean) = elsewhere()
    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = elsewhere()
    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = elsewhere()
    /** qBittorrent reads every downloaded byte again. A stopped job is stopped again afterwards. */
    override suspend fun recheck(hash: String) = write(hash) { client.recheck(hash) }

    /** Qualified by a fresh read of this exact registration before and after the one request. */
    suspend fun checkFiles(): ClientOperationOutcome = ClientOperations(this).recheck(locator).under(registration.receiptHash)

    /**
     * qBittorrent moves this job's files to [directory]. The folder is part of [registration], so the result is read from
     * the job with the same complete identity and added time, wherever it is now.
     */
    suspend fun moveFiles(directory: String): ClientOperationOutcome {
        val moving = object : TorrentClient by this {
            override suspend fun torrent(hash: String): ClientTorrent? {
                own(hash)
                return client.torrents().singleOrNull { row -> row.reportedBep52?.let {
                    it.locator == locator && it.identity == registration.identity && it.addedSeconds == registration.addedSeconds } == true }
            }
            override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) =
                write(hash) { client.setLocation(hash, directory, moveData) }
        }
        return ClientOperations(moving).setLocation(locator, directory, moveData = true).under(registration.receiptHash)
    }

    suspend fun reviewSequence(firstLast: Boolean) = client.reviewReportedSequence(registration, firstLast)

    /** The shared rename workflow, answered under this job's complete identity. */
    suspend fun renameFiles(reviewed: List<ClientFile>, changes: List<ClientRename>): ClientOperationOutcome =
        ClientOperations(this).rename(locator, reviewed, changes).under(registration.receiptHash)
}
