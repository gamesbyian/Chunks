package io.github.gamesbyian.chunks

import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.rpc.FullJob
import io.github.gamesbyian.chunks.model.TorrentIdentity
import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalCapResult
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.engine.LocalSlot
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFileLayout
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferCap
import io.github.gamesbyian.chunks.rpc.OwnSpeedLimit
import io.github.gamesbyian.chunks.rpc.ClientPostWritePendingException
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.LocalJobRegistration
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.QueueOrderTarget
import io.github.gamesbyian.chunks.rpc.QueuePositionTarget
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.NumberedQueueClient
import io.github.gamesbyian.chunks.rpc.ReviewedQueueRoster
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.moveReviewedStoppedQueue
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The device's own libtorrent engine on the ONE shared [TorrentClient] port,
 * so Local and every remote engine use the same application workflow
 * ([io.github.gamesbyian.chunks.rpc.ClientOperations]: capability gate →
 * exact precondition → one write → exact readback → Verified / Pending /
 * Uncertain / Refused) and the same job-only Copy/Move receipt.
 *
 * Every write delegates to an existing guarded [LocalTorrentEngine] method
 * (checked Add path survey, first-Start fence, exact native review token
 * for Remove, independent delete-data readback) — no second native code path.
 * Each write holds the process-wide [LocalMutationFence], exactly like the
 * device screen and Combined Details, so a stale list on another surface can
 * never authorize a competing change. Capability differences (no folder
 * relocation; Recheck only while stopped) are reported, never emulated.
 */
