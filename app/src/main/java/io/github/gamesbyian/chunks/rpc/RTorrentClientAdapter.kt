package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.IOException
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Bridges the established [RTorrentRemote] adapter onto [TorrentClient]
 * WITHOUT changing its behaviour: each mutator delegates to the existing
 * exact-hash, readback-checked rTorrent operation and maps its own outcome
 * onto the port's contract (refusal = nothing written; uncertain = a write
 * may have been delivered). The shared [ClientOperations] then adds
 * its own independent exact-hash readback on top.
 *
 * rTorrent stores three file priority levels (off / normal / high). Remove +
 * data is offered only when this exact account's ruTorrent erase capability
 * is actionable; plain XML-RPC session erase never deletes payload files.
 */
internal class RTorrentClientAdapter(
    private val remote: RTorrentRemote
) : TorrentClient, AdvancedSettingsClient, PeerBindingClient, AssignedClientLabels {
    override val kind = TorrentClientKind.RTORRENT
    override val advancedSettings get() = AdvancedSetting.rTorrent
    override suspend fun advancedValues() = remote.advancedValues()
    override suspend fun setAdvanced(setting: AdvancedSetting, value: Any) {
        if (setting !in advancedSettings || !setting.accepts(value)) throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_has_no_such_setting",
            "rTorrent has no such setting"))
        try { remote.call(setting.key + ".set", listOf("", if (value is Boolean) (if (value) 1L else 0L) else value)) }
        catch (fault: RpcFault) { throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_change",
            "rTorrent refused the change")) }
    }
    override val actionEnvironment get() = remote.actionEnvironment
    override val provesNoSharedPayloadBeforeDelete = true // RTorrentRemote refuses SHARED_FILES before ruTorrent erasedata
    override suspend fun nativeBandwidth() = remote.nativeBandwidth()
    override suspend fun nativeNetwork() = remote.nativeNetwork()
    override suspend fun peerBinding() = remote.peerBinding()
    override suspend fun setPeerBinding(field: PeerBindingField, target: PeerBindingTarget) = when {
        field == PeerBindingField.PORT && target is PeerBindingTarget.Port -> remote.setPeerBinding(target.port, null)
        field == PeerBindingField.EVERY_PEER && target is PeerBindingTarget.Place ->
            remote.setPeerBinding(null, target.value.ifEmpty { "0.0.0.0" })
        else -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_has_no_such_setting", "rTorrent has no such setting"))
    }
    override val reportsPeerDirections: Boolean get() = true
    override suspend fun peerDirections(hash: String) = remote.readPeerDirections(hash)
    override val supportsPeerAdd: Boolean get() = true
    override val supportsPeerDrop: Boolean get() = true
    suspend fun peerSource(hash: String) = remote.peerSource(hash)
    override suspend fun privateTorrent(hash: String): Boolean? = remote.peerSource(hash).isPrivate
    override suspend fun connectedPeers(hash: String) = remote.readConnectedPeers(hash).map { it.second }
    override suspend fun addPeer(hash: String, address: String, port: Int) = peerWrite { remote.addPeer(hash, address, port) }
    override suspend fun dropPeer(hash: String, address: String, port: Int) = peerWrite {
        if (!remote.dropPeer(hash, address, port)) throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.that_peer_is_no_longer_connected",
            "That peer is no longer connected"))
    }
    private suspend fun peerWrite(block: suspend () -> Unit) = try { block() } catch (fault: RpcFault) {
        throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_peer_change", "rTorrent refused the peer change"))
    }
    override val reportsTrackerStatus: Boolean get() = true
    override val supportsAnnounce: Boolean get() = true
    override suspend fun trackerStatus(hash: String) = remote.readTrackerStatus(hash)
    override val reportsLabels: Boolean get() = true
    override suspend fun assignedLabelValues(hash: String, word: String): List<String>? =
        if (word != "label") null else remote.readAssignedLabel(hash)?.let { listOfNotNull(it.takeIf(String::isNotEmpty)) }
    override suspend fun labels(hash: String): List<ClientLabelField>? = remote.readLabels(hash)?.let { (label, known) ->
        listOf(ClientLabelField("label", single = true, listOfNotNull(label.takeIf { it.isNotEmpty() }), ClientLabelText.known(known)))
    }
    override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) {
        try { remote.setLabel(hash, if (on) label else "") }
        catch (fault: RpcFault) { throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_label",
            "rTorrent refused the label")) }
    }
    override val sourceKinds: Set<ClientSourceKind> get() = setOf(ClientSourceKind.TRACKER)
    /** rTorrent can add a tracker and turn one off or on, but has no command that removes one. */
    override suspend fun sources(hash: String, kind: ClientSourceKind) = if (kind != ClientSourceKind.TRACKER) null
        else remote.readTrackerAddresses(hash)?.let { ClientSourceText.list(it, adds = true, removes = false, switches = true) }
    override suspend fun switchSource(hash: String, fresh: ClientSource, on: Boolean) = try { remote.switchTracker(hash, fresh, on) }
        catch (fault: RpcFault) { throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_tracker_change",
            "rTorrent refused the tracker change")) }
    override suspend fun changeSource(hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?) {
        if (kind != ClientSourceKind.TRACKER || remove != null || add == null)
            throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_can_only_add_a_tracker",
                "rTorrent can only add a tracker"))
        try { remote.addTracker(hash, ((fresh.entries.maxOfOrNull { it.tier ?: 0 } ?: -1) + 1).coerceAtMost(32), add) }
        catch (fault: RpcFault) { throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_tracker",
            "rTorrent refused the tracker")) }
    }
    override val reportsSwarmHealth: Boolean get() = true
    override val reportsPeerOrigins: Boolean get() = true
    override suspend fun peerOrigins(hash: String) = remote.readPeerOrigins(hash)
    override suspend fun swarmHealth(hash: String) = remote.readSwarmHealth(hash)
    override suspend fun checkingData(hash: String) = remote.readChecking(hash)

    override suspend fun nativeDiskCache() = remote.nativeDiskCache()
    override suspend fun nativeDownloads() = remote.nativeDownloads()

    override suspend fun setNativeDownloads(reviewed: NativeDownloads, field: DownloadsField, on: Boolean) {
        if (field != DownloadsField.PREALLOCATE) throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_has_no_such_download_setting",
            "rTorrent has no such download setting"))
        downloadWrite("system.file.allocate.set", if (on) 1L else 0L)
    }

    override suspend fun setNativeDefaultDirectory(reviewed: NativeDownloads, directory: String) =
        downloadWrite("directory.default.set", directory)

    private suspend fun downloadWrite(setter: String, value: Any) {
        try { remote.call(setter, listOf("", value)) } catch (fault: RpcFault) {
            throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_download_setting_change",
                "rTorrent refused the download setting change"))
        }
    }

    /** One piece-memory or open-file limit write; a fault is a processed refusal. */
    override suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) {
        val value = (target as? DiskCacheTarget.Value)?.value ?: throw ClientRefusedException(tr("common.choose_a_number",
            "Choose a number"))
        val (memory, files) = when (field) {
            DiskCacheField.PIECE_MEMORY_BYTES -> value to null
            DiskCacheField.FILE_POOL -> null to value
            else -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_cannot_change_that_disk_setting_here",
                "rTorrent cannot change that disk setting here"))
        }
        try {
            remote.setDiskValue(memory, files)
        } catch (fault: RpcFault) {
            throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_disk_setting_change",
                "rTorrent refused the disk setting change"))
        }
    }

    /** A native default never dispatches a per-job command. */
    override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
        try {
            when {
                field == NetworkField.PEX && target is NetworkTarget.Switch -> remote.setNetworkValue(target.on, null)
                field == NetworkField.NORMAL_MINIMUM && target is NetworkTarget.Count &&
                    ClientNetworkEditor.representable(reviewed, field, target) == null ->
                    remote.call(RTorrentNetworkMethod.NORMAL_MINIMUM.setter, listOf("", target.count))
                field == NetworkField.PEERS_PER_TORRENT && target is NetworkTarget.Count &&
                    ClientNetworkEditor.representable(reviewed, field, target) == null ->
                    remote.setNetworkValue(null, target.count)
                field.canInherit && ClientNetworkEditor.representable(reviewed, field, target) == null -> {
                    val count = when (target) {
                        NetworkTarget.Inherit -> -1L
                        is NetworkTarget.Count -> target.count
                        else -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.choose_a_peer_count_or_inherit",
                            "Choose a peer count or inherit"))
                    }
                    val setter = if (field == NetworkField.SEED_MINIMUM) RTorrentNetworkMethod.SEED_MINIMUM.setter
                        else RTorrentNetworkMethod.SEED_PEERS.setter
                    remote.call(setter, listOf("", count))
                }
                reviewed.transferDefaults && target is NetworkTarget.Count &&
                    ClientNetworkEditor.representable(reviewed, field, target) == null -> {
                    val setter = when (field) {
                        NetworkField.GLOBAL_UPLOAD_CEILING -> RTorrentNetworkMethod.GLOBAL_UPLOAD_CEILING.setter
                        NetworkField.GLOBAL_DOWNLOAD_CEILING -> RTorrentNetworkMethod.GLOBAL_DOWNLOAD_CEILING.setter
                        NetworkField.MIN_DOWNLOAD_SLOTS -> RTorrentNetworkMethod.MINIMUM_DOWNLOAD_SLOTS.setter
                        NetworkField.MIN_UPLOAD_SLOTS -> RTorrentNetworkMethod.MINIMUM_UPLOAD_SLOTS.setter
                        NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> RTorrentNetworkMethod.DOWNLOAD_SLOTS.setter
                        NetworkField.UPLOAD_SLOTS_PER_TORRENT -> RTorrentNetworkMethod.UPLOAD_SLOTS.setter
                        else -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.choose_a_supported_slot_setting",
                            "Choose a supported slot setting"))
                    }
                    remote.call(setter, listOf("", target.count))
                }
                else -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_cannot_change_that_network_setting_here",
                    "rTorrent cannot change that network setting here"))
            }
        } catch (fault: RpcFault) {
            throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_network_change",
                "rTorrent refused the network change"))
        }
    }

    /** One global throttle write. A fault reply is a processed rejection; any other failure stays unknown. */
    override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
        val download = when (field) {
            BandwidthField.DOWNLOAD -> true
            BandwidthField.UPLOAD -> false
            else -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_has_no_alternative_limits",
                "rTorrent has no alternative limits"))
        }
        val kib = when (target) {
            is BandwidthTarget.Stored -> throw ClientRefusedException(tr("common.no_separate_saved_rate", "No separate saved rate"))
            BandwidthTarget.Unlimited -> 0L
            is BandwidthTarget.Limit -> target.bytesPerSecond.takeIf { it > 0 && it % 1024L == 0L }?.div(1024L)
                ?: throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_limits_are_set_in_whole_kib",
                    "rTorrent limits are set in whole KiB/s"))
        }
        try {
            remote.setGlobalRateKiB(download, kib)
        } catch (fault: RpcFault) {
            throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_limit_change",
                "rTorrent refused the limit change"))
        }
    }

    override suspend fun session(): ClientSessionInfo {
        val version = remote.version()
        val default = optionalRead { remote.defaultDirectory() }?.takeIf { it.startsWith("/") }
        val deleteData = optionalRead { remote.discoverDeleteDataCapability() }?.actionable == true
        val caps = buildSet {
            addAll(listOf(ClientCapability.ADD_TORRENT_FILE, ClientCapability.ADD_MAGNET,
                ClientCapability.ADD_STOPPED, ClientCapability.ADD_TO_DIRECTORY,
                ClientCapability.START_STOP, ClientCapability.FILE_PRIORITIES,
                ClientCapability.REMOVE, ClientCapability.RECHECK))
            if (deleteData) add(ClientCapability.REMOVE_WITH_DATA)
            add(ClientCapability.EXPORT_JOB)
        }
        return ClientSessionInfo(kind, version, default, caps,
            setOf(ClientFilePriority.SKIP, ClientFilePriority.NORMAL, ClientFilePriority.HIGH))
    }

    override suspend fun transferSource(hash: String): ClientAddSource? {
        val exact = ClientHashes.requireHash(hash)
        optionalRead { remote.readOriginalMetainfo(exact) }?.let { bytes ->
            val file = runCatching { ClientAddSource.TorrentFile(bytes) }.getOrNull()
            if (file?.infoHash == exact) return file
        }
        val row = torrent(exact) ?: return null
        return when (val trackers = optionalRead { remote.readPublicTrackers(exact) }) {
            is RTorrentRemote.PublicTrackers.Urls -> ClientMagnets.build(exact, row.name, trackers.urls)
            else -> null // private or unreadable: a bare magnet would not be faithful
        }
    }

    override suspend fun torrents(): List<ClientTorrent> = remote.listCompleteSessionTransfers().map(::torrentOf)

    override suspend fun torrent(hash: String): ClientTorrent? {
        val exact = ClientHashes.requireHash(hash)
        val row = remote.readClientTransfer(exact) ?: return null
        // rTorrent reports a multi-file job's directory as <parent>/<name>.
        // Report the Add parent only with an exact d.is_multi_file = 1 and a
        // matching final segment (the established Add readback rule).
        val multi = (remote.call("d.is_multi_file", listOf(row.hash)) as? Long)
            ?: throw IOException(tr("common.invalid_rtorrent_multi_file_flag", "Invalid rTorrent multi-file flag"))
        if (multi !in 0L..1L) throw IOException(tr("common.invalid_rtorrent_multi_file_flag", "Invalid rTorrent multi-file flag"))
        if ((remote.call("d.hash", listOf(exact)) as? String)?.equals(exact, true) != true)
            throw IOException(tr("rpc.r_torrent_client_adapter.rtorrent_identity_changed_during_exact_observation",
                "rTorrent identity changed during exact observation"))
        val parent = if (multi == 1L && row.name.isNotBlank() && !row.name.contains('/') &&
            row.directory.endsWith("/" + row.name))
            row.directory.removeSuffix("/" + row.name).ifEmpty { "/" } else row.directory
        return torrentOf(row).copy(downloadDirectory = parent.takeIf { it.startsWith("/") })
    }

    override suspend fun files(hash: String): List<ClientFile> =
        fileRows(remote.listFiles(ClientHashes.requireHash(hash)))

    override suspend fun searchFiles(hash: String, maxFiles: Int): List<ClientFile> =
        fileRows(remote.readSearchFiles(ClientHashes.requireHash(hash), maxFiles))

    override suspend fun finishedFiles(hash: String): List<ClientFile> =
        remote.readFileCompletion(ClientHashes.requireHash(hash)).mapIndexed { index, file ->
            ClientFile(index, file.path, file.sizeBytes, if (file.verifiedComplete) file.sizeBytes else null, priority(file.priority))
        }

    private fun fileRows(files: List<RemoteFile>): List<ClientFile> =
        files.mapIndexed { index, file -> ClientFile(index, file.path, file.sizeBytes, null, priority(file.priority)) }

    private fun priority(level: Int) = when (level) {
        0 -> ClientFilePriority.SKIP
        1 -> ClientFilePriority.NORMAL
        2 -> ClientFilePriority.HIGH
        else -> throw IOException(tr("rpc.r_torrent_client_adapter.unrecognized_rtorrent_file_priority",
            "Unrecognized rTorrent file priority"))
    }

    override suspend fun add(request: ClientAddRequest) {
        val directory = request.directory
        val observedDefault = if (directory == null) remote.defaultDirectory().orEmpty() else ""
        val result: Any = when (val source = request.source) {
            is ClientAddSource.Magnet -> {
                val plan = if (directory == null) StoppedRemoteAddPlan.fromMagnetAtRemoteDefault(source.uri, observedDefault)
                    else StoppedRemoteAddPlan.fromMagnet(source.uri, directory)
                if (request.startNow) remote.loadStarted(plan) else remote.loadStopped(plan)
            }
            is ClientAddSource.TorrentFile -> if (request.startNow)
                remote.loadStartedTorrentBytes(source.bytes, directory ?: observedDefault, directory == null)
            else remote.loadStoppedTorrentBytes(source.bytes, directory ?: observedDefault, directory == null)
        }
        val outcome = (result as? RemoteAddAndStart.AddedStopped)?.result ?: result
        when (outcome) {
            is RemoteAddOutcome.AlreadyPresent -> throw ClientRefusedException(tr("common.already_in_this_client", "Already in this client"))
            is RemoteAddOutcome.Uncertain -> throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_add_reply_lost",
                "rTorrent Add reply lost"))
            is RemoteAddAndStart.StartNotVerified ->
                throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_registered_the_add_start_was_not",
                    "rTorrent registered the Add; Start was not confirmed"))
            else -> Unit // VerifiedStopped, PendingVerification, Started: shared readback decides
        }
    }

    override suspend fun setStarted(hash: String, started: Boolean) {
        when (remote.setStarted(ClientHashes.requireHash(hash), started)) {
            is LifecycleOutcome.Uncertain -> throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_lifecycle_reply_lost",
                "rTorrent lifecycle reply lost"))
            else -> Unit
        }
    }

    override suspend fun remove(hash: String, deleteData: Boolean) {
        if (!deleteData) return removeJob(hash) {}
        val exact = ClientHashes.requireHash(hash)
        val row = torrentRow(exact)
        when (val outcome = remote.removeWithDataViaRuTorrent(exact, row.name, row.directory)) {
            is RemoteDeleteDataOutcome.Unsupported -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.remove_data_is_not_available_here",
                "Remove + data is not available here"))
            is RemoteDeleteDataOutcome.Refused -> throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_remove_data",
                "rTorrent refused Remove + data ({reason})",
                outcome.reason))
            is RemoteDeleteDataOutcome.Uncertain, is RemoteDeleteDataOutcome.Partial ->
                throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_remove_data_not_confirmed",
                    "rTorrent Remove + data not confirmed"))
            is RemoteDeleteDataOutcome.QueuedForCleanup ->
                throw ClientPostWritePendingException(
                    tr("rpc.r_torrent_client_adapter.rutorrent_queued_cleanup_downloaded_file_deletion_is",
                        "ruTorrent queued cleanup; downloaded-file deletion is not independently verified"))
        }
    }

    override suspend fun removeJob(hash: String, beforeWrite: () -> Unit) {
        val exact = ClientHashes.requireHash(hash)
        val row = torrentRow(exact)
        when (remote.eraseFromSession(exact, row.name, row.directory, beforeWrite)) {
            is SessionEraseOutcome.AlreadyAbsent -> throw ClientRefusedException(tr("common.transfer_is_not_in_this_client",
                "Transfer is not in this client"))
            is SessionEraseOutcome.Uncertain -> throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_erase_reply_lost",
                "rTorrent erase reply lost"))
            else -> Unit
        }
    }

    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) =
        setFilePriorities(hash, priorities) { true }

    override suspend fun setFilePriorities(
        hash: String,
        priorities: Map<Int, ClientFilePriority>,
        validateSnapshot: (List<ClientFile>) -> Boolean
    ) = io.github.gamesbyian.chunks.model.TransferActionLog.batch({ _: Unit -> true }) { setEachFilePriority(hash, priorities, validateSnapshot) }

    private suspend fun setEachFilePriority(
        hash: String,
        priorities: Map<Int, ClientFilePriority>,
        validateSnapshot: (List<ClientFile>) -> Boolean
    ) {
        val exact = ClientHashes.requireHash(hash)
        val before = remote.listFiles(exact)
        val expected = fileRows(before)
        if (!validateSnapshot(expected)) throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_file_list_changed_refresh_first",
            "rTorrent file list changed; refresh first"))
        var sent = 0
        for ((index, wanted) in priorities.toSortedMap()) {
            val file = before.getOrNull(index) ?: throw ClientRefusedException(tr("common.file_list_changed_refresh_first",
                "File list changed; refresh first"))
            val desired = when (wanted) {
                ClientFilePriority.SKIP -> 0
                ClientFilePriority.HIGH -> 2
                else -> 1
            }
            if (file.priority == desired) continue
            val outcome = try {
                remote.setFilePriorityChecked(exact, index, file.path, file.sizeBytes, file.priority, desired) {
                    ClientFileLayout.sameRoster(expected, fileRows(it))
                }
            } catch (refused: IllegalArgumentException) {
                if (sent > 0) throw ClientWriteUncertainException(tr("common.some_file_priorities_may_have_changed",
                    "Some file priorities may have changed"))
                throw ClientRefusedException(refused.message ?: tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_priority_change",
                    "rTorrent refused the priority change"))
            }
            if (outcome is FilePriorityOutcome.Uncertain) throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_priority_reply_lost",
                "rTorrent priority reply lost"))
            sent++
        }
    }

    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) {
        throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.changing_an_rtorrent_transfers_folder_is_not",
            "Changing an rTorrent transfer's folder is not supported here"))
    }

    override suspend fun reannounce(hash: String) {
        val exact = ClientHashes.requireHash(hash)
        torrentRow(exact)
        try { remote.call("d.tracker_announce", listOf(exact)) } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: RpcFault) { throw ClientRefusedException(tr("rpc.r_torrent_client_adapter.rtorrent_refused_the_tracker_request",
            "rTorrent refused the tracker request"))
        } catch (_: Exception) { throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_announce_reply_lost",
            "rTorrent announce reply lost")) }
    }

    override suspend fun recheck(hash: String) {
        val exact = ClientHashes.requireHash(hash)
        val row = torrentRow(exact)
        when (remote.requestHashRecheck(exact, row.name, row.directory)) {
            is RemoteHashRecheckOutcome.Uncertain -> throw ClientWriteUncertainException(tr("rpc.r_torrent_client_adapter.rtorrent_recheck_reply_lost",
                "rTorrent recheck reply lost"))
            else -> Unit
        }
    }

    private suspend fun torrentRow(hash: String): RemoteTransfer =
        remote.readClientTransfer(hash)
            ?: throw ClientRefusedException(tr("common.transfer_is_not_in_this_client", "Transfer is not in this client"))

    private suspend fun <T> optionalRead(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    override suspend fun freeSpaceFor(hash: String): Long? = remote.freeSpace(hash)

    internal fun torrentOf(row: RemoteTransfer): ClientTorrent {
        val complete = row.metadataPending != true && row.sizeBytes > 0 && row.completedBytes >= row.sizeBytes
        return ClientTorrent(
            hash = row.hash.lowercase(),
            name = row.name.ifBlank { row.hash.lowercase() },
            runState = when {
                !row.started -> ClientRunState.STOPPED
                row.halted -> ClientRunState.ERROR
                row.metadataPending == true -> ClientRunState.METADATA
                complete -> ClientRunState.SEEDING
                else -> ClientRunState.DOWNLOADING
            },
            totalBytes = row.sizeBytes.takeIf { it > 0 && row.metadataPending != true },
            completedBytes = row.completedBytes.takeIf { it >= 0 && row.metadataPending != true },
            downloadBytesPerSecond = row.downBytesPerSecond,
            uploadBytesPerSecond = row.upBytesPerSecond,
            downloadDirectory = row.directory.takeIf { it.startsWith("/") },
            stoppedByError = row.halted
        )
    }
}
