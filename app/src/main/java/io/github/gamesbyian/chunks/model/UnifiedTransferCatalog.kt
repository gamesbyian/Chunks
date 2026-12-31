package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A read-only common language for transfer lists. Engine commands continue to
 * use their existing identity, permission and readback gates.
 */
data class EnvironmentId(val value: String) {
    init {
        require(value.isNotBlank() && value == value.trim()) { tr("model.unified_transfer_catalog.environment_id_must_be_stable_and_nonblank",
            "Environment ID must be stable and nonblank") }
    }

    companion object {
        internal const val LOCAL_VALUE = "local"

        /** Stored syntax only. A remote key still needs its exact authenticated client to authorize a read. */
        internal fun isRemoteProfileKey(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

        internal fun isStoredKey(value: String): Boolean = value == LOCAL_VALUE || isRemoteProfileKey(value)
    }
}

/** A native locator is never a substitute for the second half of a verified pair. */
@ConsistentCopyVisibility
data class UnifiedTransferKey private constructor(val environment: EnvironmentId, val identity: TorrentIdentity) {
    /** Compatibility with single-digest clients. Compare keys, not this projection, for ownership. */
    val infoHash: String get() = if (environment == EnvironmentSnapshots.LOCAL)
        identity.v1 ?: requireNotNull(identity.v2)
    else identity.v2 ?: requireNotNull(identity.v1)

    /** Presentation only. A Local transfer ID identifies a candidate, never a command owner. */
    internal val displayedClientId: String
        get() = if (environment == EnvironmentSnapshots.LOCAL) identity.legacyLocator() else infoHash

    /** Legacy single digests retain their wire format. A hybrid must round-trip as one record. */
    internal fun storedIdentity(): String = identity.storedIdentity()

