package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.io.IOException
import java.net.URLDecoder
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The ONE engine-neutral port for every BitTorrent client Chunks drives:
 * the device's own libtorrent engine ([io.github.gamesbyian.chunks.LocalTorrentClient])
 * and authenticated rTorrent ([RTorrentClientAdapter]), Transmission,
 * qBittorrent and Deluge. Adapters isolate wire, auth, native and version
 * dialects; capability differences are explicit [ClientCapability] sets.
 * The shared [ClientOperations] owns the
 * application workflow: exact precondition read, ONE write, exact-hash
 * readback and Verified / Pending / Uncertain / Refused classification.
 *
 * Every mutating method sends at most one logical write. A failure before
 * the write is sent throws [ClientRefusedException]; any failure after it
 * may have been delivered throws [ClientWriteUncertainException]. Callers
 * must reconcile read-only and never replay an uncertain write.
 */
internal interface TorrentClient {
    val kind: TorrentClientKind

    /** Authenticated version/default-folder/capability probe (read-only). */
    suspend fun session(): ClientSessionInfo

    /** The download folders this client's transfers report, for Add suggestions. Read-only. */
    suspend fun transferFolders(): List<String?> = torrents().map { it.downloadDirectory }

    /**
     * ONE write of the client's default download folder for future transfers, called only by
     * [ClientDefaultFolderEditor] after a fresh read equal to [reviewed]. It never moves a transfer.
     */
    suspend fun setNativeDefaultDirectory(reviewed: NativeDownloads, directory: String) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_default_folder",
            "This client cannot change its default folder"))
    }

    /**
     * ONE write of the client's second download folder and its switch (unfinished files on
     * Transmission and qBittorrent, completed files on Deluge). Refused while the change could
     * move, or lose track of, an unfinished transfer's files.
     */
    suspend fun setNativeSecondDirectory(reviewed: NativeDownloads, target: NativeDownloads.Directory) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_that_folder", "This client cannot change that folder"))
    }

    /**
     * The folders directly inside [path] as this client's own server lists them. Read-only; a
     * listing proves nothing about write access. Empty when it has none or reports none.
     */
    suspend fun childDirectories(path: String): List<String> =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_list_folders", "This client cannot list folders"))

    /** Fresh read of this authenticated client's global bandwidth configuration. */
    suspend fun nativeBandwidth(): NativeBandwidth? = null

    /** O080: the client's own cumulative payload counters, or null when it reports none. Read-only. */
    suspend fun trafficTotals(): ClientTrafficTotals? = null
    /** Sent bytes per job, for a client that keeps no total of its own (aria2). */
    suspend fun jobTraffic(): ClientJobTraffic? = null

    /**
     * O209: which of [hashes] the client's own magnet proves to be a job's only identity, a plain v1 hash. A job
     * without complete metadata is never proven. A hash that is missing from the result is unproven. Read-only; no tracker or magnet leaves the client.
     */
    suspend fun provenV1(hashes: List<String>, progress: (Int) -> Unit = {}): Set<String> = emptySet()

    /** O078: the web service this client itself asks for a port test, or null when it offers none. */
    val portTestService: String? get() = null

    /**
     * O078: one test of the client's own incoming port, made from outside by [portTestService].
     * The service sees the client's address. Null when the test gave no usable answer, which is
     * never the same as closed. Changes no setting; call only for an explicit request.
     */
    suspend fun testIncomingPort(): ClientPortTest? = null

    /** Fresh effective limits when the client cannot expose configured values separately. */
    suspend fun effectiveBandwidth(): EffectiveBandwidth? = null

    /** See [ClientSettingFamily.marksWrite]. */
    val marksBandwidthWrite: Boolean get() = false

    /**
     * ONE client-wide write of [field] to [target], sending only that field's native keys.
     * Called only by [ClientBandwidthEditor] after a fresh read equal to [reviewed]; never
     * replayed. Refuse definitely (nothing sent) with [ClientRefusedException].
     */
    suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_bandwidth_limits",
            "This client cannot change its bandwidth limits"))
    }

    /**
     * ONE exact write of whether the client is on its alternative limits now. Called only by
     * [ClientSpeedModeEditor] after a fresh read equal to [reviewed]; never a toggle, never replayed.
     */
    suspend fun setAlternativeLimitsActive(reviewed: NativeBandwidth, active: Boolean) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_switch_to_its_alternative",
            "This client cannot switch to its alternative limits here"))
    }

    /** The alternative-speed schedule, or null when this client has none here or it cannot be confirmed. */
    suspend fun nativeSchedule(): NativeSchedule? = null

    /** ONE write of one schedule field; called only by [ClientScheduleEditor]. */
    suspend fun setNativeSchedule(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_speed_schedule",
            "This client cannot change its speed schedule here"))
    }

    /** Client-wide download defaults, or null when they cannot be confirmed. */
    suspend fun nativeDownloads(): NativeDownloads? = null

    /** ONE client-wide write of one download-default switch; called only by [ClientDownloadsEditor]. */
    suspend fun setNativeDownloads(reviewed: NativeDownloads, field: DownloadsField, on: Boolean) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_download_defaults",
            "This client cannot change its download defaults"))
    }

    /** Client-wide network and peer settings, or null when they cannot be confirmed. */
    suspend fun nativeNetwork(): NativeNetwork? = null

    /** The one BitTorrent port this client listens on now, or null when it does not state exactly one. */
    suspend fun peerPort(): Long? = nativeNetwork()?.listenPort

    /** This transfer's files as [files] gives them, also where the client lets nothing be changed. Read-only. */
    suspend fun reportedFiles(hash: String): List<ClientFile> = files(hash)

    /** ONE client-wide write of one network [field]; called only by [ClientNetworkEditor]. */
    suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_network_settings",
            "This client cannot change its network settings"))
    }

    /** Client-wide seeding limits and the client's own action, or null when none or unconfirmed. */
    suspend fun nativeSeedingLimits(): NativeSeedingLimits? = null

    /** ONE client-wide write of one seeding-limit [field]; called only by [ClientSeedingLimitEditor]. */
    suspend fun setNativeSeedingLimit(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_seeding_limits",
            "This client cannot change its seeding limits"))
    }

    /** Client-wide disk, cache and file settings the client reports, or null when none or unconfirmed. */
    suspend fun nativeDiskCache(): NativeDiskCache? = null

    /** ONE client-wide write of one disk/cache [field]; called only by [ClientDiskCacheEditor]. Never replayed. */
    suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_disk_and",
            "This client cannot change its disk and cache settings"))
    }

    /** Client-wide active-transfer queue limits, or null when this client has none or they cannot be confirmed. */
    suspend fun nativeQueue(): NativeQueue? = null

    /** ONE client-wide write of one queue [field]; called only by [ClientQueueEditor]. Never replayed. */
    suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_change_its_queue_limits",
            "This client cannot change its queue limits"))
    }

    /** Complete inventory or an exception; never a partial list. */
    suspend fun torrents(): List<ClientTorrent>

    /**
     * Progress and speeds of [hashes] in one read, for display only. A transfer the client no longer has is
     * left out, so an answer is never proof of anything beyond the rows it contains.
     */
    suspend fun liveProgress(hashes: List<String>): List<ClientTorrent> =
        torrents().filter { row -> hashes.any { it.equals(row.hash, ignoreCase = true) } }

    /** Exact-hash read: null only when the client verifiably lacks it. */
    suspend fun torrent(hash: String): ClientTorrent?

    suspend fun files(hash: String): List<ClientFile>

    /** [files], with every file's completion wherever this client can tell it. */
    suspend fun finishedFiles(hash: String): List<ClientFile> = files(hash)

    /** Search-only observation; adapters may enforce stricter native/wire admission. */
    suspend fun searchFiles(hash: String, maxFiles: Int): List<ClientFile> {
        require(maxFiles in 1..10_000)
        return files(hash).also { if (it.size > maxFiles) throw FileSearchLimitReached() }
    }

    suspend fun add(request: ClientAddRequest)
    suspend fun setStarted(hash: String, started: Boolean)
    /** True only if a normal data-removal return includes independent exact-payload absence proof. */
    val verifiesPayloadDeletionOnReturn: Boolean get() = false
    /**
     * True only when this adapter itself refuses Remove + data while another job in the same client lists
     * one of the payload files. Otherwise [ClientOperations] proves that read-only before dispatch.
     */
    val provesNoSharedPayloadBeforeDelete: Boolean get() = false
    /** Where every job of this client and its files can be read before a deletion. Differs for a client bound to one job. */
    val payloadInventory: TorrentClient get() = this
    suspend fun remove(hash: String, deleteData: Boolean)

    /** Move's job-only removal. Implementations with preflight reads check after those reads. */
    suspend fun removeJob(hash: String, beforeWrite: () -> Unit) {
        beforeWrite()
        remove(hash, deleteData = false)
    }
    suspend fun removeCopiedJob(hash: String, original: LocalJobRegistration?, beforeWrite: () -> Unit) {
        if (original != null) throw ClientRefusedException(tr("rpc.torrent_client.the_source_registration_changed",
            "The source registration changed"))
        removeJob(hash, beforeWrite)
    }
    suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>)

    /**
     * An adapter that takes another file snapshot to build its write must
     * apply the caller's check to that snapshot before constructing a command.
     */
    suspend fun setFilePriorities(
        hash: String,
        priorities: Map<Int, ClientFilePriority>,
        validateSnapshot: (List<ClientFile>) -> Boolean
    ) = setFilePriorities(hash, priorities)
    suspend fun setLocation(hash: String, directory: String, moveData: Boolean)
    /** True when a normal recheck return observes completion of this exact job's check. */
    val observesRecheckCompletionOnReturn: Boolean get() = false
    suspend fun recheck(hash: String)

    /**
     * A source that re-creates this exact job on another client: the job's
     * own metainfo where the API exports it, else a magnet with this job's
     * trackers. Read-only. null when neither can be obtained faithfully.
     * Contains tracker URLs (possibly passkeys): never log or persist it.
     */
    suspend fun transferSource(hash: String): ClientAddSource? = null

    /**
     * F08.13 read-only: this client's own .torrent definition for one exact transfer, as it exports it, or null when
     * it holds none yet (metadata pending) or does not know the transfer. Contains tracker URLs (possibly passkeys):
     * it is only reviewed as host names or copied without trackers, never logged, kept or shown whole.
     */
    suspend fun metainfo(hash: String): ByteArray? = null

    /** Whether [metainfo] is implemented for this client kind (so Details offers the review). */
    val reportsMetainfo: Boolean get() = false

    /**
     * F08.07 read-only: the direction of the peers this client is connected to now for one exact transfer, or null
     * when this client does not report peer direction. Addresses are classified and counted, never returned.
     */
    suspend fun peerDirections(hash: String): io.github.gamesbyian.chunks.model.RemotePeerDirections? = null

    /** Whether [peerDirections] is implemented for this client kind (so Details offers the check). */
    val reportsPeerDirections: Boolean get() = false

    /** F08.11 on request: how this transfer's peers were found, the client's DHT nodes and hash-checked bytes. Read-only. */
    suspend fun peerOrigins(hash: String): io.github.gamesbyian.chunks.model.PeerOrigins? = null

    /** Whether [peerOrigins] is implemented for this client kind (so Details offers the check). */
    val reportsPeerOrigins: Boolean get() = false

    /** O077: the exact client and account in the command history; null records nothing. */
    val actionEnvironment: String? get() = null

    /**
     * F04.11: this client bans exact single peer addresses for every transfer it runs, and Chunks can read the
     * banned list back. When false, [connectedPeers], [bannedPeerAddresses], [banPeerAddress] and
     * [unbanPeerAddress] are not offered.
     */
    val supportsPeerBans: Boolean get() = false

    /** F04.11: this client takes one exact peer for one transfer, and [connectedPeers] can show whether it connected. */
    val supportsPeerAdd: Boolean get() = false

    /** F04.11: asks this client to connect one transfer to one exact canonical address and port. Not proof that it did. */
    suspend fun addPeer(hash: String, address: String, port: Int): Unit =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_take_peers", "This client does not take peers"))

    /** O103: this client renames a transfer's files and folders on its own disk. See [ClientOperations.rename]. */
    val renamesFiles: Boolean get() = false

    /** False when only a file, or the folder that holds the whole transfer, can get a new name. */
    val renamesInnerFolders: Boolean get() = true

    /** Why this client cannot move this transfer's files safely, or null when it can. Read-only. */
    suspend fun moveFilesProblem(hash: String): String? = null

    /** Why this exact client cannot rename safely, or null when it can. Read-only. */
    suspend fun renameProblem(): String? = tr("common.this_client_does_not_rename_files", "This client does not rename files")

    /**
     * Whether the client's own server shows [existing] and does not show [absent]. Both are absolute paths.
     * Throws when the server cannot tell, which is never the same as a free name. Read-only.
     */
    suspend fun showsOnlyFirst(existing: String, absent: String): Boolean =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_cannot_check_a_path", "This client cannot check a path"))

    /**
     * ONE rename. Called only by [ClientOperations.rename], after it proved that the new name is free:
     * qBittorrent and Deluge replace an unrelated file that has the new name, and report success.
     */
    suspend fun rename(hash: String, change: ClientRename): Unit =
        throw ClientRefusedException(tr("common.this_client_does_not_rename_files", "This client does not rename files"))

    /** Whether the torrent itself is private; null when the client does not say or has no metadata yet. */
    suspend fun privateTorrent(hash: String): Boolean? = seedingFacts(hash)?.takeIf { it.metadataPending != true }?.isPrivate

    /**
     * F04.11: this client can disconnect one exact peer from one transfer and keep it out of that transfer only,
     * until the client restarts. It keeps no list to read or lift, unlike [supportsPeerBans].
     */
    val supportsPeerDrop: Boolean get() = false

    /** F04.11: one attempt for one listed peer. Only a fresh [connectedPeers] proves that it is gone. */
    suspend fun dropPeer(hash: String, address: String, port: Int): Unit =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_drop_peers", "This client does not drop peers"))

    /** F04.11: the peers this client is connected to now for one exact transfer, or null when not reported. */
    suspend fun connectedPeers(hash: String): List<io.github.gamesbyian.chunks.model.RemoteConnectedPeer>? = null

    /**
     * F04.11: every address this client bans now, as [io.github.gamesbyian.chunks.engine.LocalPeerAddress.canonical]
     * literals; entries that are not one exact address are left out. Null when not reported.
     */
    suspend fun bannedPeerAddresses(): Set<String>? = null

    /** F04.11: asks this client to ban one exact canonical address. Only a fresh [bannedPeerAddresses] proves it. */
    suspend fun banPeerAddress(address: String): Unit = throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_ban_peers",
        "This client does not ban peers"))

    /** F04.11: asks this client to lift one exact ban and keep every other. Only a fresh read proves it. */
    suspend fun unbanPeerAddress(address: String): Unit = throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_ban_peers",
        "This client does not ban peers"))

    /**
     * F08.12 read-only: the outcome of this client's own latest announces for one exact transfer, as counts, or null
     * when this client does not report them. No tracker address is returned and no announce is sent.
     */
    suspend fun trackerStatus(hash: String): io.github.gamesbyian.chunks.model.TrackerFacts? = null

    /** The most recent transfer-level report when the client has no per-tracker outcome counts. */
    suspend fun latestTrackerAnnounce(hash: String): io.github.gamesbyian.chunks.model.LatestTrackerAnnounce? = null

    /** Whether [trackerStatus] or [latestTrackerAnnounce] is available in Details. */
    val reportsTrackerStatus: Boolean get() = false

    /**
     * O082: free bytes on the disk this transfer downloads to, as the client itself reports it now. Null when the client
     * does not report that disk. Read-only.
     */
    suspend fun freeSpaceFor(hash: String): Long? = null

    /** O031: connected peers of one transfer, for a client whose transfer list carries no count. Read-only. */
    suspend fun connectedPeerCount(hash: String): Int? = null

    /** O031: whether the client is checking this transfer's files now, where its transfer list does not say. */
    suspend fun checkingData(hash: String): Boolean? = null

    /** O014: whether this client may keep its own labels for a transfer. */
    val reportsLabels: Boolean get() = false

    /** A fresh read of every label field, or null when this client or its setup has none. */
    suspend fun labels(hash: String): List<ClientLabelField>? = null

    /** One write that puts [label] on this transfer or takes it off. [fresh] was read just before. Only another read proves it. */
    suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean): Unit =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_change_labels", "This client does not change labels"))

    /** O219/O220: the source lists this client reports for one transfer. [ClientSources] says which changes it takes. */
    val sourceKinds: Set<ClientSourceKind> get() = emptySet()

    /** A fresh complete list, or null when this client version does not report it. */
    suspend fun sources(hash: String, kind: ClientSourceKind): ClientSources? = null

    /** Stop or resume using one listed address, exactly as [fresh] shows it. Sent once, never replayed. */
    suspend fun switchSource(hash: String, fresh: ClientSource, on: Boolean): Unit =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_turn_single_addresses",
            "This client does not turn single addresses on or off"))

    /** One write of the same trackers in this tier order. The client takes only a whole list, read just before. */
    suspend fun orderTrackers(hash: String, tiers: List<List<ClientSource>>): Unit =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_reorder_tracker_tiers",
            "This client does not reorder tracker tiers"))

    /** One write that adds or removes one address. [fresh] is the list read just before. Only another read proves it. */
    suspend fun changeSource(hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?): Unit =
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_does_not_change_trackers_or",
            "This client does not change trackers or web seeds"))

    /**
     * F08.11 on request: swarm counts read for one exact transfer, for a client whose list read carries none
     * (rTorrent). Null when nothing is reported. Read-only.
     */
    suspend fun swarmHealth(hash: String): io.github.gamesbyian.chunks.model.SwarmHealthFacts? = null

    /** Whether [swarmHealth] is implemented for this client kind (so Details offers the check). */
    val reportsSwarmHealth: Boolean get() = false

    /**
     * Read-only seeding counters and tracker facts for Smart Seeding, or null
     * when this client does not provide them. Tracker URLs of a private (or
     * not-provably-public) transfer are never read: they carry passkeys.
     */
    suspend fun seedingFacts(hash: String): ClientSeedingFacts? = null

    /**
     * Ask the client to contact this job's trackers now (the ordinary
     * "force reannounce"). Changes no job state; unsupported clients ignore it.
     */
    suspend fun reannounce(hash: String) {}

    /** Its Add always registers stopped, and the job it confirmed for [source] can then be started by one more request. */
    fun startsAfterStoppedAdd(source: ClientAddSource): Boolean = false

    /** Whether [reannounce] sends anything for this client. */
    val supportsAnnounce: Boolean get() = false

    /**
     * The smallest exactly storable step of this client's own per-transfer
     * upload cap, in bytes per second; null when the client has none (or it
     * cannot be determined). Read-only. Never a shared/global throttle.
     */
    suspend fun uploadCapStepBytes(): Long? = null

    /** This exact transfer's own upload cap in bytes/s: 0 = none; null = unreadable. Read-only. */
    suspend fun uploadCapBytesPerSecond(hash: String): Long? = null

    /**
     * Write ONLY this transfer's own upload cap ([bytesPerSecond] > 0, a
     * multiple of [uploadCapStepBytes]). One write; the caller verifies it by
     * an independent [uploadCapBytesPerSecond] read and never replays it.
     */
    suspend fun setUploadCapBytesPerSecond(hash: String, bytesPerSecond: Long) {
        throw ClientRefusedException(tr("rpc.torrent_client.this_client_has_no_per_transfer_upload",
            "This client has no per-transfer upload cap"))
    }
}

