package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/** One Details registration. Never a general-purpose hash-to-GID resolver or an Add target. */
internal class Aria2LifecycleClient(
    private val read: Aria2Rpc.RegistrationRead,
    private val reviewed: Aria2Rpc.Torrent,
    private val othersMayStart: Boolean = false
) : TorrentClient, Aria2LimitOwner {
    override val kind = TorrentClientKind.ARIA2

    /** Only its removal is offered here: AriaHeldSelection and AriaPendingMetadata review the rest. */
    private val removeOnly = read.awaitsReview(reviewed)

    private val selectable = !removeOnly && reviewed.state == Aria2Rpc.State.PAUSED && read.canReadFiles(reviewed)

    /** aria2 has let go of it. It only stays in the list, until it is removed or aria2 restarts. */
    private val ended = reviewed.state == Aria2Rpc.State.COMPLETE || reviewed.state == Aria2Rpc.State.ERROR

    override val waiting = !removeOnly && reviewed.state == Aria2Rpc.State.WAITING
    val needsQueueReview = !removeOnly && reviewed.state == Aria2Rpc.State.PAUSED &&
        read.snapshot.torrents.any { it.state == Aria2Rpc.State.ACTIVE }

    override fun supportsLimits(hash: String) = hash == reviewed.infoHash && !removeOnly &&
        (waiting || reviewed.state == Aria2Rpc.State.ACTIVE || reviewed.state == Aria2Rpc.State.PAUSED)

    override suspend fun transferLimits() = read.transferLimits(reviewed)

    override suspend fun changeLimit(hash: String, before: Aria2TransferLimits, field: Aria2TransferLimit, target: Long) =
        if (!supportsLimits(hash)) ClientOperationOutcome.Refused(hash, tr("rpc.aria2_lifecycle_client.review_this_transfer_again",
            "Review this transfer again"))
        else read.changeTransferLimit(reviewed, before, field, target)

    suspend fun reviewQueue() = read.admission(reviewed)

    suspend fun pauseForSlot(approval: Aria2Admission, job: Aria2Rpc.Torrent) =
        read.pauseForSlot(reviewed, approval, job)

    suspend fun queue(hash: String, approval: Aria2Admission) {
        if (hash != reviewed.infoHash || !needsQueueReview) unsupported()
        read.changeAdmission(reviewed, approval)
    }

    override suspend fun session() = ClientSessionInfo(kind, read.snapshot.version, null,
        if (selectable) setOf(ClientCapability.START_STOP, ClientCapability.FILE_PRIORITIES, ClientCapability.REMOVE)
        else if (ended || removeOnly && reviewed.state == Aria2Rpc.State.PAUSED) setOf(ClientCapability.REMOVE)
        else if (removeOnly) emptySet()
        else if (waiting || reviewed.state in setOf(Aria2Rpc.State.ACTIVE, Aria2Rpc.State.PAUSED))
            setOf(ClientCapability.START_STOP) else emptySet(),
        if (selectable) setOf(ClientFilePriority.SKIP, ClientFilePriority.NORMAL) else emptySet())

    /** aria2 takes a new tracker on a running job but never contacts it, and does not say whether a torrent is private. */
    override val sourceKinds: Set<ClientSourceKind> get() = setOf(ClientSourceKind.TRACKER, ClientSourceKind.WEB_SEED)

    override suspend fun sources(hash: String, kind: ClientSourceKind): ClientSources {
        if (hash != reviewed.infoHash) unsupported()
        return ClientSourceText.list(read.sources(reviewed, kind), adds = false, removes = false)
    }

    override suspend fun torrents() = read.refresh().torrents.map { it.asClientTorrent() }

    override suspend fun torrent(hash: String): ClientTorrent? {
        if (hash != reviewed.infoHash) unsupported()
        val rows = read.refresh().torrents
        val current = rows.singleOrNull { it.infoHash == hash }
        if (current == null && rows.none { it.gid == reviewed.gid }) return null
        if (current == null || current.gid != reviewed.gid || current.name != reviewed.name ||
            current.reportedDirectory != reviewed.reportedDirectory) throw IOException(tr("common.aria2_registration_changed",
                "aria2 registration changed"))
        return current.asClientTorrent()
    }

    override suspend fun setStarted(hash: String, started: Boolean) {
        if (removeOnly || hash != reviewed.infoHash || kotlinx.coroutines.currentCoroutineContext()[ClientOperationWriteBoundary] == null) unsupported()
        if (waiting && !started) read.changeAdmission(reviewed, null)
        else read.change(reviewed, started, othersMayStart)
    }

    private fun unsupported(): Nothing = throw ClientRefusedException(tr("rpc.aria2_lifecycle_client.unavailable_for_this_aria2_registration",
        "Unavailable for this aria2 registration"))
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
        if (deleteData || !(selectable || ended || removeOnly && reviewed.state == Aria2Rpc.State.PAUSED) || hash != reviewed.infoHash) unsupported()
        if (ended) read.removeEnded(reviewed) else read.removePaused(reviewed)
    }
    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): Unit = unsupported()
    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean): Unit = unsupported()
    override suspend fun recheck(hash: String): Unit = unsupported()
}

internal fun Aria2Rpc.Torrent.asClientTorrent() = ClientTorrent(infoHash, name, when (state) {
    Aria2Rpc.State.ACTIVE -> if (seeder == true) ClientRunState.SEEDING else ClientRunState.DOWNLOADING
    Aria2Rpc.State.PAUSED -> ClientRunState.STOPPED
    Aria2Rpc.State.WAITING -> ClientRunState.QUEUED
    Aria2Rpc.State.ERROR -> ClientRunState.ERROR
    else -> ClientRunState.UNKNOWN
}, totalBytes, completedBytes, downloadBytesPerSecond, uploadBytesPerSecond, reportedDirectory)