    companion object {
        fun of(environment: EnvironmentId, hash: String): UnifiedTransferKey {
            val normalized = hash.lowercase(Locale.ROOT)
            val identity = when (normalized.length) {
                40 -> TorrentIdentity(normalized, null)
                64 -> TorrentIdentity(null, normalized)
                else -> throw IllegalArgumentException(tr("model.unified_transfer_catalog.transfer_identity_must_be_a_valid_40",
                    "Transfer identity must be a valid 40- or 64-digit hex infohash"))
            }
            return UnifiedTransferKey(environment, identity)
        }

        internal fun fromLocal(environment: EnvironmentId, item: LocalTransferStatus): UnifiedTransferKey =
            item.verifiedV2Identity?.let { identity ->
                require(item.metadataKnown && identity.v2 != null && identity.legacyLocator() == item.infoHash)
                UnifiedTransferKey.verified(environment, identity)
            } ?: UnifiedTransferKey.of(environment, item.infoHash)

        internal fun verified(environment: EnvironmentId, identity: TorrentIdentity) =
            UnifiedTransferKey(environment, identity)

        internal fun restore(environment: EnvironmentId, value: String): UnifiedTransferKey {
            if (':' !in value) return of(environment, value)
            val identity = requireNotNull(TorrentIdentity.decode(value))
            require(identity.v1 != null && identity.v2 != null)
            return verified(environment, identity)
        }
    }
}

/**
 * Nullable facts mean UNKNOWN. In particular, an unobserved remote rate
 * cannot become a measured zero, and a metadata-less magnet is not complete.
 */
data class UnifiedTransferObservation(
    val key: UnifiedTransferKey,
    val displayName: String,
    val originalName: String,
    val sizeBytes: Long?,
    val progressPpm: Int?,
    val started: Boolean?,
    val downloadBytesPerSecond: Long?,
    val uploadBytesPerSecond: Long?,
    val peers: Int?,
    val addedAtEpochMillis: Long? = null,
    val hasError: Boolean = false,
    val metadataPending: Boolean? = null,
    /** Optional server-reported all-time ratio. Unknown is never treated as zero. */
    val ratioThousandths: Long? = null,
    /** Engine-reported save folder only. Not proof of file existence or write authority. */
    val reportedSaveFolder: String? = null,
    /**
     * The engine is hash-checking already-present payload bytes before downloading
     * (libtorrent checking state). True only while that check runs; null when the source
     * cannot report it. Never a claim about how many bytes will prove reusable.
     */
    val checkingExistingData: Boolean? = null,
    /** That check stops the job by itself when it ends; nothing downloads. Null when unreported. */
    val stopsAfterCheck: Boolean? = null,
    /** F08.11 swarm facts from the owning engine; null when that source does not report them. */
    val swarm: SwarmHealthFacts? = null,
    /** F08.12 tracker announce outcomes the owning engine already reports; null when it does not. */
    val trackers: TrackerFacts? = null,
    /** True only for an explicit native download queue state. */
    val waitingToDownload: Boolean = false,
    /** True only for an explicit native seed queue state. */
    val waitingToSeed: Boolean = false,
    /** Exact completed-byte counter from the inventory, when the client reports one. */
    val completedPayloadBytes: Long? = null,
    /** Local libtorrent counters, independent of verified bytes already on disk. */
    val localPayloadTraffic: LocalPayloadTraffic? = null,
    /** Process-only registration token for command readback. Never part of a saved key. */
    val localRegistration: String? = null,
    val localQueueWait: String? = null,
    /** Session observation only. Never a v1 command owner or a saved definition. */
    val qbittorrentRegistration: io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity? = null,
    /** Keep unresolved Local rows navigable without promoting the locator to a persisted owner. */
    val localIdentityUnresolved: Boolean = false,
    val qbittorrentLookupActive: Boolean = false,
    /** Bytes still to download for the chosen files only. Null when a client reports just the full size. */
    val remainingWantedBytes: Long? = null,
    /** The client's own labels, categories or tags. Empty when it has none; null when it does not say. */
    val clientLabels: List<String>? = null,
    /** When a complete transfer finished, as its client recorded it. Null when it is not complete or not recorded. */
    val finishedAtEpochMillis: Long? = null,
    /** All bytes that the client says it has sent for this transfer. */
    val uploadedBytes: Long? = null,
    /** When the client last moved data for this transfer. Null when it never did or does not say. */
    val lastActiveAtEpochMillis: Long? = null,
    /** One-based place in the client's own queue. */
    val clientQueuePlace: Int? = null
) {
    /** Seconds until the wanted files are complete at the speed right now. Null while nothing arrives. */
    internal val secondsLeft: Long? get() = remainingWantedBytes?.takeIf { it > 0 && started != false }
        ?.let { left -> downloadBytesPerSecond?.takeIf { it > 0 }?.let { 1 + (left - 1) / it } }

    internal val privateRecordKey: UnifiedTransferKey? get() = key.takeUnless { localIdentityUnresolved }

    /** Everything besides the names that a search can match: [more], and the client's own labels. */
    internal fun searchableWith(more: String?): String? {
        val labels = clientLabels
        if (labels.isNullOrEmpty()) return more
        return labels.joinToString(" · ", prefix = more?.let { "$it · " }.orEmpty())
    }

    init {
        require(sizeBytes == null || sizeBytes >= 0)
        require(ratioThousandths == null || ratioThousandths >= 0)
        require(progressPpm == null || progressPpm in 0..1_000_000)
        require(downloadBytesPerSecond == null || downloadBytesPerSecond >= 0)
        require(uploadBytesPerSecond == null || uploadBytesPerSecond >= 0)
        require(peers == null || peers >= 0)
        require(completedPayloadBytes == null || completedPayloadBytes >= 0)
        require(remainingWantedBytes == null || remainingWantedBytes >= 0)
    }
}

/**
 * Per-tracker outcome of the engine's latest announces: [working] answered, [updating] is announcing now,
 * [failing] failed; any remainder has not been contacted yet. Counts only: no tracker URL, host or passkey.
 */
data class TrackerFacts(val total: Int, val working: Int, val updating: Int, val failing: Int) {
    init {
        require(consistent(total, working, updating, failing))
    }
    val notContacted: Int get() = total - working - updating - failing