/** Configured rates are retained separately from their enable and mode flags. */
internal data class NativeBandwidth(
    val download: Limit,
    val upload: Limit,
    val alternate: Alternate?,
    val nativeStepBytes: Long?,
    val canStoreDisabledRate: Boolean = false
) {
    data class Limit(val enabled: Boolean, val bytesPerSecond: Long, val unlimitedWireValue: Long? = null)
    /** [zeroIsUnlimited]: the client encodes an unlimited alternate rate as 0 (qBittorrent). */
    data class Alternate(
        val enabled: Boolean, val downloadBytesPerSecond: Long, val uploadBytesPerSecond: Long,
        val zeroIsUnlimited: Boolean = false
    )
}

/**
 * Client-wide active-transfer queue. [queueing] is qBittorrent's master switch (null where the
 * client has none). A [Limit] that is not limited is unlimited; [Limit.slots] keeps the native
 * value, so Transmission's saved size survives turning its queue off.
 */
internal data class NativeQueue(
    val queueing: Boolean?,
    val downloads: Limit,
    val seeds: Limit,
    val total: Limit?,
    /** Torrents hashing at once; only clients that expose it. */
    val checking: Limit? = null,
    /** In-process review witness, never serialized or used for remote limits. */
    val localActivity: io.github.gamesbyian.chunks.engine.LocalQueueActivity? = null,
    val exemptSlow: Boolean? = null,
    val stalledMinutes: Long? = null,
    val thresholds: Map<QueueField, Long> = emptyMap()
) {
    data class Limit(val limited: Boolean, val slots: Long)
}