internal class LocalTorrentClient(
    /** The running engine, or null. Reads never start networking. */
    private val engine: () -> LocalTorrentEngine?,
    /** Starts the engine for an explicit Add (production: LocalEngineHolder.get). */
    private val engineForAdd: () -> LocalTorrentEngine = { engine() ?: throw ClientRefusedException(ENGINE_UNAVAILABLE) },
    private val places: LocalClientPlaces,
    private val fence: LocalWriteFence = LocalWriteFence.of(LocalMutationFence.revision),
    /** Called after a verified payload Start (production: keep the foreground service up). */
    private val onPayloadStarted: () -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val deleteReadbackTimeoutMs: Long = 15_000L,
    private val saveQueue: ((LocalTorrentEngine, LocalQueueActivity, LocalSlot, Int) -> Boolean)? = null,
    private val speedConfirmedForStart: (LocalTorrentEngine) -> Boolean = { true },
    /** The one exact v2 or hybrid job whose file priorities this instance may change; null allows v1 jobs only. */
    private val verified: io.github.gamesbyian.chunks.model.TorrentIdentity? = null
) : TorrentClient, NumberedQueueClient, io.github.gamesbyian.chunks.rpc.ReviewedLocalLifecycle,
    io.github.gamesbyian.chunks.rpc.FullIdentityJobPort {
    override val kind = TorrentClientKind.LOCAL
    // removeChecked returns normally only after the native exact-file readback reports ABSENT.
    override val verifiesPayloadDeletionOnReturn = true
    override val provesNoSharedPayloadBeforeDelete = true // LocalTorrentEngine.removeWithDataIfMatching surveys every native job

    override suspend fun session(): ClientSessionInfo = withContext(io) {
        ClientSessionInfo(
            kind = kind,
            version = tr("local_torrent_client.libtorrent_libtorrent4j", "libtorrent (libtorrent4j)"),
            defaultDownloadDirectory = places.defaultDirectory(),
            capabilities = CAPABILITIES,
            filePriorities = ClientFilePriority.entries.toSet()
        )
    }

    override suspend fun torrents(): List<ClientTorrent> = withContext(io) {
        val running = engine() ?: throw IOException(ENGINE_UNAVAILABLE)
        // A dropped native handle must never look like an absent transfer.
        val rows = running.completePolicyInventory() ?: throw IOException(tr("local_torrent_client.the_local_inventory_is_not_complete_right",
            "The local inventory is not complete right now"))
        rows.map(::torrentOf)
    }

    override suspend fun nativeQueue(): NativeQueue? = withContext(io) {
        if (saveQueue == null) return@withContext null
        val live = engine() ?: return@withContext null
        val observed = live.queueActivity() ?: return@withContext null
        observed.asNativeQueue()
    }

    override suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) {
        val observed = reviewed.localActivity ?: throw ClientRefusedException(tr("local_torrent_client.refresh_this_devices_queue",
            "Refresh this device’s queue"))
        val save = saveQueue ?: throw ClientRefusedException(tr("local_torrent_client.local_queue_settings_unavailable",
            "Local queue settings unavailable"))
        ClientQueueEditor.representable(reviewed, field, target)?.let { throw ClientRefusedException(it) }
        val slot = when (field) {
            QueueField.DOWNLOADS -> LocalSlot.DOWNLOADS
            QueueField.SEEDS -> LocalSlot.SEEDS
            QueueField.TOTAL -> LocalSlot.OVERALL
            QueueField.CHECKING -> LocalSlot.CHECKING
            QueueField.SLOW_DOWNLOAD, QueueField.SLOW_UPLOAD, QueueField.SLOW_SECONDS -> throw ClientRefusedException(tr("common.qbittorrent_setting_only",
                "qBittorrent setting only"))
            QueueField.STALLED_MINUTES, QueueField.QUEUEING, QueueField.EXEMPT_SLOW -> throw ClientRefusedException(tr("local_torrent_client.use_local_queue_settings",
                "Use Local queue settings"))
        }
        val count = when (target) {
            QueueTarget.Unlimited -> -1
            is QueueTarget.Slots -> target.count.toInt()
            is QueueTarget.StoredSlots, is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> throw ClientRefusedException(tr("common.choose_a_limit",
                "Choose a limit"))
        }
        write { running ->
            if (!save(running, observed, slot, count))
                throw ClientRefusedException(tr("local_torrent_client.queue_or_management_state_changed_review_again",
                    "Queue or management state changed. Review again"))
        }
    }

    override suspend fun queueRoster(): ReviewedQueueRoster = withContext(io) {
        val running = engine() ?: throw IOException(ENGINE_UNAVAILABLE)
        running.reviewedNativeQueue().also {
            if (engine() !== running) throw IOException(ENGINE_UNAVAILABLE)
        }
    }

    override suspend fun moveInStoppedQueue(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderMove
    ): ClientOperationOutcome = moveStopped(hash, reviewed, direction)

    override fun ordersQueue(version: String?) = true

    override suspend fun moveToStoppedPosition(
        hash: String, reviewed: ReviewedQueueRoster, target: QueuePositionTarget
    ): ClientOperationOutcome = moveStopped(hash, reviewed, target)

    /** The journal, authorization and result use the full key. Only the native handle lookup uses the locator. */
    internal suspend fun moveVerifiedQueue(
        local: LocalFolderOwner, reviewed: ReviewedQueueRoster, target: QueueOrderTarget,
        owner: ProtocolOperationReceiptOwner, current: () -> Boolean
    ): ClientOperationOutcome = withContext(io) {
        val environment = EnvironmentSnapshots.LOCAL
        val id = UnifiedTransferKey.verified(environment, local.identity).storedIdentity()
        val key = ProtocolOperationReceiptOwner.Key(environment.value, id)
        val locator = local.identity.legacyLocator()
        if (local.identity.v2 == null || local.token.isBlank() || !current() || reviewed.move(locator, target, local) == null)
            return@withContext ClientOperationOutcome.Refused(id, tr("local_torrent_client.review_this_stopped_registration_again",
                "Review this stopped registration again"))
        val ticket = owner.begin(key, local.token, ProtocolOperationKind.QUEUE_ORDER)
            ?: return@withContext ClientOperationOutcome.Refused(id, tr("common.check_the_previous_operation_first",
                "Check the previous operation first"))
        try {
            val result = withContext(ClientOperationWriteBoundary {
                if (!current() || !owner.possibleWrite(ticket)) throw ClientRefusedException(tr("local_torrent_client.queue_review_changed",
                    "Queue review changed"))
            }) { moveStopped(locator, reviewed, target, local) }
            val outcome = if (result.hash != locator) ClientOperationOutcome.Uncertain(id, tr("local_torrent_client.unexpected_queue_response",
                "Unexpected queue response"))
                else result.under(id)
            owner.complete(ticket, outcome)
            if (owner.receipt(key)?.clearancePending == true)
                ClientOperationOutcome.Uncertain(id, tr("local_torrent_client.queue_receipt_could_not_be_cleared",
                    "Queue receipt could not be cleared")) else outcome
        } finally { owner.cancel(ticket) }
    }

    private suspend fun moveStopped(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderTarget, local: LocalFolderOwner? = null
    ): ClientOperationOutcome = withContext(io) {
        val exact = ClientHashes.requireHash(hash)
        val running = engine() ?: return@withContext ClientOperationOutcome.Refused(exact, ENGINE_UNAVAILABLE)
        if (!fence.begin()) return@withContext ClientOperationOutcome.Refused(exact, LOCKED)
        val caller = coroutineContext
        try {
            moveReviewedStoppedQueue(exact, reviewed, direction, QUEUE_READBACK_DELAYS_MS, local = local) { selected, beforeWrite ->
                running.moveReviewedNativeQueue(selected, reviewed, direction, local) {
                    caller.ensureActive()
                    if (engine() !== running) throw ClientRefusedException(ENGINE_UNAVAILABLE)
                    beforeWrite()
                }
            }
        } finally {
            fence.settle()
        }
    }

    internal suspend fun queueMembership(stored: String): Boolean = withContext(io) {
        val live = engine() ?: throw IOException(ENGINE_UNAVAILABLE)
        val found = readLocalQueueMembership(live, stored)
        if (engine() !== live) throw IOException(ENGINE_UNAVAILABLE)
        found
    }

    override suspend fun torrent(hash: String): ClientTorrent? = withContext(io) {
        val exact = ClientHashes.requireHash(hash)
        val running = engine() ?: throw IOException(ENGINE_UNAVAILABLE)
        running.exactStatus(exact)?.let(::torrentOf)
    }

    override suspend fun files(hash: String): List<ClientFile> = withContext(io) {
        val exact = ClientHashes.requireHash(hash)
        val running = engine() ?: throw IOException(ENGINE_UNAVAILABLE)
        val status = running.status(exact) ?: throw IOException(tr("common.transfer_is_not_in_this_client",
            "Transfer is not in this client"))
        if (!status.metadataKnown) return@withContext emptyList()
        val files = running.files(exact) ?: throw IOException(tr("local_torrent_client.this_transfers_files_could_not_be_read",
            "This transfer's files could not be read"))
        files.map(::fileOf)
    }

    override suspend fun searchFiles(hash: String, maxFiles: Int): List<ClientFile> = withContext(io) {
        val exact = ClientHashes.requireHash(hash)
        val running = engine() ?: throw IOException(ENGINE_UNAVAILABLE)
        val status = running.status(exact) ?: throw IOException(tr("common.transfer_is_not_in_this_client",
            "Transfer is not in this client"))
        if (!status.metadataKnown) return@withContext emptyList()
        val files = running.readSearchFiles(exact, maxFiles)
            ?: throw IOException(tr("local_torrent_client.this_transfers_file_roster_could_not_be",
                "This transfer's file roster could not be confirmed"))
        if (engine() !== running) throw IOException(tr("local_torrent_client.local_engine_changed_during_file_search",
            "Local engine changed during file search"))
        files.map(::fileOf)
    }

    override suspend fun add(request: ClientAddRequest) {
        val hash = request.source.infoHash
        if (request.hasFileChoices) {
            val source = request.source as? ClientAddSource.TorrentFile
                ?: throw ClientRefusedException(tr("common.file_choices_need_reviewed_metainfo", "File choices need reviewed metainfo"))
            if (!ClientFileLayout.reviewMatches(source.preview, request.reviewedChoices.mapValues { it.value.path }))
                throw ClientRefusedException(tr("common.file_choices_no_longer_match_the_reviewed",
                    "File choices no longer match the reviewed metainfo; nothing was added"))
        }
        val folder = withContext(io) {
            RemoteWriteOwnerFence.check()
            places.resolve(request.directory)
        } ?: throw ClientRefusedException(
                if (request.directory == null) tr("local_torrent_client.no_verified_download_location_on_this_device",
                    "No verified download location on this device")
                else tr("local_torrent_client.that_folder_is_not_a_verified_download",
                    "That folder is not a verified download location on this device"))
        write(forAdd = true) { running ->
            if (request.startNow) requireStartLimits(running)
            RemoteWriteOwnerFence.check()
            fun refusedOrUncertain(added: LocalAddResult.Refused): Nothing {
                // A Refused after the native write boundary (read-back or
                // stop-enforcement failure) can leave a registered handle.
                if (running.status(hash) == null) throw ClientRefusedException(added.reason)
                throw ClientWriteUncertainException(tr("local_torrent_client.the_local_engine_did_not_confirm_this",
                    "The local engine did not confirm this Add"))
            }
            when (val source = request.source) {
                is ClientAddSource.Magnet -> {
                    val added = running.addMagnet(source.uri, folder, autoStartAfterMetadata = request.startNow)
                    if (added is LocalAddResult.Refused) refusedOrUncertain(added)
                    if (request.startNow) notifyStarted() // payload starts after metadata
                }
                is ClientAddSource.TorrentFile -> {
                    // The ONE native Local Add sequence, shared with the device screen.
                    val result = LocalAddExecution.torrent(running, source.bytes, folder,
                        skipsRequested = request.skippedFiles.isNotEmpty(),
                        reviewedSkips = { files ->
                            ClientFileLayout.match(files.map(::fileOf), source.preview, request.skippedFiles)
                                ?.let { matched -> files.filter { it.index in matched } }
                        },
                        startNow = request.startNow,
                        beforeStart = { RemoteWriteOwnerFence.check() },
                        reviewedPriorities = request.filePriorities.takeIf { it.isNotEmpty() }?.let { reviewed ->
                            { files ->
                                ClientFileLayout.match(files.map(::fileOf), source.preview, reviewed.mapValues { (_, c) -> c.path })
                                    ?.let { reviewed.mapValues { (_, c) -> nativePriority(c.priority) } }
                            }
                        })
                    (result.added as? LocalAddResult.Refused)?.let(::refusedOrUncertain)
                    if (result.skipOutcome == LocalFileBatchOutcome.UNCERTAIN ||
                        result.priorityOutcome == LocalFileBatchOutcome.UNCERTAIN)
                        throw ClientWriteUncertainException(tr("local_torrent_client.added_stopped_file_choices_not_confirmed",
                            "Added stopped; file choices not confirmed"))
                    // Not confirmed: registered stopped; the shared readback reports it.
                    when (result.start?.outcome) {
                        LocalCommandOutcome.VERIFIED -> notifyStarted()
                        LocalCommandOutcome.UNCERTAIN -> throw ClientWriteUncertainException(tr("common.added_start_was_not_confirmed",
                            "Added; Start was not confirmed"))
                        // Registered stopped (e.g. the destination holds unreviewed
                        // files). The shared readback reports Start as not observed.
                        else -> Unit
                    }
                }
            }
        }
    }

    override suspend fun setStarted(hash: String, started: Boolean) =
        setStartedReviewed(hash, started, torrent(hash)?.localRegistration)

    private fun reviewedV1(running: LocalTorrentEngine, exact: String, registration: LocalJobRegistration?): LocalTransferStatus {
        val row = running.exactStatus(exact) ?: throw ClientRefusedException(tr("common.transfer_is_not_in_this_client",
            "Transfer is not in this client"))
        if (row.nativeReviewToken.isBlank() || torrentOf(row).localRegistration != registration ||
            row.verifiedV2Identity != null || (row.metadataKnown && row.identityUnresolved))
            throw ClientRefusedException(tr("local_torrent_client.review_this_registration_in_local_details",
                "Review this registration in Local Details"))
        return row
    }

    internal suspend fun stoppedRouteOwner(hash: String, registration: LocalJobRegistration,
        layout: List<io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile>? = null): Boolean = withContext(io) {
        stillStoppedAndWanted(hash, registration, layout, null)
    }

    /** [identity] is the complete one of a v2 or hybrid job, and null for v1. Reads only the engine's own memory. */
    internal fun stillStoppedAndWanted(hash: String, registration: LocalJobRegistration,
        layout: List<io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile>?, identity: TorrentIdentity?): Boolean {
        val running = engine() ?: return false
        fun sameStoppedJob(): Boolean {
            val row = running.exactStatus(hash) ?: return false
            return row.metadataKnown && row.stopped && !row.stopsAfterCheck && row.error == null &&
                !row.identityUnresolved && row.verifiedV2Identity == identity && row.infoHash == hash &&
                LocalJobRegistration(row.nativeReviewToken, row.savePath) == registration && running.registrationCurrent(row)
        }
        return synchronized(running) {
            if (!sameStoppedJob()) return@synchronized false
            if (layout == null) return@synchronized true
            // A skipped neighbor can share a wanted piece. Never infer file selection from total bytes.
            val limit = TorrentMetainfoReader.MAX_ROUTED_FILES
            val native = running.readFilePriorities(hash, limit) ?: return@synchronized false
            native.size == layout.size && layout.size in 1..limit && native.indices.all { i ->
                val file = native[i]
                // Alignment files of a hybrid take an index of their own.
                (file.index == i || identity != null) && file.wanted && file.priority in 1..7 &&
                    file.path == layout[i].path && file.sizeBytes == layout[i].sizeBytes
            } && sameStoppedJob()
        } && engine() === running
    }

    override suspend fun setStartedReviewed(hash: String, started: Boolean, registration: LocalJobRegistration?) {
        val exact = ClientHashes.requireHash(hash)
        write { running ->
            if (started) {
                requireStartLimits(running)
                RemoteWriteOwnerFence.check()
            }
            val row = reviewedV1(running, exact, registration)
            if (started && !row.metadataKnown && running.exportMagnetWithoutMetadata(exact) == null)
                throw ClientRefusedException(tr("local_torrent_client.review_magnet_topics_and_selected_files_in",
                    "Review magnet topics and selected files in Local Details first"))
            if (started && row.selectionHeld) throw ClientRefusedException(tr("local_torrent_client.review_selected_files_in_local_details_first",
                "Review selected files in Local Details first"))
            if (row.stopped != started) return@write
            val result = running.toggleReviewed(row)
            when (result.outcome) {
                LocalCommandOutcome.VERIFIED -> if (started) notifyStarted()
                    // Best-effort durable Stop checkpoint; a failed save never
                    // turns a verified Stop into an unknown command.
                    else result.status?.let { stopped -> runCatching { running.saveReviewedStop(stopped) } }
                LocalCommandOutcome.NOT_FOUND -> throw ClientRefusedException(tr("common.transfer_is_not_in_this_client",
                    "Transfer is not in this client"))
                LocalCommandOutcome.REFUSED -> throw ClientRefusedException(
                    result.refusalReason ?: if (started) tr("local_torrent_client.the_local_engine_refused_start_review_this",
                        "The local engine refused Start; review this transfer's folder first")
                    else tr("local_torrent_client.the_local_engine_refused_stop", "The local engine refused Stop"))
                LocalCommandOutcome.UNCERTAIN -> throw ClientWriteUncertainException(tr("local_torrent_client.local_lifecycle_change_not_confirmed",
                    "Local lifecycle change not confirmed"))
            }
        }
    }

    private fun requireStartLimits(running: LocalTorrentEngine) {
        if (!speedConfirmedForStart(running)) throw ClientRefusedException(
            tr("common.the_local_speed_limits_could_not_be",
                "The Local speed limits could not be verified. Review Speed limits before starting."))
    }

    override suspend fun remove(hash: String, deleteData: Boolean) =
        removeReviewed(hash, deleteData, torrent(hash)?.localRegistration)

    override suspend fun removeReviewed(hash: String, deleteData: Boolean, registration: LocalJobRegistration?) {
        if (registration == null) throw ClientRefusedException(tr("local_torrent_client.missing_local_removal_review",
            "Missing Local removal review"))
        removeChecked(hash, deleteData, reviewedOwner = registration) {}
    }

    override suspend fun removeJob(hash: String, beforeWrite: () -> Unit) =
        removeChecked(hash, deleteData = false, beforeWrite = beforeWrite)

    /** This job's own limit, bound to its registration and folder; null when it has no verified metadata. */
    suspend fun ownSpeedLimit(identity: TorrentIdentity, upload: Boolean): OwnSpeedLimit? = withContext(io) {
        val running = engine() ?: return@withContext null
        val row = running.status(identity.legacyLocator())?.takeIf { it.metadataKnown && !it.identityUnresolved } ?: return@withContext null
        if ((row.verifiedV2Identity ?: TorrentIdentity(row.infoHash, null)) != identity) return@withContext null
        val cap = running.transferCap(LocalFolderOwner(identity, row.nativeReviewToken, row.savePath), upload)
            ?: return@withContext null
        OwnSpeedLimit(cap.bytes.toLong(), 1024L) { target ->
            val key = identity.storedIdentity()
            // Throws, before anything changes, when the reviewed connections are no longer current.
            RemoteWriteOwnerFence.check()
            if (target !in 0..LocalTransferCap.MAX)
                ClientOperationOutcome.Refused(key, tr("local_torrent_client.this_limit_is_outside_what_this_device",
                    "This limit is outside what this device can hold"))
            else when (withContext(io) { running.applyTransferCap(cap, target.toInt()) { true } }) {
                LocalCapResult.SAVED, LocalCapResult.UNCHANGED -> ClientOperationOutcome.Verified(key, null)
                LocalCapResult.LIVE -> ClientOperationOutcome.Pending(key, null, tr("local_torrent_client.the_limit_applies_now_but_was_not",
                    "The limit applies now but was not saved for a restart"))
                LocalCapResult.REFUSED -> ClientOperationOutcome.Refused(key, tr("common.the_transfer_changed", "The transfer changed"))
                LocalCapResult.UNKNOWN -> ClientOperationOutcome.Uncertain(key, tr("common.the_limit_was_not_confirmed",
                    "The limit was not confirmed"))
            }
        }
    }

    override suspend fun fullJob(identity: TorrentIdentity): FullJob? = withContext(io) {
        fullJobIn(engine() ?: throw IOException(ENGINE_UNAVAILABLE), identity)
    }

    /** Absence needs the complete native inventory; a different job at this locator is never a miss. */
    private fun fullJobIn(running: LocalTorrentEngine, identity: TorrentIdentity): FullJob? {
        requireNotNull(identity.v2)
        val locator = identity.legacyLocator()
        val row = running.exactStatus(locator) ?: run {
            val inventory = running.completeIdentityInventory()
                ?: throw IOException(tr("local_torrent_client.the_local_inventory_is_not_complete_right",
                    "The local inventory is not complete right now"))
            if (locator in inventory) throw IOException(tr("local_torrent_client.the_local_inventory_changed_during_the_read",
                "The local inventory changed during the read"))
            return null
        }
        if (row.verifiedV2Identity != identity || row.identityUnresolved || !row.metadataKnown ||
            row.nativeReviewToken.isBlank()) throw IOException(tr("local_torrent_client.review_this_registration_in_local_details",
                "Review this registration in Local Details"))
        return FullJob(identity, row.name.ifBlank { locator }, runStateOf(row), row.savePath,
            LocalJobRegistration(row.nativeReviewToken, row.savePath))
    }

    override suspend fun fullDefinition(job: FullJob): ByteArray? = withContext(io) {
        val running = engine() ?: return@withContext null
        running.exportTorrentFile(job.identity.legacyLocator())
            ?.takeIf { fullJobIn(running, job.identity)?.registration == job.registration }
    }

    override suspend fun addFullStopped(
        identity: TorrentIdentity, definition: ByteArray, approvedFolder: String?, beforeWrite: () -> Unit
    ): ClientOperationOutcome {
        val key = identity.storedIdentity()
        var sent = false
        return try {
            val folder = withContext(io) { places.resolve(null) }
                ?: return ClientOperationOutcome.Refused(key, tr("local_torrent_client.no_verified_download_location_on_this_device",
                    "No verified download location on this device"))
            if (approvedFolder != null && folder.path != approvedFolder)
                return ClientOperationOutcome.Refused(key, tr("local_torrent_client.this_devices_download_location_changed_nothing_was",
                    "This device's download location changed; nothing was added"))
            var added: LocalAddResult? = null
            write(forAdd = true) { running ->
                if (fullJobIn(running, identity) != null) throw ClientRefusedException(tr("local_torrent_client.this_device_already_has_this_job",
                    "This device already has this job"))
                RemoteWriteOwnerFence.check()
                beforeWrite()
                sent = true
                added = LocalAddExecution.torrent(running, definition, folder, skipsRequested = false,
                    reviewedSkips = { null }, startNow = false, reviewedFileIdentity = identity).added
            }
            val row = fullJob(identity)
            (added as? LocalAddResult.Refused)?.let {
                // Nothing registered is a refusal; anything left behind stays uncertain.
                return if (row == null) ClientOperationOutcome.Refused(key, it.reason)
                else ClientOperationOutcome.Uncertain(key, tr("local_torrent_client.the_local_engine_did_not_confirm_this",
                    "The local engine did not confirm this Add"))
            }
            // A stopped Add may still be hash-checking files already in the folder; it stops by itself.
            if (row != null && row.runState in setOf(ClientRunState.STOPPED, ClientRunState.CHECKING))
                ClientOperationOutcome.Verified(key, null)
            else ClientOperationOutcome.Pending(key, null, tr("local_torrent_client.check_the_stopped_registration_on_this_device",
                "Check the stopped registration on this device"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: ClientRefusedException) {
            ClientOperationOutcome.Refused(key, refused.message ?: tr("local_torrent_client.nothing_was_added", "Nothing was added"))
        } catch (_: Exception) {
            if (sent) ClientOperationOutcome.Uncertain(key, tr("local_torrent_client.the_local_engine_did_not_confirm_this",
                "The local engine did not confirm this Add"))
            else ClientOperationOutcome.Refused(key, tr("local_torrent_client.this_device_could_not_be_checked_nothing",
                "This device could not be checked; nothing was added"))
        }
    }

    override suspend fun removeFullJob(job: FullJob, beforeWrite: () -> Unit): ClientOperationOutcome {
        val key = job.identity.storedIdentity()
        var sent = false
        return try {
            val locator = job.identity.legacyLocator()
            write { running ->
                val row = running.exactStatus(locator)
                if (row == null || fullJobIn(running, job.identity)?.registration != job.registration)
                    throw ClientRefusedException(tr("common.the_source_job_changed_source_kept", "The source job changed; source kept"))
                RemoteWriteOwnerFence.check()
                beforeWrite()
                sent = true
                if (!running.removeKeepingDataIfMatching(locator, row.name, row.savePath, row.nativeReviewToken))
                    throw ClientWriteUncertainException(tr("local_torrent_client.local_remove_not_confirmed", "Local Remove not confirmed"))
            }
            if (fullJob(job.identity) == null) ClientOperationOutcome.Verified(key, null)
            else ClientOperationOutcome.Pending(key, null, tr("common.still_registered", "Still registered"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: ClientRefusedException) {
            ClientOperationOutcome.Refused(key, refused.message ?: tr("local_torrent_client.source_job_kept", "Source job kept"))
        } catch (_: Exception) {
            if (sent) ClientOperationOutcome.Uncertain(key, tr("common.check_the_original_job_without_retrying",
                "Check the original job without retrying"))
            else ClientOperationOutcome.Refused(key, tr("common.could_not_verify_the_source_before_removing",
                "Could not verify the source before removing its job"))
        }
    }

    override suspend fun removeCopiedJob(hash: String, original: LocalJobRegistration?, beforeWrite: () -> Unit) {
        if (original == null) throw ClientRefusedException(tr("local_torrent_client.missing_local_copy_receipt",
            "Missing Local Copy receipt"))
        removeChecked(hash, deleteData = false, original = original, beforeWrite = beforeWrite)
    }

    private suspend fun removeChecked(hash: String, deleteData: Boolean,
        original: LocalJobRegistration? = null, reviewedOwner: LocalJobRegistration? = null, beforeWrite: () -> Unit) {
        val exact = ClientHashes.requireHash(hash)
        write { running ->
            val reviewed = running.status(exact) ?: throw ClientRefusedException(tr("common.transfer_is_not_in_this_client",
                "Transfer is not in this client"))
            if (reviewed.nativeReviewToken.isBlank() || !reviewed.savePath.startsWith("/"))
                throw ClientRefusedException(tr("local_torrent_client.this_transfers_identity_cannot_be_verified_right",
                    "This transfer's identity cannot be verified right now"))
            if (reviewedOwner != null && (reviewedOwner != torrentOf(reviewed).localRegistration ||
                    reviewed.verifiedV2Identity != null || reviewed.metadataKnown && reviewed.identityUnresolved))
                throw ClientRefusedException(tr("local_torrent_client.review_this_registration_in_local_details_before",
                    "Review this registration in Local Details before removing it"))
            if (original != null && (original != torrentOf(reviewed).localRegistration ||
                    (reviewed.metadataKnown && reviewed.identityUnresolved) || reviewed.verifiedV2Identity != null ||
                    (!reviewed.metadataKnown && running.exportMagnetWithoutMetadata(exact) == null)))
                throw ClientRefusedException(tr("local_torrent_client.the_copied_local_registration_changed_source_kept",
                    "The copied Local registration changed. Source kept."))
            if (!deleteData) {
                beforeWrite()
                when (running.removeKeepingDataReviewed(exact, reviewed.name, reviewed.savePath, reviewed.nativeReviewToken)) {
                    LocalDeleteDataDispatch.REQUESTED -> Unit
                    LocalDeleteDataDispatch.UNCERTAIN, LocalDeleteDataDispatch.NOT_FOUND ->
                        throw ClientWriteUncertainException(tr("local_torrent_client.local_remove_not_confirmed", "Local Remove not confirmed"))
                    LocalDeleteDataDispatch.REFUSED -> throw ClientRefusedException(tr("local_torrent_client.the_local_engine_refused_remove",
                        "The local engine refused Remove"))
                }
                return@write
            }
            if (!reviewed.metadataKnown)
                throw ClientRefusedException(tr("local_torrent_client.remove_data_needs_this_transfers_file_list",
                    "Remove + data needs this transfer's file list"))
            val receipt = running.removeReviewedPayload(reviewed)
            when (receipt.dispatch) {
                LocalDeleteDataDispatch.REFUSED ->
                    throw ClientRefusedException(tr("local_torrent_client.remove_data_refused",
                        "Remove + data refused: {reason}",
                        (receipt.reason ?: tr("local_torrent_client.review_is_stale",
                        "review is stale"))))
                LocalDeleteDataDispatch.NOT_FOUND -> throw ClientRefusedException(tr("common.transfer_is_not_in_this_client",
                    "Transfer is not in this client"))
                LocalDeleteDataDispatch.REQUESTED, LocalDeleteDataDispatch.UNCERTAIN -> Unit
            }
            when (receipt.awaitReadback(deleteReadbackTimeoutMs)) {
                LocalDeleteDataReadback.ABSENT -> Unit
                LocalDeleteDataReadback.UNAVAILABLE -> throw ClientPostWritePendingException(
                    tr("local_torrent_client.deletion_of_downloaded_files_is_not_yet",
                        "Deletion of downloaded files is not yet independently verified"))
                LocalDeleteDataReadback.STILL_PRESENT, LocalDeleteDataReadback.NATIVE_FAILED ->
                    throw ClientWriteUncertainException(tr("local_torrent_client.native_deletion_did_not_finish_some_files",
                        "Native deletion did not finish; some files remain"))
            }
        }
    }

    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) =
        setFilePriorities(hash, priorities) { true }

    override suspend fun setFilePriorities(
        hash: String,
        priorities: Map<Int, ClientFilePriority>,
        validateSnapshot: (List<ClientFile>) -> Boolean
    ) {
        val exact = ClientHashes.requireHash(hash)
        write { running ->
            val current = running.files(exact) ?: throw ClientRefusedException(tr("local_torrent_client.files_are_not_available",
                "Files are not available"))
            if (!current.map { it.index }.toSet().containsAll(priorities.keys) ||
                !validateSnapshot(current.map(::fileOf)))
                throw ClientRefusedException(tr("common.file_list_changed_refresh_first", "File list changed; refresh first"))
            val changes = current.mapNotNull { file ->
                val wanted = priorities[file.index] ?: return@mapNotNull null
                if (priorityOf(file) == wanted) return@mapNotNull null
                file.index to if (wanted == ClientFilePriority.SKIP) 0 else nativePriority(wanted)
            }.toMap()
            RemoteWriteOwnerFence.check()
            when (running.applyClientPriorities(exact, current, changes, verified)) {
                LocalFileBatchOutcome.VERIFIED, LocalFileBatchOutcome.UNCHANGED -> Unit
                LocalFileBatchOutcome.STALE_REVIEW -> throw ClientRefusedException(tr("local_torrent_client.review_this_transfer_in_local_details",
                    "Review this transfer in Local Details"))
                LocalFileBatchOutcome.NOT_FOUND -> throw ClientRefusedException(tr("common.transfer_is_not_in_this_client",
                    "Transfer is not in this client"))
                LocalFileBatchOutcome.UNCERTAIN -> throw ClientWriteUncertainException(tr("local_torrent_client.local_file_priorities_or_save_not_confirmed",
                    "Local file priorities or save not confirmed"))
            }
        }
    }

    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) {
        throw ClientRefusedException(tr("local_torrent_client.changing_a_local_transfers_folder_is_not",
            "Changing a local transfer's folder is not supported here"))
    }

    override val observesRecheckCompletionOnReturn = true

    override suspend fun recheck(hash: String) = recheckReviewed(hash, torrent(hash)?.localRegistration)

    override suspend fun recheckReviewed(hash: String, registration: LocalJobRegistration?) {
        val exact = ClientHashes.requireHash(hash)
        write { running ->
            when (running.recheckRegistration(reviewedV1(running, exact, registration)).outcome) {
                LocalCommandOutcome.VERIFIED -> Unit
                LocalCommandOutcome.REFUSED -> throw ClientRefusedException(tr("local_torrent_client.stop_this_transfer_before_rechecking_it",
                    "Stop this transfer before rechecking it"))
                LocalCommandOutcome.NOT_FOUND -> throw ClientRefusedException(tr("common.transfer_is_not_in_this_client",
                    "Transfer is not in this client"))
                LocalCommandOutcome.UNCERTAIN -> throw ClientWriteUncertainException(tr("local_torrent_client.local_recheck_not_confirmed",
                    "Local recheck not confirmed"))
            }
        }
    }

    /** The job's own exported metainfo (exact info dictionary). Never logged. */
    override suspend fun transferSource(hash: String): ClientAddSource? = withContext(io) {
        val exact = ClientHashes.requireHash(hash)
        val running = engine() ?: return@withContext null
        // Faithful .torrent when metadata exists; a still-fetching magnet job
        // re-creates as libtorrent's own magnet (as Transmission exports its own).
        running.exportTorrentFile(exact)?.let { bytes ->
            return@withContext runCatching { ClientAddSource.TorrentFile(bytes) }.getOrNull()
                ?.takeIf { it.infoHash == exact }
        }
        running.exportMagnetWithoutMetadata(exact)?.let { magnet ->
            runCatching { ClientAddSource.Magnet(magnet) }.getOrNull()?.takeIf { it.infoHash == exact }
        }
    }

    private fun notifyStarted() { runCatching { onPayloadStarted() } }

    /** One fenced native change; the fence settles even on failure, never retried. */
    private suspend fun write(forAdd: Boolean = false, block: suspend (LocalTorrentEngine) -> Unit) =
        withContext(io) {
            RemoteWriteOwnerFence.check()
            val running = if (forAdd) engineForAdd() else engine() ?: throw ClientRefusedException(ENGINE_UNAVAILABLE)
            if (!fence.begin()) throw ClientRefusedException(LOCKED)
            try {
                RemoteWriteOwnerFence.check()
                block(running)
            } finally { fence.settle() }
        }

    internal companion object {
        val ENGINE_UNAVAILABLE: String get() = tr("common.the_local_engine_is_not_running", "The local engine is not running")
        val LOCKED: String get() = tr("local_torrent_client.another_change_to_this_devices_transfers_is",
            "Another change to this device's transfers is in progress; refresh first")
        private val QUEUE_READBACK_DELAYS_MS = listOf(0L, 100L, 300L, 600L)

        val CAPABILITIES = setOf(
            ClientCapability.ADD_TORRENT_FILE, ClientCapability.ADD_MAGNET,
            ClientCapability.ADD_STOPPED, ClientCapability.ADD_TO_DIRECTORY,
            ClientCapability.START_STOP, ClientCapability.FILE_PRIORITIES,
            ClientCapability.REMOVE, ClientCapability.REMOVE_WITH_DATA,
            ClientCapability.RECHECK, ClientCapability.EXPORT_JOB,
            ClientCapability.ADD_WITH_FILE_CHOICES
        )

        /** libtorrent 0..7 onto the shared four levels (1 Low, 4 Normal, 7 High). */
        fun priorityOf(file: LocalTransferFile): ClientFilePriority = when {
            !file.wanted || file.priority <= 0 -> ClientFilePriority.SKIP
            file.priority <= 3 -> ClientFilePriority.LOW
            file.priority <= 5 -> ClientFilePriority.NORMAL
            else -> ClientFilePriority.HIGH
        }

        fun nativePriority(priority: ClientFilePriority): Int = when (priority) {
            ClientFilePriority.LOW -> 1
            ClientFilePriority.HIGH -> 7
            else -> 4
        }

        fun fileOf(file: LocalTransferFile) =
            ClientFile(file.index, file.path, file.sizeBytes, file.doneBytes, priorityOf(file),
                file.registration?.let { LocalJobRegistration(it.token, it.place) })

        /**
         * The Local *payload* Start contract: metadata-only (upload mode),
         * stop-when-ready verification and paused jobs are not started.
         */
        fun runStateOf(status: LocalTransferStatus): ClientRunState = when {
            status.error != null -> ClientRunState.ERROR
            status.state == LocalTransferState.CHECKING -> ClientRunState.CHECKING
            else -> when (LocalUniversalAddAdapter.observedPayloadStarted(status)) {
                false -> ClientRunState.STOPPED
                null -> ClientRunState.UNKNOWN
                true -> when (status.state) {
                    LocalTransferState.SEEDING, LocalTransferState.FINISHED -> ClientRunState.SEEDING
                    LocalTransferState.DOWNLOADING -> ClientRunState.DOWNLOADING
                    else -> ClientRunState.UNKNOWN
                }
            }
        }

        fun torrentOf(status: LocalTransferStatus) = ClientTorrent(
            hash = status.infoHash.lowercase(),
            name = status.name.ifBlank { status.infoHash.lowercase() },
            runState = runStateOf(status),
            totalBytes = status.wantedBytes.takeIf { status.metadataKnown && it > 0 },
            completedBytes = status.doneBytes.takeIf { status.metadataKnown && it >= 0 },
            downloadBytesPerSecond = status.downloadPayloadRateBytesPerSecond.toLong(),
            uploadBytesPerSecond = status.uploadPayloadRateBytesPerSecond.toLong(),
            downloadDirectory = status.savePath.takeIf { it.startsWith("/") },
            localRegistration = LocalJobRegistration(status.nativeReviewToken, status.savePath)
        )

        /**
         * Production wiring: the app's engine holder and verified Places.
         * [startForExplicitUse] is for an explicit person-initiated target such
         * as "Copy job to This device": like Add, it may start the engine.
         */
        fun forApp(context: Context, startForExplicitUse: Boolean = false,
                   verified: io.github.gamesbyian.chunks.model.TorrentIdentity? = null): LocalTorrentClient {
            val app = context.applicationContext
            return LocalTorrentClient(
                engine = { if (startForExplicitUse) LocalEngineHolder.get(app) else LocalEngineHolder.current() },
                engineForAdd = { LocalEngineHolder.get(app) },
                places = LocalClientPlaces.forApp(app),
                onPayloadStarted = { LocalEngineService.start(app) },
                saveQueue = { live, observed, field, count ->
                    LocalEngineHolder.setQueueLimit(app, live, observed, field, count)
                },
                speedConfirmedForStart = { live -> LocalEngineHolder.verifySpeedForStart(app, live) },
                verified = verified
            )
        }
    }
}

/**
 * The one Local write latch. Production is always the process-wide
 * [LocalMutationFence] (every Local surface shares it, and a fresh complete
 * list must be observed before the next change); [singleWriter] is only for
 * tests that are provably the sole writer of a private engine.
 */
internal interface LocalWriteFence {
    fun begin(): Boolean
    fun settle()

    companion object {
        fun of(revision: LocalScreenObservationRevision): LocalWriteFence = object : LocalWriteFence {
            override fun begin() = revision.beginMutation()
            override fun settle() = revision.settledMutation()
        }

        val singleWriter: LocalWriteFence = object : LocalWriteFence {
            override fun begin() = true
            override fun settle() {}
        }
    }
}

/**
 * Verified device download locations for the shared port. Only an existing,
 * write-probed folder at or below a verified Place is admissible; a request
 * must name its canonical path so the engine's reported folder compares equal.
 */
internal interface LocalClientPlaces {
    /** The current default Place's path for presentation/Add default; creates nothing. */
    fun defaultDirectory(): String?

    /** Off the main thread, after explicit authorization: the folder to Add into, or null. */
    fun resolve(directory: String?): File?

    companion object {
        fun within(roots: List<File>, directory: String): File? {
            val requested = File(directory)
            val canonical = runCatching { requested.canonicalFile }.getOrNull() ?: return null
            if (canonical.path != requested.path.trimEnd('/').ifEmpty { "/" } || !canonical.isDirectory) return null
            val inside = roots.any { root ->
                val base = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
                canonical == base || canonical.path.startsWith(base.path.trimEnd('/') + "/")
            }
            return canonical.takeIf { inside }
        }

        fun forApp(context: Context): LocalClientPlaces = object : LocalClientPlaces {
            override fun defaultDirectory(): String? =
                runCatching { LocalDownloadPlaces.resolveSelected(context)?.root?.absolutePath }.getOrNull()

            override fun resolve(directory: String?): File? {
                if (directory == null) return LocalDownloadPlaces.resolveSelected(context)?.let(LocalDownloadPlaces::materialize)
                val resolution = LocalDownloadPlaces.resolve(context)
                val verified = resolution.choices.filter { it.verified }.mapNotNull {
                    if (it.place == resolution.selected) LocalDownloadPlaces.materialize(it.place) else it.place.root
                }
                return within(verified, directory)?.takeIf { LocalPlaceWriteProbe.verify(it) == null }
            }
        }
    }
}