    companion object {
        private fun consistent(total: Int, working: Int, updating: Int, failing: Int): Boolean =
            total >= 0 && working >= 0 && updating >= 0 && failing >= 0 &&
                working.toLong() + updating + failing <= total

        /** Null for an inconsistent report, never a guessed count. */
        fun of(total: Int, working: Int, updating: Int, failing: Int): TrackerFacts? =
            if (consistent(total, working, updating, failing)) TrackerFacts(total, working, updating, failing)
            else null
    }
}

enum class EnvironmentAvailability { LIVE, STALE, OFFLINE, LOCKED }

data class InventoryReadContinuity(val ownerGeneration: String, val maximumGapMillis: Long, val pending: Boolean)

data class EnvironmentTransferSnapshot(
    val environment: EnvironmentId,
    val availability: EnvironmentAvailability,
    val inventoryComplete: Boolean,
    val observedAtEpochMillis: Long?,
    val transfers: List<UnifiedTransferObservation>,
    val readContinuity: InventoryReadContinuity? = null
) {
    init {
        require(transfers.all { it.key.environment == environment }) {
            tr("model.unified_transfer_catalog.one_source_cannot_report_another_environments_transfer",
                "One source cannot report another environment's transfer")
        }
        val seen = HashSet<UnifiedTransferKey>()
        require(transfers.all { seen.add(it.key) }) {
            tr("model.unified_transfer_catalog.duplicate_same_environment_transfer_identity_is_ambiguou",
                "Duplicate same-environment transfer identity is ambiguous")
        }
    }

    /** A LIVE label alone is not a verified read: timestamp-less inventories remain unconfirmed. */
    val canClaimCompleteLiveInventory: Boolean
        get() = inventoryComplete && observedAtEpochMillis != null &&
            availability == EnvironmentAvailability.LIVE
}

sealed class EnvironmentViewScope {
    /** Dynamic All includes environments added after this view was saved. */
    object All : EnvironmentViewScope()
    /** An exact chosen subset. Empty is an explicit "show none" choice from the toggle row. */
    data class Only(val ids: Set<EnvironmentId>) : EnvironmentViewScope()
}

enum class UnifiedTransferFilter { ALL, STARTED, STOPPED, COMPLETE, TRANSFERRING, ATTENTION, BELOW_FULL, TRACKER_ERROR }

internal fun UnifiedTransferFilter.includes(item: UnifiedTransferObservation): Boolean = when (this) {
    UnifiedTransferFilter.ALL -> true
    UnifiedTransferFilter.STARTED -> item.started == true
    UnifiedTransferFilter.STOPPED -> item.started == false
    UnifiedTransferFilter.COMPLETE -> item.progressPpm == 1_000_000
    UnifiedTransferFilter.TRANSFERRING ->
        (item.downloadBytesPerSecond ?: 0) > 0 ||
        (item.uploadBytesPerSecond ?: 0) > 0
    UnifiedTransferFilter.ATTENTION -> item.hasError
    // Unreported progress or tracker results never match: unknown is not a finding. During a check, progress
    // describes the check itself. A magnet without its file list has nothing downloaded yet.
    UnifiedTransferFilter.BELOW_FULL -> item.metadataPending == true ||
        item.checkingExistingData != true && item.progressPpm?.let { it < 1_000_000 } == true
    UnifiedTransferFilter.TRACKER_ERROR -> item.trackers?.let { it.failing > 0 } == true
}
enum class UnifiedSortKey {
    NAME, ADDED_AT, SIZE, PROGRESS, DOWNLOAD_SPEED, UPLOAD_SPEED, PEERS, RATIO, REMAINING, SEEDS, AVAILABILITY, FINISHED_AT,
    TIME_LEFT, UPLOADED, LAST_ACTIVE, QUEUE_PLACE
}
enum class UnifiedSortDirection { ASCENDING, DESCENDING }

enum class TransferRowField {
    SIZE_BYTES, CONNECTED_PEERS, ADDED_DATE, REMAINING_BYTES, CONNECTED_SEEDS,
    SWARM_SEEDS, SWARM_LEECHERS, AVAILABILITY, TRACKERS, SAVE_FOLDER, INFO_HASH, CLIENT_LABELS, FINISHED_DATE,
    UPLOADED_BYTES, LAST_ACTIVE, QUEUE_PLACE
}
enum class TransferRowDensity { COMPACT, STANDARD, ROOMY }

data class TransferRowPresentation(
    val textOnly: Boolean = false,
    val fields: Set<TransferRowField> = emptySet(),
    val density: TransferRowDensity = TransferRowDensity.COMPACT
)

data class UnifiedTransferQuery(
    val scope: EnvironmentViewScope = EnvironmentViewScope.All,
    val search: String = "",
    val filter: UnifiedTransferFilter = UnifiedTransferFilter.ALL,
    val sortKey: UnifiedSortKey = UnifiedSortKey.NAME,
    val direction: UnifiedSortDirection = UnifiedSortDirection.ASCENDING,
    val groupByEnvironment: Boolean = false,
    /** Only orders group headers, never reinterprets the transfer sort key. */
    val environmentOrder: List<EnvironmentId> = emptyList(),
    val rowPresentation: TransferRowPresentation = TransferRowPresentation(),
    val groupByStatus: Boolean = false
) {
    init { require(!groupByEnvironment || !groupByStatus) }

    val groupingEnabled get() = groupByEnvironment || groupByStatus
}

data class UnifiedTransferGroup(
    val source: EnvironmentTransferSnapshot,
    val transfers: List<UnifiedTransferObservation>
)

data class UnifiedTransferQueryResult(
    val transfers: List<UnifiedTransferObservation>,
    /** Selected sources, including those with no matching transfers. */
    val sources: List<EnvironmentTransferSnapshot>,
    val groups: List<UnifiedTransferGroup>,
    /** A saved subset may mention a disabled/missing environment. Do not silently retarget it. */
    val missingSelectedEnvironments: Set<EnvironmentId>
) {
    val hasIncompleteOrStaleSource: Boolean
        get() = missingSelectedEnvironments.isNotEmpty() ||
            sources.any { !it.canClaimCompleteLiveInventory }
}

/** Pure adapters; no network access, mutations, optimistic status or command authority. */
object UnifiedTransferObservations {
    fun fromLocal(environment: EnvironmentId, item: LocalTransferStatus) =
        UnifiedTransferObservation(
            key = UnifiedTransferKey.fromLocal(environment, item),
            displayName = item.name,
            originalName = item.name,
            sizeBytes = item.wantedBytes.takeIf { item.metadataKnown && it > 0 },
            progressPpm = item.progressPpm.takeIf { item.metadataKnown },
            started = !item.stopped,
            waitingToDownload = item.waitingForSlot && item.state == LocalTransferState.DOWNLOADING,
            localQueueWait = if (!item.waitingForSlot) null else when (item.state) {
                LocalTransferState.SEEDING, LocalTransferState.FINISHED -> tr("common.waiting_to_seed", "Waiting to seed")
                LocalTransferState.DOWNLOADING -> tr("common.waiting_to_download", "Waiting to download")
                else -> tr("common.waiting_in_queue", "Waiting in queue")
            },
            downloadBytesPerSecond = item.downloadPayloadRateBytesPerSecond.toLong().takeIf { it >= 0 },
            uploadBytesPerSecond = item.uploadPayloadRateBytesPerSecond.toLong().takeIf { it >= 0 },
            peers = item.peers.takeIf { it >= 0 },
            addedAtEpochMillis = item.addedAtEpochMillis,
            finishedAtEpochMillis = ReportedTransferFacts.finishedAt(item.finishedAtEpochMillis,
                item.progressPpm.takeIf { item.metadataKnown && item.state != LocalTransferState.CHECKING }),
            hasError = !item.error.isNullOrBlank(),
            metadataPending = !item.metadataKnown,
            reportedSaveFolder = item.savePath.takeIf { it.isNotBlank() },
            checkingExistingData = item.state == LocalTransferState.CHECKING,
            swarm = item.swarm,
            trackers = item.trackers?.let { TrackerFacts.of(it.total, it.working, it.updating, it.failing) },
            stopsAfterCheck = item.stopsAfterCheck,
            completedPayloadBytes = item.doneBytes.takeIf { item.metadataKnown && it in 0..item.wantedBytes },
            remainingWantedBytes = (item.wantedBytes - item.doneBytes).takeIf {
                item.metadataKnown && item.state != LocalTransferState.CHECKING && item.doneBytes in 0..item.wantedBytes
            },
            localPayloadTraffic = LocalPayloadTraffic.from(item),
            uploadedBytes = item.payloadUploadedBytes.takeIf { item.metadataKnown && it >= 0 },
            localRegistration = item.nativeReviewToken.takeIf(String::isNotBlank),
            localIdentityUnresolved = item.identityUnresolved || !item.metadataKnown
        )