/** Observed active mode and caps. A zero cap is the native unlimited value. */
internal data class EffectiveBandwidth(
    val alternateMode: Boolean,
    val downloadBytesPerSecond: Long,
    val uploadBytesPerSecond: Long
)

/** Which engine an adapter drives; Local is the device's own libtorrent. */
internal enum class TorrentClientKind {
    LOCAL, RTORRENT, TRANSMISSION, QBITTORRENT, DELUGE, ARIA2, BIGLYBT;

    companion object {
        fun of(remote: RemoteBackendKind): TorrentClientKind = when (remote) {
            RemoteBackendKind.BIGLYBT -> BIGLYBT
            RemoteBackendKind.ARIA2 -> ARIA2
            RemoteBackendKind.RTORRENT -> RTORRENT
            RemoteBackendKind.TRANSMISSION -> TRANSMISSION
            RemoteBackendKind.QBITTORRENT -> QBITTORRENT
            RemoteBackendKind.DELUGE -> DELUGE
        }
    }
}

/** Explicit, observed operation support; absent means unsupported here. */
internal enum class ClientCapability {
    ADD_TORRENT_FILE, ADD_MAGNET, ADD_STOPPED, ADD_TO_DIRECTORY,
    START_STOP, FILE_PRIORITIES,
    REMOVE, REMOVE_WITH_DATA, SET_LOCATION, RECHECK,
    /** [TorrentClient.transferSource] can re-create a job elsewhere. */
    EXPORT_JOB,
    /**
     * [TorrentClient.add] itself applies [ClientAddRequest.skippedFiles] to the
     * still-stopped job and starts only after the skips are confirmed (one
     * client-side write sequence, e.g. Local's single fenced native Add).
     */
    ADD_WITH_FILE_CHOICES
}

