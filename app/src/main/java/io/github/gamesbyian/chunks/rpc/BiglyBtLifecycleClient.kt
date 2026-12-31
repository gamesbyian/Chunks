package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.currentCoroutineContext
import io.github.gamesbyian.chunks.l10n.tr

/** Details only. A torrent-start reply alone cannot establish that the plugin restarted anything. */
internal class BiglyBtLifecycleClient(
    private val reports: BiglyBtRpc.Reports,
    private val target: BiglyBtRpc.Job
) : TorrentClient {
    override val kind = TorrentClientKind.BIGLYBT
    private val hash = requireNotNull(target.catalogIdentity?.v1)

    override suspend fun session() = ClientSessionInfo(kind, reports.snapshot.engineVersion, null,
        buildSet {
            if (reports.snapshot.permitsRunControl(target)) {
                add(ClientCapability.START_STOP)
            } else if (reports.snapshot.permitsRestart(target)) add(ClientCapability.START_STOP)
            if (target.notRunning) add(ClientCapability.RECHECK)
            if (reports.snapshot.permitsRemoval(target)) {
                add(ClientCapability.REMOVE)
                add(ClientCapability.REMOVE_WITH_DATA)
            }
            if (reports.snapshot.permitsRunControl(target)) add(ClientCapability.SET_LOCATION)
            if (reports.snapshot.instance != null) add(ClientCapability.EXPORT_JOB)
            if (reports.snapshot.permitsPriorities(target)) add(ClientCapability.FILE_PRIORITIES)
        }, buildSet {
            add(ClientFilePriority.LOW)
            add(ClientFilePriority.NORMAL)
            add(ClientFilePriority.HIGH)
            if (target.splitPosition == null) add(ClientFilePriority.SKIP)
        })

    override suspend fun torrent(hash: String): ClientTorrent? {
        if (this.hash != hash) unsupported()
        // A file check can move the job to the other queue. Without queue control here, other jobs may also be running.
        val wholeQueue = !rechecked && reports.snapshot.settled(target)
        val row = (if (wholeQueue) reports.refreshOrAbsent(target) else reports.observe(target)) ?: return null
        // A recheck can discover missing pieces. Never confirm a seed Start from a download.
        val observed = if (target.wholeSeed && (!row.wholeSeed || row.lifecycleState == ClientRunState.DOWNLOADING))
            ClientRunState.UNKNOWN else row.lifecycleState
        return ClientTorrent(hash, row.name, observed, row.totalBytes,
            row.selectedCompletedBytes.takeIf { row.selectedBytes == row.totalBytes },
            row.downloadBytesPerSecond, row.uploadBytesPerSecond, row.reportedDirectory,
            stoppedByError = row.stoppedByError)
    }

    @Volatile private var rechecked = false

    /** Names and folders of this job laid out like other clients report them. Null when they cannot be changed now. */
    fun folders(): BiglyBtFolderView? =
        if (reports.snapshot.permitsRunControl(target)) BiglyBtFolderView(this, reports, target) else null

    override val supportsAnnounce get() = true
    override suspend fun reannounce(hash: String) {
        if (this.hash != hash) unsupported()
        reports.reannounce(target)
    }

    override val reportsPeerOrigins get() = true
    override suspend fun peerOrigins(hash: String) = if (this.hash == hash) reports.peerOrigins(target) else null

    override val reportsTrackerStatus get() = true
    override suspend fun trackerStatus(hash: String) = if (this.hash == hash) reports.trackerStatus(target) else null
    override suspend fun connectedPeerCount(hash: String) = if (this.hash == hash) reports.connectedPeers(target) else null
    override suspend fun checkingData(hash: String) =
        if (this.hash == hash) reports.observe(target)?.let { it.lifecycleState == ClientRunState.CHECKING } else null
    override suspend fun freeSpaceFor(hash: String) = if (this.hash == hash) reports.freeSpace(target) else null

    /** XMWebUI adds a tracker but has no way to remove one or to change web seeds. It shows every tracker in one tier. */
    override val sourceKinds: Set<ClientSourceKind> get() = ClientSourceKind.entries.toSet()
    override suspend fun sources(hash: String, kind: ClientSourceKind): ClientSources {
        if (this.hash != hash) unsupported()
        // XMWebUI clears both limits of a transfer in the same edit, so one that has a limit keeps its trackers.
        return ClientSourceText.list(reports.sources(target, kind),
            adds = kind == ClientSourceKind.TRACKER && target.bothRateLimitsOff, removes = false)
    }
    /** BiglyBT's own magnet of this public job, read twice with its registration unchanged. */
    override suspend fun transferSource(hash: String): ClientAddSource? {
        if (this.hash != hash) unsupported()
        return try { reports.snapshotMagnet(target) }
            catch (_: IllegalArgumentException) { null }
            catch (_: org.json.JSONException) { null }
    }

    /** The inventory holds public torrents only, and every read here checks that again. */
    override suspend fun privateTorrent(hash: String): Boolean? = if (this.hash == hash && reports.observe(target) != null) false else null
    override suspend fun changeSource(hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?) {
        if (this.hash != hash || kind != ClientSourceKind.TRACKER || add == null || remove != null || !fresh.adds) unsupported()
        reports.addTracker(target, add)
    }

    override suspend fun setStarted(hash: String, started: Boolean) {
        if (this.hash != hash || currentCoroutineContext()[ClientOperationWriteBoundary] == null ||
            currentCoroutineContext()[RemoteWriteOwnerFence] == null) unsupported()
        reports.change(target, started)
    }

    val waitingSeed get() = target.readySeed

    fun rateLimitsBlockSelection(hash: String) = this.hash == hash &&
        target.lifecycleState == ClientRunState.STOPPED && !target.bothRateLimitsOff

    fun sequential(hash: String): Boolean? = target.sequential.takeIf {
        this.hash == hash && reports.snapshot.permitsSequential(target)
    }

    suspend fun changeSequential(hash: String, desired: Boolean): ClientOperationOutcome =
        if (sequential(hash) == !desired) reports.changeSequential(target, desired)
        else ClientOperationOutcome.Refused(hash, tr("common.unavailable_for_this_biglybt_registration",
            "Unavailable for this BiglyBT registration"))

    private fun unsupported(): Nothing = throw ClientRefusedException(tr("common.unavailable_for_this_biglybt_registration",
        "Unavailable for this BiglyBT registration"))
    override suspend fun torrents(): List<ClientTorrent> = unsupported()
    override suspend fun files(hash: String): List<ClientFile> =
        if (this.hash == hash) reports.priorities(target) else unsupported()

    override suspend fun reportedFiles(hash: String): List<ClientFile> =
        if (this.hash == hash) reports.reportedFiles(target) else unsupported()
    override suspend fun peerPort(): Long? = reports.peerPort()

    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>,
        validateSnapshot: (List<ClientFile>) -> Boolean) {
        if (this.hash != hash) unsupported()
        reports.prioritize(target, priorities.toMap(), validateSnapshot)
    }
    override suspend fun add(request: ClientAddRequest): Unit = unsupported()
    override suspend fun remove(hash: String, deleteData: Boolean) {
        if (this.hash != hash) unsupported()
        reports.removeStopped(target, deleteData)
    }
    override val payloadInventory: TorrentClient get() = reports.payloadInventory()
    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): Unit = unsupported()
    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean): Unit = unsupported()
    override suspend fun recheck(hash: String) {
        if (this.hash != hash || !target.notRunning) unsupported()
        rechecked = true
        reports.recheck(target)
    }
}