    fun fromRTorrent(environment: EnvironmentId, item: RemoteTransfer) =
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(environment, item.hash),
            displayName = item.name,
            originalName = item.name,
            sizeBytes = item.sizeBytes.takeIf { item.metadataPending != true && it > 0 },
            progressPpm = if (item.metadataPending != true && item.sizeBytes > 0) {
                (item.completedBytes.toDouble() / item.sizeBytes * 1_000_000)
                    .toInt().coerceIn(0, 1_000_000)
            } else null,
            started = item.started,
            downloadBytesPerSecond = item.downBytesPerSecond?.takeIf { it >= 0 },
            uploadBytesPerSecond = item.upBytesPerSecond?.takeIf { it >= 0 },
            peers = item.connectedPeers,
            swarm = SwarmHealthFacts.remote("rTorrent", item.connectedPeers, item.connectedSeeds, null, null, null),
            addedAtEpochMillis = item.addedAtEpochMillis,
            finishedAtEpochMillis = item.finishedAtEpochMillis?.takeIf {
                item.metadataPending != true && item.sizeBytes > 0 && item.completedBytes == item.sizeBytes
            },
            hasError = item.halted,
            metadataPending = item.metadataPending,
            clientLabels = item.label?.let { listOfNotNull(it.ifEmpty { null }) },
            ratioThousandths = item.ratioThousandths?.takeIf { it >= 0 },
            uploadedBytes = item.uploadedBytes,
            reportedSaveFolder = item.directory.takeIf { it.isNotBlank() },
            completedPayloadBytes = item.completedBytes.takeIf {
                item.metadataPending != true && item.sizeBytes > 0 && it in 0..item.sizeBytes
            },
            remainingWantedBytes = item.remainingWantedBytes?.takeIf {
                item.metadataPending != true && item.sizeBytes > 0 && it in 0..item.sizeBytes
            }
        )
}