/**
 * Only the direct children of [parent] from a client's folder listing, as exact server paths.
 * Anything else in the reply (a grandchild, another tree, a control character) is dropped.
 */
internal fun childFolders(parent: String, listed: List<String?>): List<String> {
    val prefix = parent.trimEnd('/') + "/"
    return listed.filterNotNull().map { it.removeSuffix("/") }.filter { path ->
        path.length in (prefix.length + 1)..4096 && path.startsWith(prefix) &&
            path.substring(prefix.length).let { it != "." && it != ".." && '/' !in it } &&
            path.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
    }.distinct().sorted().take(MAX_CHILD_FOLDERS)
}

internal const val MAX_CHILD_FOLDERS = 5_000
/**
 * One reply of a client: the list of about 12,000 transfers with long tracker addresses, or the files of the largest
 * definitions. A selected-file search keeps its own smaller limit.
 */
internal const val CLIENT_REPLY_MAX = 24 * 1024 * 1024

internal const val DIRECTORY_MAX_BYTES = 1_048_576

internal data class ClientSessionInfo(
    val kind: TorrentClientKind,
    val version: String,
    /** Client-reported default; presentation and Add default only, not a verified Place. */
    val defaultDownloadDirectory: String?,
    val capabilities: Set<ClientCapability>,
    /** Distinct levels this client stores; others map to the nearest wanted level. */
    val filePriorities: Set<ClientFilePriority> = ClientFilePriority.entries.toSet(),
    /** [TorrentClient.childDirectories] can list this server's folders. */
    val browsesDirectories: Boolean = false
) {
    /** Only the qualified aria2 Add adapter takes skips without separate priority-write authority. */
    val canSelectFilesAtAdd: Boolean get() = ClientCapability.ADD_STOPPED in capabilities &&
        (ClientCapability.FILE_PRIORITIES in capabilities ||
            (kind == TorrentClientKind.ARIA2 && ClientCapability.ADD_TORRENT_FILE in capabilities &&
                ClientCapability.ADD_WITH_FILE_CHOICES in capabilities &&
                ClientFilePriority.SKIP in filePriorities && ClientFilePriority.NORMAL in filePriorities))

    /** The value this client will actually store for [requested]. */
    fun storable(requested: ClientFilePriority): ClientFilePriority = when {
        requested in filePriorities -> requested
        requested == ClientFilePriority.SKIP -> requested
        else -> ClientFilePriority.NORMAL
    }
}