// The plugin folds STOPPING and ERROR into status 0, and READY into queued.
// Require the native state in addition to the normalized Transmission-like status.
internal val BiglyBtRpc.Job.lifecycleState: ClientRunState get() = when {
    hasError == true -> ClientRunState.ERROR
    hasError != false -> ClientRunState.UNKNOWN
    reportedStatus == 0 && nativeState == 70 -> ClientRunState.STOPPED
    reportedStatus == 4 && nativeState == 50 -> ClientRunState.DOWNLOADING
    reportedStatus == 6 && nativeState == 60 -> ClientRunState.SEEDING
    reportedStatus == 2 && nativeState == 30 -> ClientRunState.CHECKING
    readySeed -> ClientRunState.QUEUED
    reportedStatus in setOf(3, 5) && nativeState == 75 -> ClientRunState.QUEUED
    else -> ClientRunState.UNKNOWN
}

internal val BiglyBtRpc.Job.stoppedByError: Boolean get() = hasError == true && reportedStatus == 0 && nativeState == 100

internal val BiglyBtRpc.Job.notRunning: Boolean get() = lifecycleState == ClientRunState.STOPPED || stoppedByError

/** A download that an error stopped can be started again while no other job runs, so it takes no other job's place. */
internal fun BiglyBtRpc.Snapshot.permitsRestart(target: BiglyBtRpc.Job): Boolean =
    instance != null && target.stoppedByError && !target.wholeSeed && jobs.any { it === target } && jobs.all { job ->
        job.forced == false && job.catalogIdentity?.v1 != null && job.registeredAt != null && job.reportedDirectory != null &&
            (job === target || job.lifecycleState == ClientRunState.STOPPED)
    }

/**
 * Every other job is stopped and in a known place, so a command here can be checked against the whole queue. Otherwise
 * the other jobs move by themselves, and only this exact registration is checked.
 */
internal fun BiglyBtRpc.Snapshot.settled(target: BiglyBtRpc.Job): Boolean =
    settledRunControl(target) || settledSelection(target) || settledSequential(target) || permitsRestart(target)

private fun BiglyBtRpc.Snapshot.registered(target: BiglyBtRpc.Job): Boolean =
    instance != null && jobs.any { it === target } && target.forced == false && target.catalogIdentity?.v1 != null &&
        target.registeredAt != null && target.reportedDirectory != null && (target.selectedBytes ?: 0) > 0 &&
        target.selectedCompletedBytes != null