/**
 * One selected union, filtered once, then globally sorted or partitioned.
 * Null sort facts are last in BOTH directions. Ties always use stable exact
 * environment/hash identity, not list position or a mutable display label.
 */
object UnifiedTransferCatalog {
    internal fun pending(snapshots: List<EnvironmentTransferSnapshot>, scope: EnvironmentViewScope):
        UnifiedTransferQueryResult {
        val selected = when (scope) {
            EnvironmentViewScope.All -> snapshots
            is EnvironmentViewScope.Only -> snapshots.filter { it.environment in scope.ids }
        }
        val missing = when (scope) {
            EnvironmentViewScope.All -> emptySet()
            is EnvironmentViewScope.Only -> scope.ids - selected.map { it.environment }.toSet()
        }
        return UnifiedTransferQueryResult(emptyList(), selected, emptyList(), missing)
    }

    fun query(snapshots: List<EnvironmentTransferSnapshot>, query: UnifiedTransferQuery,
              searchMatches: Set<UnifiedTransferKey>? = null,
              /** An extra view-only narrowing (a chosen collection), applied with the filter. */
              include: ((UnifiedTransferKey) -> Boolean)? = null,
              /** Confirmed media match title for an exact transfer, searchable like a name. */
              mediaTitle: (UnifiedTransferKey) -> String? = { null }):
        UnifiedTransferQueryResult {
        val seen = HashSet<EnvironmentId>()
        require(snapshots.all { seen.add(it.environment) }) {
            tr("model.unified_transfer_catalog.duplicate_environment_snapshots_cannot_be_merged_by",
                "Duplicate environment snapshots cannot be merged by guessing")
        }
        val selection = pending(snapshots, query.scope)
        val selected = selection.sources
        val missing = selection.missingSelectedEnvironments
        val matcher = LocalSearchQuery(query.search, LocalSearchQuery.Domain.TRANSFERS)
        val filtered = buildList {
            for (snapshot in selected) for (item in snapshot.transfers) {
                val matches = searchMatches?.contains(item.key)
                    ?: matcher.matchesTransfer(item.key.identity.v1 ?: item.key.infoHash, item.displayName, item.originalName, v2 = item.key.identity.v2) {
                        item.searchableWith(item.privateRecordKey?.let(mediaTitle))
                    }
                if (matches && include?.invoke(item.key) != false && query.filter.includes(item)) add(item)
            }
        }
        // Normalize only the selected, filtered names, once per distinct spelling.
        // Query-local storage cannot survive an alias change or a client/scope change.
        // Keep Locale.ROOT and the existing exact identity tie-breaks unchanged.
        val nameKeys = if (query.sortKey == UnifiedSortKey.NAME) {
            buildMap<String, String> {
                filtered.forEach { row ->
                    getOrPut(row.displayName) { row.displayName.lowercase(Locale.ROOT) }
                }
            }
        } else emptyMap()
        val comparator = comparator(query.sortKey, query.direction, nameKeys)
        if (!query.groupByEnvironment) {
            return UnifiedTransferQueryResult(filtered.sortedWith(comparator), selected, emptyList(), missing)
        }

        // Index once instead of scanning the full combined list for every server.
        // Many saved environments and large rTorrent queues otherwise multiply work.
        val byEnvironment = filtered.groupBy { it.key.environment }
        val groups = selected.sortedWith(compareBy<EnvironmentTransferSnapshot> {
            val position = query.environmentOrder.indexOf(it.environment)
            if (position < 0) Int.MAX_VALUE else position
        }.thenBy { it.environment.value }).map { source ->
            UnifiedTransferGroup(source, byEnvironment[source.environment].orEmpty()
                .sortedWith(comparator))
        }
        return UnifiedTransferQueryResult(groups.flatMap { it.transfers }, selected, groups, missing)
    }