internal enum class ClientRunState {
    STOPPED, DOWNLOADING, SEEDING, CHECKING, QUEUED, METADATA, MOVING, ERROR, UNKNOWN;

    /** null = the client did not say clearly; never guess Started/Stopped. */
    val started: Boolean? get() = when (this) {
        STOPPED -> false
        DOWNLOADING, SEEDING, METADATA -> true
        else -> null
    }
}

internal data class ClientTorrent(
    val hash: String,
    val name: String,
    val runState: ClientRunState,
    val totalBytes: Long?,
    val completedBytes: Long?,
    val downloadBytesPerSecond: Long?,
    val uploadBytesPerSecond: Long?,
    /** Client-reported only, never independent filesystem proof. */
    val downloadDirectory: String?,
    /** A reported BEP 52 job occupies its paths and locator but never grants a v1 operation. */
    val reportedBep52: QBittorrentReportedIdentity? = null,
    val localRegistration: LocalJobRegistration? = null,
    /** The client itself stopped this job over an error that an ordinary Start retries. Never a pause or missing files. */
    val stoppedByError: Boolean = false
)

internal data class LocalJobRegistration(val token: String, val place: String) {
    override fun toString() = "Local registration"
}

/** Shared priority semantics. Clients with fewer levels map down explicitly. */
internal enum class ClientFilePriority { SKIP, LOW, NORMAL, HIGH }