/** This job alone is fully identified. BiglyBT keeps deciding about the others, and may start one that waits. */
private fun BiglyBtRpc.Snapshot.identified(target: BiglyBtRpc.Job): Boolean =
    registered(target) && target.lifecycleState in setOf(ClientRunState.STOPPED,
            ClientRunState.DOWNLOADING, ClientRunState.SEEDING, ClientRunState.QUEUED)

/** A partial selection is allowed; its selected files must still be incomplete. */
internal fun BiglyBtRpc.Snapshot.permitsLifecycle(target: BiglyBtRpc.Job): Boolean =
    settledRoster(target) && target.selectedBytes?.let { selected ->
        selected in 1..(target.totalBytes ?: 0) &&
            target.selectedCompletedBytes?.let { it in 0 until selected } == true
    } == true

/** Ordering cannot change the selection that determines the native queue group. */
internal fun BiglyBtRpc.Snapshot.permitsSequential(target: BiglyBtRpc.Job): Boolean = settledSequential(target) ||
    identified(target) && target.bothRateLimitsOff && !target.wholeSeed && target.lifecycleState == ClientRunState.STOPPED

private fun BiglyBtRpc.Snapshot.settledSequential(target: BiglyBtRpc.Job): Boolean {
    if (!target.bothRateLimitsOff || target.lifecycleState != ClientRunState.STOPPED) return false
    if (target.splitPosition == null) return permitsLifecycle(target)
    // The catalog assigns splitPosition only for two contiguous, fully selected groups.
    return !target.wholeSeed && settledRoster(target, split = true)
}

/** A mixed download may change priority bands without changing its queue group. */
internal fun BiglyBtRpc.Snapshot.permitsPriorities(target: BiglyBtRpc.Job): Boolean =
    if (target.splitPosition == null) permitsSelection(target) else permitsSequential(target)

/** Wanted files and priorities of one stopped job, even when its selected files are complete. */
internal fun BiglyBtRpc.Snapshot.permitsSelection(target: BiglyBtRpc.Job): Boolean = settledSelection(target) ||
    identified(target) && target.bothRateLimitsOff && target.lifecycleState == ClientRunState.STOPPED

private fun BiglyBtRpc.Snapshot.settledSelection(target: BiglyBtRpc.Job): Boolean =
    target.bothRateLimitsOff && settledRoster(target) && target.lifecycleState == ClientRunState.STOPPED &&
        target.selectedBytes?.let { it in 0..(target.totalBytes ?: -1) } == true

internal val BiglyBtRpc.Job.wholeSeed: Boolean get() =
    totalBytes != null && totalBytes > 0 && selectedBytes == totalBytes && selectedCompletedBytes == totalBytes

internal val BiglyBtRpc.Job.readySeed: Boolean get() =
    wholeSeed && hasError == false && reportedStatus == 5 && nativeState == 40

/** XMWebUI numbers downloads and seeds separately. Only full selections have an unambiguous group. */
internal fun hasSeparateBiglyQueues(jobs: List<BiglyBtRpc.Job>): Boolean {
    if (jobs.any { it.totalBytes == null || it.totalBytes <= 0L || it.selectedBytes != it.totalBytes ||
            it.selectedCompletedBytes == null }) return false
    val groups = jobs.groupBy { it.wholeSeed }
    return groups.size == 2 && groups.values.all { rows ->
        rows.mapNotNull { it.queuePosition }.sorted() == (1..rows.size).toList()
    }
}

internal fun BiglyBtRpc.Snapshot.permitsRunControl(target: BiglyBtRpc.Job): Boolean =
    settledRunControl(target) || identified(target)

private fun BiglyBtRpc.Snapshot.settledRunControl(target: BiglyBtRpc.Job): Boolean {
    if (target.splitPosition != null) {
        val running = if (target.wholeSeed) ClientRunState.SEEDING else ClientRunState.DOWNLOADING
        return settledRoster(target, running, split = true)
    }
    return permitsLifecycle(target) || (jobs.all { it.wholeSeed } && settledRoster(target, ClientRunState.SEEDING))
}

private fun BiglyBtRpc.Snapshot.settledRoster(target: BiglyBtRpc.Job,
    running: ClientRunState = ClientRunState.DOWNLOADING, split: Boolean = false) =
    instance != null && jobs.any { it === target } && jobs.all { job ->
        job.forced == false && job.catalogIdentity?.v1 != null && job.registeredAt != null &&
            (if (split) job.splitPosition else job.queuePosition) != null && job.reportedDirectory != null &&
            (job.lifecycleState == ClientRunState.STOPPED ||
                (job === target && (job.lifecycleState == running || running == ClientRunState.SEEDING && job.readySeed)))
    }

/** Any job that is not running, also one with skipped files or one that an error stopped. */
internal fun BiglyBtRpc.Snapshot.permitsRemoval(target: BiglyBtRpc.Job) = target.notRunning && registered(target)