    /** Null when the client did not report this value. Names are compared as text. */
    internal fun sortValue(item: UnifiedTransferObservation, key: UnifiedSortKey): Long? = when (key) {
        UnifiedSortKey.ADDED_AT -> item.addedAtEpochMillis
        UnifiedSortKey.FINISHED_AT -> item.finishedAtEpochMillis
        UnifiedSortKey.TIME_LEFT -> item.secondsLeft
        UnifiedSortKey.UPLOADED -> item.uploadedBytes
        UnifiedSortKey.LAST_ACTIVE -> item.lastActiveAtEpochMillis
        UnifiedSortKey.QUEUE_PLACE -> item.clientQueuePlace?.toLong()
        UnifiedSortKey.SIZE -> item.sizeBytes
        UnifiedSortKey.PROGRESS -> item.progressPpm?.toLong()
        UnifiedSortKey.DOWNLOAD_SPEED -> item.downloadBytesPerSecond
        UnifiedSortKey.UPLOAD_SPEED -> item.uploadBytesPerSecond
        UnifiedSortKey.PEERS -> item.peers?.toLong()
        UnifiedSortKey.RATIO -> item.ratioThousandths
        UnifiedSortKey.REMAINING -> item.remainingWantedBytes
        UnifiedSortKey.SEEDS -> item.swarm?.connectedSeeds?.toLong()
        UnifiedSortKey.AVAILABILITY -> item.swarm?.availabilityThousandths?.toLong()
        UnifiedSortKey.NAME -> null
    }