internal data class ClientFile(
    /** The client's own file index in metainfo order. */
    val index: Int,
    val path: String,
    val sizeBytes: Long,
    val completedBytes: Long?,
    val priority: ClientFilePriority,
    val localRegistration: LocalJobRegistration? = null
)

internal sealed interface ClientAddSource {
    val infoHash: String

    class TorrentFile(bytes: ByteArray) : ClientAddSource {
        // The bytes used for dispatch must remain the same source that supplied
        // the reviewed hash/layout, even if a caller later mutates its buffer.
        private val frozenBytes = bytes.copyOf()
        val bytes: ByteArray get() = frozenBytes.copyOf()
        val sizeBytes: Int get() = frozenBytes.size
        internal val preview = TorrentMetainfoReader.preview(frozenBytes)
        override val infoHash: String = preview.infoHashV1.lowercase(Locale.ROOT)
        override fun toString(): String = "TorrentFile(<redacted>)"
    }

    class Magnet(val uri: String) : ClientAddSource {
        override val infoHash: String = ClientHashes.magnetInfoHash(uri)
        override fun toString(): String = "Magnet(<redacted>)"
    }
}

/** Seeding ends at the ratio or the time, whichever comes first; neither seeds without a limit. */
internal data class ClientSeedingLimits(
    val ratio: java.math.BigDecimal?,
    val seconds: Long?,
    val uploadBytesPerSecond: Long?
)