    private fun comparator(key: UnifiedSortKey, direction: UnifiedSortDirection,
                           nameKeys: Map<String, String>):
        Comparator<UnifiedTransferObservation> = Comparator { a, b ->
        val primary = when (key) {
            UnifiedSortKey.NAME -> TransferSortOrdering.compareKnown(nameKeys.getValue(a.displayName),
                nameKeys.getValue(b.displayName), direction)
            else -> {
                TransferSortOrdering.compareKnown(sortValue(a, key), sortValue(b, key), direction)
            }
        }
        if (primary != 0) primary
        else a.key.environment.value.compareTo(b.key.environment.value).takeIf { it != 0 }
            ?: a.key.infoHash.compareTo(b.key.infoHash)
    }

}

/**
 * Totals over shown rows from complete, freshly observed LIVE sources only.
 * Out-of-date, offline, incomplete, locked and timestamp-less sources are
 * excluded and counted. Unreported rates are unknown, never measured zero.
 */
data class UnifiedTransferTotals(
    val liveRows: Int,
    val downloadBytesPerSecond: Long,
    val uploadBytesPerSecond: Long,
    val rowsWithUnknownRate: Int,
    val excludedEnvironments: Int,
    /** True when a valid total exceeds Long.MAX_VALUE; the formatted rate is not exact. */
    val downloadTotalBeyondRange: Boolean = false,
    val uploadTotalBeyondRange: Boolean = false
) {
    companion object {
        fun of(result: UnifiedTransferQueryResult): UnifiedTransferTotals {
            val eligible = result.sources.mapNotNullTo(HashSet()) { source ->
                source.environment.takeIf { source.canClaimCompleteLiveInventory }
            }
            var rows = 0
            var unknown = 0
            var download = 0L
            var upload = 0L
            var downloadOverflow = false
            var uploadOverflow = false
            for (row in result.transfers) {
                if (row.key.environment !in eligible) continue
                rows++
                val down = row.downloadBytesPerSecond
                val up = row.uploadBytesPerSecond
                if (down == null || up == null) unknown++
                // Saturation is reported independently for each rate.
                if (down != null) {
                    if (down > Long.MAX_VALUE - download) {
                        download = Long.MAX_VALUE
                        downloadOverflow = true
                    } else download += down
                }
                if (up != null) {
                    if (up > Long.MAX_VALUE - upload) {
                        upload = Long.MAX_VALUE
                        uploadOverflow = true
                    } else upload += up
                }
            }
            return UnifiedTransferTotals(
                liveRows = rows,
                downloadBytesPerSecond = download,
                uploadBytesPerSecond = upload,
                rowsWithUnknownRate = unknown,
                excludedEnvironments = result.sources.size - eligible.size + result.missingSelectedEnvironments.size,
                downloadTotalBeyondRange = downloadOverflow,
                uploadTotalBeyondRange = uploadOverflow)
        }
    }
}