internal data class ClientAddRequest(
    val source: ClientAddSource,
    /** null = the client's own default; otherwise an exact absolute directory. */
    val directory: String?,
    val startNow: Boolean,
    /**
     * Files the person unticked in the reviewed .torrent layout: metainfo
     * index → reviewed relative path. Applied by the shared workflow while
     * the job is still stopped, before any requested Start.
     */
    val skippedFiles: Map<Int, String> = emptyMap(),
    /**
     * Wanted files the person raised or lowered in the same review: metainfo
     * index → reviewed path and a non-default level (Low or High). Applied
     * together with [skippedFiles] while stopped, before any requested Start.
     */
    val filePriorities: Map<Int, ReviewedFilePriority> = emptyMap(),
    /** Limits the client itself enforces for this job, sent with the Add. Null leaves its own defaults. */
    val seeding: ClientSeedingLimits? = null
) {
    init {
        directory?.let { ClientHashes.requireDirectory(it) }
        require((skippedFiles.isEmpty() && filePriorities.isEmpty()) || source is ClientAddSource.TorrentFile) {
            tr("rpc.torrent_client.file_choices_need_a_reviewed_torrent_layout", "File choices need a reviewed .torrent layout")
        }
        require(skippedFiles.keys.all { it >= 0 } && skippedFiles.values.all { it.isNotBlank() })
        require(filePriorities.keys.all { it >= 0 } && filePriorities.keys.none { it in skippedFiles }) {
            tr("rpc.torrent_client.a_file_is_either_skipped_or_given", "A file is either skipped or given a priority, not both")
        }
    }

    val hasFileChoices: Boolean get() = skippedFiles.isNotEmpty() || filePriorities.isNotEmpty()

    /** Every reviewed choice as the level the client must store: skipped → SKIP. */
    val reviewedChoices: Map<Int, ReviewedFilePriority> get() =
        skippedFiles.mapValues { (_, path) -> ReviewedFilePriority(path, ClientFilePriority.SKIP, allowSkip = true) } +
            filePriorities
}

/** One reviewed file and the level chosen for it at Add (Low or High; SKIP only internally). */
internal data class ReviewedFilePriority(
    val path: String,
    val priority: ClientFilePriority,
    private val allowSkip: Boolean = false
) {
    init {
        require(path.isNotBlank())
        require(priority == ClientFilePriority.LOW || priority == ClientFilePriority.HIGH ||
            (allowSkip && priority == ClientFilePriority.SKIP)) { tr("rpc.torrent_client.only_low_or_high_is_a_reviewed",
                "Only Low or High is a reviewed priority") }
    }
}

/** Definite refusal: nothing was (or could have been) changed. */
internal open class ClientRefusedException(message: String) : IOException(message)

/** The client refused an Add because it holds that transfer already. */
internal class ClientAlreadyHasException : ClientRefusedException(tr("common.already_in_this_client", "Already in this client"))

/** The client answered that the path or item asked about is not there. */
internal class ClientNotFoundException(message: String) : ClientRefusedException(message)

/** A write may have been delivered; reconcile read-only, never replay. */
internal class ClientWriteUncertainException(message: String) : IOException(message)

/** The client accepted a write, but its consequential effect remains unverified. */
internal class ClientPostWritePendingException(message: String) : IOException(message)

internal object ClientMagnets {
    /** magnet:?xt=urn:btih:<hash>&dn=<name>&tr=... (exact hash; trackers as given). */
    fun build(hash: String, name: String?, trackers: List<String>): ClientAddSource.Magnet {
        val exact = ClientHashes.requireHash(hash)
        fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        val uri = buildString {
            append("magnet:?xt=urn:btih:").append(exact)
            name?.takeIf { it.isNotBlank() }?.let { append("&dn=").append(enc(it.take(512))) }
            trackers.filter { it.length <= 2048 && (it.startsWith("http://") || it.startsWith("https://") ||
                it.startsWith("udp://")) }.distinct().take(50).forEach { append("&tr=").append(enc(it)) }
        }
        return ClientAddSource.Magnet(uri)
    }
}

internal object ClientHashes {
    private val HEX40 = Regex("[0-9a-f]{40}")

    fun requireHash(hash: String): String {
        val lower = hash.lowercase(Locale.ROOT)
        require(HEX40.matches(lower)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        return lower
    }

    fun requireDirectory(path: String): String {
        require(path.startsWith("/") && path.length in 1..4096 &&
            path.none { it.isISOControl() } &&
            path.split('/').none { it == "." || it == ".." }) {
            tr("rpc.torrent_client.choose_a_specific_absolute_client_directory", "Choose a specific absolute client directory")
        }
        return path
    }

    fun usableDirectory(path: String): Boolean =
        try { requireDirectory(path); true } catch (_: IllegalArgumentException) { false }

    /** Equivalent directory spellings: trailing separators are not identity. */
    fun sameDirectory(a: String?, b: String?): Boolean =
        a != null && b != null && a.trimEnd('/').ifEmpty { "/" } == b.trimEnd('/').ifEmpty { "/" }

    /** Exactly one v1 `xt=urn:btih:` (40 hex or 32 base32 characters). */
    fun magnetInfoHash(magnet: String): String {
        require(magnet.startsWith("magnet:?", ignoreCase = true) && magnet.length <= 8192 &&
            magnet.none { it.isISOControl() }) { tr("common.expected_a_bounded_magnet_link", "Expected a bounded magnet link") }
        val xt = magnet.substringAfter('?').split('&').mapNotNull { part ->
            val pair = part.split('=', limit = 2)
            if (pair.size != 2 || !pair[0].equals("xt", true)) null
            else URLDecoder.decode(pair[1], "UTF-8")
        }.filter { it.startsWith("urn:btih:", true) }
        require(xt.size == 1) { tr("common.use_exactly_one_v1_magnet_identity", "Use exactly one v1 magnet identity") }
        val raw = xt.single().substring(9)
        return when (raw.length) {
            40 -> requireHash(raw)
            32 -> requireNotNull(TorrentMagnetTopics.decodeBase32Btih(raw)) { tr("rpc.torrent_client.invalid_base32_magnet_hash",
                "Invalid base32 magnet hash") }
            else -> throw IllegalArgumentException(tr("rpc.torrent_client.only_v1_info_hashes_are_supported",
                "Only v1 info hashes are supported"))
        }
    }
}

/** The single place a typed profile becomes a write-capable client. */
internal object RemoteTorrentClients {
    fun create(
        kind: RemoteBackendKind,
        credentials: RemoteCredentials,
        delugeDaemonHostId: String?
    ): TorrentClient = when (kind) {
        RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
        RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
        RemoteBackendKind.DELUGE -> DelugeClient(credentials, requireNotNull(delugeDaemonHostId) {
            tr("common.explicit_deluge_daemon_id_required", "Explicit Deluge daemon ID required")
        })
        RemoteBackendKind.BIGLYBT -> error(tr("rpc.torrent_client.biglybt_needs_a_current_authenticated_registration",
            "BiglyBT needs a current authenticated registration"))
        RemoteBackendKind.ARIA2 -> error(tr("rpc.torrent_client.aria2_needs_a_current_authenticated_registration",
            "aria2 needs a current authenticated registration"))
        RemoteBackendKind.RTORRENT -> throw IllegalArgumentException(tr("rpc.torrent_client.rtorrent_uses_its_established_adapter",
            "rTorrent uses its established adapter"))
    }
}

/**
 * One client's own seeding counters for one exact hash. Unknown values stay
 * null (never zero). [publicTrackerUrls] is non-null only when the client
 * reported the transfer as public; never log or persist it.
 */
internal data class ClientSeedingFacts(
    val hash: String,
    val uploadedBytes: Long?,
    val downloadedBytes: Long?,
    /** Accumulated seeding time reported by the client itself. */
    val seedingSeconds: Long?,
    /** Complete and currently seeding (not stopped, checking or queued). */
    val seeding: Boolean?,
    val isPrivate: Boolean?,
    val publicTrackerUrls: List<String>?,
    /**
     * True while the client has no metadata yet (a magnet nobody has answered): its private flag and
     * trackers are then not the torrent's own, so nothing may be judged from them. Null when the
     * client gives no metadata signal.
     */
    val metadataPending: Boolean? = null,
    /**
     * For a transfer the client reports as private: its trackers' host names only (D-REMOTE-PRIVATE-
     * TRACKER-HOSTS-20261203). Each announce URL is reduced to its host inside the read; its path,
     * query and passkey are never kept. Null when not private or not read.
     */
    val privateTrackerHosts: List<String>? = null
) {
    override fun toString() = "ClientSeedingFacts(private transfer)"
}

/**
 * Host names of [urls], de-duplicated; any URL that isn't a plain http, https or udp tracker (or
 * carries user info) is dropped. Nothing but the lower-cased host survives.
 */
internal fun trackerHostsOnly(urls: List<String>): List<String> =
    urls.asSequence().mapNotNull(io.github.gamesbyian.chunks.seeding.TrackerHosts::host).distinct().take(64).toList()

/**
 * Byte counters as one client reports them, in one read. [Scope.SESSION] counters restart when the client restarts;
 * [Scope.ALL_TIME] counters persist across restarts. Never summed across clients.
 */
data class ClientTrafficTotals(val downloadedBytes: Long, val uploadedBytes: Long, val scope: Scope) {
    enum class Scope { SESSION, ALL_TIME }
    init { require(downloadedBytes >= 0 && uploadedBytes >= 0) }
}

/**
 * What each job has sent in one read, by the client's own job number. A count can include earlier runs, so only its growth
 * is traffic; null while the job is not running and has no count. [run] names one run of the client: the numbers and counts
 * of another run are not comparable. Received bytes are not here because such a client does not report them.
 */
internal data class ClientJobTraffic(val run: String, val uploaded: Map<String, Long?>)

/** [port] only when the client names the exact port it had tested. */
internal data class ClientPortTest(val open: Boolean, val port: Int?)
