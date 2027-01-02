package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Credentials are passed verbatim to HTTP authentication, but must never be
 * printable through Kotlin's generated data-class toString. Endpoint paths
 * and usernames can also identify private hosted accounts.
 */
data class RemoteCredentials(
    val endpoint: String, val username: String, val password: String,
    val transmissionHeaders: ScopedTransmissionHeaders?
) {
    // The credential upgrade witness constructs this type against both app versions.
    constructor(endpoint: String, username: String, password: String) : this(endpoint, username, password, null)

    override fun toString(): String = "RemoteCredentials(<redacted>)"
}

/**
 * Method enumeration is nullable: legacy or restricted installations may
 * reject system.listMethods even when ordinary RPC commands work.
 */
data class RemoteProbe(val version: String, val advertisedMethods: Set<String>?) {
    val multicallAdvertised: Boolean? get() = advertisedMethods?.contains("d.multicall2")
}

/** Stable identity and observed values from one specific rTorrent server snapshot. */
data class RemoteTransfer(
    val hash: String,
    val name: String,
    val sizeBytes: Long,
    val completedBytes: Long,
    val started: Boolean,
    val directory: String,
    val downBytesPerSecond: Long? = null,
    val upBytesPerSecond: Long? = null,
    val ratioThousandths: Long? = null,
    /** rTorrent d.is_meta, never inferred from a small positive size. */
    val metadataPending: Boolean? = null,
    /** ruTorrent's label (d.custom1); empty when there is none, null when it was not read. */
    val label: String? = null,
    /** rTorrent d.hashing_failed: its file check could not finish, and it stays inactive until someone starts it again. */
    val checkFailed: Boolean = false,
    val connectedPeers: Int? = null, val connectedSeeds: Int? = null,
    /** The `addtime` that Chunks, ruTorrent and Flood record. rTorrent itself keeps no add time that survives a restart. */
    val addedAtEpochMillis: Long? = null,
    val finishedAtEpochMillis: Long? = null,
    /** Bytes still to fetch for the files that are not skipped; null when rTorrent did not say. */
    val remainingWantedBytes: Long? = null,
    val uploadedBytes: Long? = null
) {
    /** Started, but halted by rTorrent itself. A stopped transfer is not an error. */
    val halted: Boolean get() = started && checkFailed
    val fractionComplete: Float
        get() = if (metadataPending != true && sizeBytes > 0) (completedBytes.toDouble() / sizeBytes).coerceIn(0.0, 1.0).toFloat() else 0f
}

data class RemoteFile(val path: String, val sizeBytes: Long, val priority: Int)

/**
 * d.erase removes an rTorrent session item; ordinary payload bytes remain.
 * Custom server hooks can have different side effects, so this is NOT
 * a promise about filesystem state. It is not a delete-with-data API.
 */
sealed class SessionEraseOutcome {
    data class VerifiedRemoved(val hash: String) : SessionEraseOutcome()
    data class AlreadyAbsent(val hash: String) : SessionEraseOutcome()
    data class PendingRemoval(val hash: String) : SessionEraseOutcome()
    data class Uncertain(val hash: String) : SessionEraseOutcome()
}

/**
 * A strictly corroborated exact-session contradiction, never inferred from
 * the main-view catalog, a generic RPC failure or a transient metadata bit.
 * This observation is read-only and does not authorize any new Add.
 */
internal enum class RemoteAddContradiction { ABSENT, WRONG_PLACE }

/** Read-only post-Remove evidence; only PresentMatching permits a NEW human-reviewed attempt. */
sealed class SessionEraseRecheck {
    data object Absent : SessionEraseRecheck()
    data object PresentMatching : SessionEraseRecheck()
    data object Changed : SessionEraseRecheck()
    data object Unavailable : SessionEraseRecheck()
}


/**
 * One exact file priority change, not a blanket torrent or disk operation.
 * A lost acknowledgement after either write must never be retried blindly.
 */
sealed class FilePriorityOutcome {
    data class Verified(val hash: String, val fileIndex: Int, val priority: Int) : FilePriorityOutcome()
    data class Unchanged(val hash: String, val fileIndex: Int, val priority: Int) : FilePriorityOutcome()
    data class PendingVerification(val hash: String, val fileIndex: Int) : FilePriorityOutcome()
    data class Uncertain(val hash: String, val fileIndex: Int) : FilePriorityOutcome()
}


/**
 * Acknowledged means the RPC returned without a fault. Verified means a
 * subsequent read reports the requested engine state. Uncertain means
 * an RPC may have applied but its outcome could not be read back.
 */
sealed class LifecycleOutcome {
    data class Verified(val started: Boolean) : LifecycleOutcome()
    data class Pending(val requestedStarted: Boolean, val observedStarted: Boolean) : LifecycleOutcome()
    data class Uncertain(val requestedStarted: Boolean) : LifecycleOutcome()
}

/**
 * Recheck is a hash-verification request, not an observed piece completion.
 * rTorrent can queue it, run it too quickly to observe, or lose its reply.
 * Only an actual post-write hashing flag is proof that hashing was observed.
 */
sealed class RemoteHashRecheckOutcome {
    data class AlreadyChecking(val hash: String) : RemoteHashRecheckOutcome()
    data class AlreadyQueued(val hash: String) : RemoteHashRecheckOutcome()
    data class HashingObserved(val hash: String) : RemoteHashRecheckOutcome()
    data class SubmittedUnobserved(val hash: String) : RemoteHashRecheckOutcome()
    data class Uncertain(val hash: String) : RemoteHashRecheckOutcome()
}

/** Read-only recheck reconciliation: NotChecking NEVER proves completion. */
sealed class RemoteHashRecheckObservation {
    data object Checking : RemoteHashRecheckObservation()
    data object Queued : RemoteHashRecheckObservation()
    data object NotChecking : RemoteHashRecheckObservation()
    data object Changed : RemoteHashRecheckObservation()
    data object Unavailable : RemoteHashRecheckObservation()
    data object AuthenticationRequired : RemoteHashRecheckObservation()
}


/**
 * rTorrent XML-RPC adapter with strictly named, hash-scoped operations.\n * No automatic retries after a mutation and no raw arbitrary command surface.
 * HTTPS only, except HTTP on literal loopback used for controlled development fixtures.
 */
/** Evidence about HTTP authentication, never proof of human/account ownership. */
internal enum class RemoteReadAuthEvidence {
    NO_READ_CHALLENGE, READ_CHALLENGE_ACCEPTED
}

class RTorrentRemote(private val auth: RemoteCredentials) {
    /** Process-only connection generation for receipts that must never retain the transport. */
    internal val commandGeneration = java.util.UUID.randomUUID().toString()
    @Volatile private var acceptedReadChallenge = false
    // A successfully authenticated READ may have received the only challenge
    // available on a method-aware gateway. Retain bounded challenge headers in
    // this exact transport instance, never credentials/Authorization or a
    // cross-endpoint/process-global auth cache. A rejected read saves nothing.
    @Volatile private var acceptedReadAuthHeaders: List<String>? = null

    /**
     * A public HTTP 200 version/inventory does not authenticate the supplied
     * username. A challenged-and-accepted read is stronger transport evidence,
     * but a reverse proxy may still authenticate a different principal.
     */
    /** Exact credential scope that created this transport, including numbered route. */
    internal fun addAccountScope(): String =
        io.github.gamesbyian.chunks.RemoteVerifiedUiIdentity.aliasScopeOf(auth)

    /** The exact client and account in the action history; null records nothing. */
    internal val actionEnvironment: String? by lazy {
        runCatching {
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(addAccountScope())?.value
        }.getOrNull()
    }

    internal fun readAuthenticationEvidence(): RemoteReadAuthEvidence =
        if (acceptedReadChallenge) RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED
        else RemoteReadAuthEvidence.NO_READ_CHALLENGE
    private val endpoint: URI = URI(RemoteEndpointHints.rpcAddress(auth.endpoint)).also { uri ->
        // Stored and explicit RemoteCredentials can bypass Smart Connect.
        require(stableRemoteMountPath(uri.rawPath.orEmpty())) {
            tr("rpc.r_torrent_remote.ambiguous_or_unsafe_rtorrent_rpc_path_use",
                "Ambiguous or unsafe rTorrent RPC path; use an exact unencoded server mount")
        }
    }

    /** Fresh Connect and saved-profile reauthentication must accept the same
     * bounded server identity evidence, before displaying a live inventory. */
    suspend fun version(): String {
        val reported = call("system.client_version") as? String
            ?: error(tr("rpc.r_torrent_remote.unexpected_rtorrent_version_reply", "Unexpected rTorrent version reply"))
        check(reported.isNotBlank() && reported.length <= 120 &&
            reported.none { it.isISOControl() }) {
            tr("rpc.r_torrent_remote.invalid_rtorrent_version_response", "Invalid rTorrent version response")
        }
        return reported
    }

    /**
     * ONE write of one global throttle in whole KiB/s (0 = unlimited) through the modern explicit
     * KiB setter; the byte setter floors to KiB, so callers pass only whole KiB. Not read-only, so
     * it takes the write authentication preflight and the write-owner fence, and is never replayed.
     */
    internal suspend fun setGlobalRateKiB(download: Boolean, kib: Long) {
        require(kib in 0..Int.MAX_VALUE.toLong())
        call(if (download) RTorrentNetworkMethod.DOWNLOAD_RATE.setter else RTorrentNetworkMethod.UPLOAD_RATE.setter,
            listOf("", kib))
    }

    /**
     * O041: the peer port and the one address rTorrent uses for peers. It has no getter for its encryption rule. Null
     * when this rTorrent does not have one of these commands.
     */
    internal suspend fun peerBinding(): ClientPeerBinding? = try {
        val (ports, address) = bindingValues()
        ports.split('-').mapNotNull { it.toLongOrNull()?.takeIf { port -> port in 0L..65_535L } }.takeIf { it.size == 2 }?.let {
            ClientPeerBinding(it[0]..it[1], random = null, randomIsNow = false, NativeNetwork.Encryption.UNKNOWN, emptyList(),
                everyPeerOn = address.takeUnless { value -> value == "0.0.0.0" }.orEmpty())
                .now(openPort = number(call("network.listen.port")).takeIf { port -> port in 0L..65_535L })
        }
    } catch (fault: RpcFault) {
        if (!fault.isUnsupportedOptionalGetter()) throw fault
        null
    }

    private suspend fun bindingValues(): Pair<String, String> {
        val ports = call("network.port_range") as? String ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_port_range",
            "Malformed rTorrent port range"))
        return ports to (call("network.bind_address") as? String ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_bind_address",
            "Malformed rTorrent bind address")))
    }

    /**
     * A new port or address takes effect only when rTorrent opens its peer port again, which setting the address does. A
     * port it cannot open leaves it with none, so a refusal puts the earlier port and address back before it is reported.
     */
    internal suspend fun setPeerBinding(port: Long?, address: String?) {
        val (ports, bound) = bindingValues()
        val earlier = bound.ifEmpty { "0.0.0.0" }
        try {
            if (port != null) call(RTorrentNetworkMethod.PORT_RANGE.setter, listOf("", "$port-$port"))
            call("network.bind_address.set", listOf("", address ?: earlier))
            if (port == null || number(call("network.listen.port")) == port) return
        } catch (fault: RpcFault) {
            if (fault.isUnsupportedOptionalGetter()) throw ClientRefusedException(tr("rpc.r_torrent_remote.this_rtorrent_cannot_change_its_peer_port",
                "This rTorrent cannot change its peer port or address"))
        }
        try {
            if (port != null) call(RTorrentNetworkMethod.PORT_RANGE.setter, listOf("", ports))
            call("network.bind_address.set", listOf("", earlier))
        } catch (_: RpcFault) {
            throw ClientRefusedException(tr("rpc.r_torrent_remote.rtorrent_could_not_open_that_port_and",
                "rTorrent could not open that port and address, or its earlier ones, so it accepts no peers now. Choose another port " +
                "or address"))
        }
        throw ClientRefusedException(tr("rpc.r_torrent_remote.rtorrent_could_not_open_that_port_and_2",
            "rTorrent could not open that port and address. Its earlier ones are in use again"))
    }

    /** Read network defaults together. A fault for the optional slot getter leaves peer edits available. */
    internal suspend fun nativeNetwork(): NativeNetwork? {
        val reply = call("system.multicall", listOf(NETWORK_GETTERS)) as? List<*> ?: return null
        if (reply.size != NETWORK_GETTERS.size) return null
        fun value(method: RTorrentNetworkMethod) = (reply[method.ordinal] as? List<*>)?.singleOrNull()
        fun number(method: RTorrentNetworkMethod) = value(method) as? Long
        val pex = when (number(RTorrentNetworkMethod.PEER_EXCHANGE)) { 0L -> false; 1L -> true; else -> return null }
        val peers = number(RTorrentNetworkMethod.NORMAL_PEERS)?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
        val port = (value(RTorrentNetworkMethod.PORT_RANGE) as? String)?.split('-')?.takeIf { it.size == 2 && it[0] == it[1] }
            ?.get(0)?.toLongOrNull()?.takeIf { it in 0..65_535 }
        val seedMinimum = number(RTorrentNetworkMethod.SEED_MINIMUM)
        val normalMinimum = number(RTorrentNetworkMethod.NORMAL_MINIMUM)
        val minimum = (if (seedMinimum == -1L) normalMinimum else seedMinimum)
            ?.takeIf { it in 0..ClientNetworkEditor.MAX_PEERS }
        val seedPeers = number(RTorrentNetworkMethod.SEED_PEERS)?.takeIf {
            minimum != null && (it == -1L || it in maxOf(1L, minimum)..ClientNetworkEditor.MAX_PEERS)
        }
        fun slots(method: RTorrentNetworkMethod) = number(method)?.takeIf { it in 1..ClientNetworkEditor.MAX_PEERS }
            ?.let { NativeNetwork.Limit(true, it) }
        fun floor(method: RTorrentNetworkMethod) = number(method)?.takeIf { it in 0..ClientNetworkEditor.MAX_PEERS }
            ?.let { NativeNetwork.Limit(true, it) }
        val upload = slots(RTorrentNetworkMethod.UPLOAD_SLOTS)
        val download = slots(RTorrentNetworkMethod.DOWNLOAD_SLOTS)
        val uploadFloor = floor(RTorrentNetworkMethod.MINIMUM_UPLOAD_SLOTS)?.takeIf { it.count <= (upload?.count ?: -1L) }
        val downloadFloor = floor(RTorrentNetworkMethod.MINIMUM_DOWNLOAD_SLOTS)?.takeIf { it.count <= (download?.count ?: -1L) }
        // Both adjust_*_throttle calls divide the rate by 1024 and multiply it back.
        fun rate(method: RTorrentNetworkMethod) = number(method)?.takeIf {
            it in 0L..Int.MAX_VALUE.toLong() && it % 1024L == 0L
        }?.div(1024L)
        val rates = rate(RTorrentNetworkMethod.UPLOAD_RATE)?.let { up ->
            rate(RTorrentNetworkMethod.DOWNLOAD_RATE)?.let { down -> up to down }
        }
        val globalUpload = floor(RTorrentNetworkMethod.GLOBAL_UPLOAD_CEILING)
        val globalDownload = floor(RTorrentNetworkMethod.GLOBAL_DOWNLOAD_CEILING)
        val ceilings = rates != null && globalUpload != null && globalDownload != null
        return NativeNetwork(port, null, null, pex, null, null, null, NativeNetwork.Limit(true, peers),
            unlimitedPeersExpressible = false,
            uploadSlotsPerTorrent = upload?.takeIf { uploadFloor != null },
            downloadSlotsPerTorrent = download?.takeIf { downloadFloor != null },
            globalUploadCeiling = globalUpload?.takeIf { ceilings },
            globalDownloadCeiling = globalDownload?.takeIf { ceilings },
            slotRatesKiB = rates?.takeIf { ceilings },
            minimumUploadSlots = uploadFloor, minimumDownloadSlots = downloadFloor,
            seedPeerLimit = seedPeers, seedPeerMinimum = minimum,
            normalMinimum = slots(RTorrentNetworkMethod.NORMAL_MINIMUM), seedInheritsMinimum = seedMinimum == -1L,
            transferDefaults = true)
    }

    /**
     * Piece memory limit (`pieces.memory.max`, bytes) and open-file limit (`network.max_open_files`)
     * from one multicall. Live values: rTorrent restores `rtorrent.rc` at restart.
     */
    internal suspend fun nativeDiskCache(): NativeDiskCache? {
        val reply = call("system.multicall", listOf(DISK_GETTERS)) as? List<*> ?: return null
        if (reply.size != DISK_GETTERS.size) return null
        fun single(row: Any?) = (row as? List<*>)?.singleOrNull() as? Long
        val bytes = single(reply[0])?.takeIf { it > 0 } ?: return null
        val files = single(reply[1])?.takeIf { it in 1..Int.MAX_VALUE.toLong() } ?: return null
        val values = buildMap {
            put(DiskCacheField.PIECE_MEMORY_BYTES, bytes)
            put(DiskCacheField.FILE_POOL, files)
        }
        val version = try { version() } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        return NativeDiskCache(values, sizeStepKiB = 1, readOnlyReasons = openFileLimitReadOnlyReason(version)
            ?.let { mapOf(DiskCacheField.FILE_POOL to it) }.orEmpty())
    }

    /** Every known advanced value in one multicall. A getter that this version lacks answers with a fault and is left out. */
    internal suspend fun advancedValues(): ClientAdvancedSettings? {
        val settings = AdvancedSetting.rTorrent
        val reply = call("system.multicall", listOf(ADVANCED_GETTERS)) as? List<*> ?: return null
        if (reply.size != settings.size) return null
        return ClientAdvancedSettings(settings.mapIndexedNotNull { index, setting ->
            val value = (reply[index] as? List<*>)?.singleOrNull()
            setting.parse(if (setting.shape is AdvancedSetting.Switch) when (value) { 0L -> false; 1L -> true; else -> null } else value)
                ?.let { setting.key to it }
        }.toMap())
    }

    /**
     * Folder and space reservation for later Adds, from one multicall. A folder that is not a literal absolute
     * path is left out, so it cannot be replaced unseen. Live values: rTorrent restores `rtorrent.rc` at restart.
     */
    internal suspend fun nativeDownloads(): NativeDownloads? {
        val reply = call("system.multicall", listOf(DOWNLOAD_GETTERS)) as? List<*> ?: return null
        if (reply.size != DOWNLOAD_GETTERS.size) return null
        fun single(row: Any?) = (row as? List<*>)?.singleOrNull()
        val folder = (single(reply[0]) as? String)?.takeIf(ClientDefaultFolderEditor::validDefaultFolder)
        val reserve = when (single(reply[1]) as? Long) { 0L -> false; 1L -> true; else -> null }
        if (folder == null && reserve == null) return null
        return NativeDownloads(folder, null, null, reserve, null)
    }

    /** ONE write of the piece memory limit (bytes) or the open-file limit; never replayed.
     * Callers offer the open-file write only where [openFileLimitReadOnlyReason] allows it. */
    internal suspend fun setDiskValue(memoryBytes: Long?, openFiles: Long?) {
        when {
            memoryBytes != null && openFiles == null && memoryBytes in ClientDiskCacheEditor.bounds(DiskCacheField.PIECE_MEMORY_BYTES) ->
                call("pieces.memory.max.set", listOf("", memoryBytes))
            memoryBytes == null && openFiles != null && openFiles in 1..1_000_000L ->
                call("network.max_open_files.set", listOf("", openFiles))
            else -> throw IllegalArgumentException(tr("rpc.r_torrent_remote.exactly_one_rtorrent_disk_value",
                "Exactly one rTorrent disk value"))
        }
    }

    /** ONE write of peer exchange or the per-transfer peer limit; never replayed. */
    internal suspend fun setNetworkValue(pex: Boolean?, peersPerTorrent: Long?) {
        when {
            pex != null && peersPerTorrent == null -> call(RTorrentNetworkMethod.PEER_EXCHANGE.setter, listOf("", if (pex) 1L else 0L))
            pex == null && peersPerTorrent != null && peersPerTorrent in 1..Int.MAX_VALUE.toLong() ->
                call(RTorrentNetworkMethod.NORMAL_PEERS.setter, listOf("", peersPerTorrent))
            else -> throw IllegalArgumentException(tr("rpc.r_torrent_remote.exactly_one_rtorrent_network_value",
                "Exactly one rTorrent network value"))
        }
    }

    /** Global throttle bytes include protocol traffic. Never feed these into payload history. */
    internal suspend fun throttleCounters(): ClientTrafficTotals? {
        val rows = call("system.multicall", listOf(TRAFFIC_GETTERS)) as? List<*> ?: return null
        if (rows.size != TRAFFIC_GETTERS.size) return null
        fun counter(index: Int) = ((rows[index] as? List<*>)?.singleOrNull() as? Long)?.takeIf { it >= 0 }
        return ClientTrafficTotals(counter(0) ?: return null, counter(1) ?: return null, ClientTrafficTotals.Scope.SESSION)
    }

    /** The daily limits Chunks set in this rTorrent, or null when it lacks what they need. */
    internal suspend fun dailyLimits(): RTorrentDailyLimits? {
        val methods = listedMethods() ?: return null
        if (RTorrentDailyLimits.Commands.of(methods) == null) return null
        // rTorrent lists the private record once it has one.
        if (RTorrentDailyLimits.RECORD !in methods) return RTorrentDailyLimits(false, null)
        return (call(RTorrentDailyLimits.RECORD) as? String)?.let(RTorrentDailyLimits::parse)
            ?: throw IOException(tr("rpc.r_torrent_remote.unreadable_daily_limits", "Unreadable daily limits"))
    }

    private suspend fun listedMethods(): List<*>? = try {
        call("system.listMethods") as? List<*>
    } catch (fault: RpcFault) {
        if (!fault.isUnsupportedOptionalGetter()) throw fault
        null
    }

    /** ONE request with both named tasks and their record; never replayed. */
    internal suspend fun setDailyLimits(stored: Boolean, window: RTorrentDailyLimits.Window?) {
        val commands = listedMethods()?.let(RTorrentDailyLimits.Commands::of)
            ?: throw ClientRefusedException(tr("rpc.r_torrent_remote.this_rtorrent_no_longer_offers_its_scheduler",
                "This rTorrent no longer offers its scheduler"))
        val calls = window?.calls(stored, commands) ?: RTorrentDailyLimits.offCalls(stored, commands)
        val reply = try {
            call("system.multicall", listOf(calls.map { (method, params) -> mapOf("methodName" to method, "params" to params) })) as? List<*>
        } catch (fault: RpcFault) {
            throw ClientRefusedException(tr("rpc.r_torrent_remote.rtorrent_refused_the_daily_limits", "rTorrent refused the daily limits"))
        }
        val done = reply.orEmpty().count { it is List<*> }
        if (reply != null && reply.size == calls.size && done == 0) throw ClientRefusedException(tr("rpc.r_torrent_remote.rtorrent_refused_the_daily_limits",
            "rTorrent refused the daily limits"))
        if (reply?.size != calls.size || done != calls.size) throw IOException(tr("rpc.r_torrent_remote.rtorrent_applied_only_part_of_the_daily",
            "rTorrent applied only part of the daily limits"))
    }

    internal suspend fun nativeBandwidth(): NativeBandwidth? {
        val reply = call("system.multicall", listOf(BANDWIDTH_GETTERS)) as? List<*> ?: return null
        if (reply.size != BANDWIDTH_GETTERS.size) return null
        fun limit(row: Any?): NativeBandwidth.Limit? {
            val value = (row as? List<*>)?.singleOrNull() as? Long ?: return null
            return value.takeIf { it >= 0 }?.let { NativeBandwidth.Limit(it > 0, it) }
        }
        return NativeBandwidth(limit(reply[0]) ?: return null, limit(reply[1]) ?: return null, null, 1024)
    }

    suspend fun probe(): RemoteProbe {
        val serverVersion = version()
        val methods = try {
            (call("system.listMethods") as? List<*>)?.map { item ->
                item as? String ?: error(tr("rpc.r_torrent_remote.non_string_rpc_method_name", "Non-string RPC method name"))
            }?.toSet()
        } catch (fault: RpcFault) {
            // Only actual missing introspection means capabilities unknown.
            // A busy/forbidden backend response is a connection error and
            // must not be presented as an unsupported optional method.
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        return RemoteProbe(serverVersion, methods)
    }

    /**
     * Optional original definition. Only an authenticated
     * read on this exact connected account permits a second, independently
     * challenged read-only ruTorrent Source request. Unsupported hosts stay
     * unavailable. Callers still review the returned bytes against their exact
     * transfer before using them.
     */
    suspend fun readOriginalMetainfo(infoHashV1: String): ByteArray? {
        if (readAuthenticationEvidence() != RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED)
            return null
        return RuTorrentSourceMetainfo.read(endpoint, auth, infoHashV1)
    }

    /** What rTorrent reported for `directory.default`, kept distinct for honest Add guidance. */
    sealed class DefaultDirectoryReport {
        /** A literal absolute path Chunks can send nothing for and verify exactly after Add. */
        data class Absolute(val path: String) : DefaultDirectoryReport()
        /** Empty: rTorrent has no configured default download folder (seen on hosted seedboxes). */
        object Unset : DefaultDirectoryReport()
        /** Relative, `~`-prefixed or otherwise not a literal absolute path Chunks can verify. */
        object NotAbsolute : DefaultDirectoryReport()
        /** This rTorrent does not offer the getter. */
        object Unsupported : DefaultDirectoryReport()
        /** Transport, authentication or permission failure: unknown, retryable. */
        class Failed(val cause: Exception) : DefaultDirectoryReport()
    }

    /** Read-only, same-tenant ruTorrent folder listing. Never creates a folder. */
    internal suspend fun browseDirectories(path: String): RemoteDirectoryLookup =
        RuTorrentDirectoryListing.read(endpoint, auth, path)

    /** Validate the exact visible parent before offering New folder. */
    internal suspend fun folderCreateCapability(
        root: String, parent: String = root
    ): RemoteFolderCreateCapability =
        RuTorrentFileManager.capability(endpoint, auth, root, parent)

    /** One reviewed child-folder create; never repeated after uncertain acknowledgements. */
    internal suspend fun createServerFolder(
        root: String, parent: String, childName: String
    ): RemoteFolderCreateOutcome =
        RuTorrentFileManager.create(endpoint, auth, root, parent, childName)

    /** Read-only, exact-account inspection after an uncertain folder write. No mkdir replay. */
    internal suspend fun observeServerFolder(
        root: String, parent: String, childName: String
    ): RemoteFolderReadback =
        RuTorrentFileManager.observeChild(endpoint, auth, root, parent, childName)

    /** Read-only classification of `directory.default`; never throws except cancellation. */
    suspend fun defaultDirectoryReport(): DefaultDirectoryReport {
        val value = try {
            call("directory.default")
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (fault: RpcFault) {
            return if (fault.isUnsupportedOptionalGetter()) DefaultDirectoryReport.Unsupported
                else DefaultDirectoryReport.Failed(fault)
        } catch (failure: Exception) {
            return DefaultDirectoryReport.Failed(failure)
        }
        val raw = value as? String ?: return DefaultDirectoryReport.NotAbsolute
        if (raw.isEmpty()) return DefaultDirectoryReport.Unset
        // Never silently normalize a control-tainted or oversized reply into a Place.
        if (raw.any { it.code < 32 || it.code == 127 } || raw.length > 4096) return DefaultDirectoryReport.NotAbsolute
        val path = raw.takeIf { it.startsWith("/") } ?: return DefaultDirectoryReport.NotAbsolute
        return DefaultDirectoryReport.Absolute(path.trimEnd('/').ifEmpty { "/" })
    }

    /**
     * The server's configured default download directory (read-only). Used only
     * to *suggest* a Place; Adds still require an explicit user-confirmed path.
     */
    suspend fun defaultDirectory(): String? = when (val report = defaultDirectoryReport()) {
        is DefaultDirectoryReport.Absolute -> report.path
        DefaultDirectoryReport.Unset, DefaultDirectoryReport.NotAbsolute,
        DefaultDirectoryReport.Unsupported -> null
        // A permission, busy or transport error must never silently become "no default".
        is DefaultDirectoryReport.Failed -> throw report.cause
    }

    /**
     * Read-only exact-identity lookup outside any view: the torrent's name if the
     * session holds it, null if rTorrent reports the hash unknown. Used to
     * reconcile an acknowledged Add that has not (yet) appeared in a view.
     */
    suspend fun lookupName(hash: String): String? {
        require(Regex("[0-9a-fA-F]{40}([0-9a-fA-F]{24})?").matches(hash)) { tr("common.invalid_torrent_identity",
            "Invalid torrent identity") }
        return try {
            (call("d.name", listOf(hash)) as? String)?.take(2048)
                ?: error(tr("rpc.r_torrent_remote.unexpected_exact_hash_name_reply", "Unexpected exact-hash name reply"))
        } catch (fault: RpcFault) {
            // Only rTorrent's "unknown info-hash" reply (legacy or modern) proves absence.
            // Unknown method/server faults must not be mistaken for a missing Add.
            if (fault.isUnknownInfoHash()) null else throw fault
        }
    }

    /**
     * Read-only: what the local device engine needs to download this exact transfer
     * directly from this server's BitTorrent listener. Changes nothing.
     */
    suspend fun peerSource(hash: String): RemotePeerSource {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            check((call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_peer_source_identity_not_confirmed_refresh",
                    "rTorrent peer-source identity not confirmed; refresh")
            }
        }
        // Global listen settings and exact-torrent flags are read at different
        // instants. Verify the selected hash on both sides of that interval.
        guardIdentity()
        val listener = peerListener()
        fun exactFlag(method: String, value: Long): Boolean {
            require(value in 0L..1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_flag", "Invalid rTorrent {method} flag", method) }
            return value == 1L
        }
        val isPrivate = exactFlag("privacy", number(call("d.is_private", listOf(hash))))
        val isActive = exactFlag("activity", number(call("d.is_active", listOf(hash))))
        guardIdentity()
        return listener.copy(isPrivate = isPrivate, isActive = isActive)
    }

    /** Where rTorrent itself takes peers. Global settings only; it reads no transfer. */
    suspend fun peerListener(): RemotePeerSource {
        val announced = try {
            (call("network.local_address") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 253 }
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        // Seedboxes often bind rTorrent to an address other than the web
        // host's; a wildcard bind says nothing about which one.
        val bound = try {
            (call("network.bind_address") as? String)?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 253 && it !in setOf("0.0.0.0", "::", "[::]") }
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        val port = number(call("network.listen.port"))
        // A remote peer-copy destination must have a real TCP listen port.
        // Integer coercion, negative values and >65535 must never be silently
        // published as a usable BitTorrent address.
        require(port in 1L..65535L) { tr("rpc.r_torrent_remote.invalid_rtorrent_peer_listening_port",
            "Invalid rTorrent peer listening port") }
        return RemotePeerSource(endpoint.host.removePrefix("[").removeSuffix("]"), announced, port,
            isPrivate = true, isActive = false, boundAddress = bound)
    }

    /** The visible main view can hide jobs that still exist in this session. */
    internal suspend fun listCompleteSessionTransfers(withMetadata: Boolean = false): List<RemoteTransfer> {
        suspend fun requireUnfilteredDefault() {
            // Every session job belongs to the default view, but that view can
            // hide jobs. Verify its visibility before and after the inventory.
            check(number(call("view.size_not_visible", listOf("", "default"))) == 0L) {
                tr("rpc.r_torrent_remote.filtered_session_inventory", "Filtered session inventory")
            }
        }
        requireUnfilteredDefault()
        val transfers = if (withMetadata) listTransfersWithMetadata("default") else listTransfers("default")
        requireUnfilteredDefault()
        return transfers
    }

    /**
     * Exact shared-client observation for one known job. A view can hide jobs,
     * so absence still requires two exact unknown-hash replies.
     */
    internal suspend fun readClientTransfer(hash: String): RemoteTransfer? {
        val exact = ClientHashes.requireHash(hash)
        if (confirmedAbsentExactHash(exact)) return null
        val row = if (!exactBatchObserved) readKnownTransferFromView(exact) else try {
            val fields = pagedRows(listOf(exact), EXACT_TRANSFER_GETTERS).single()
            val parsed = transferFromRow(fields, rich = true)
            check(parsed.hash.equals(exact, ignoreCase = true)) {
                tr("rpc.r_torrent_remote.rtorrent_returned_a_different_torrent_than_requested",
                    "rTorrent returned a different torrent than requested")
            }
            resolveInventoryDirectories(listOf(parsed)).single()
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            exactBatchObserved = false
            readKnownTransferFromView(exact)
        }
        check(sessionContainsExactHash(exact)) { tr("rpc.r_torrent_remote.rtorrent_identity_changed_during_observation",
            "rTorrent identity changed during observation") }
        return row
    }

    private suspend fun readKnownTransferFromView(exact: String): RemoteTransfer =
        listTransfers("main").singleOrNull { it.hash.equals(exact, true) }
            ?: listCompleteSessionTransfers().singleOrNull { it.hash.equals(exact, true) }
            ?: error(tr("rpc.r_torrent_remote.known_rtorrent_transfer_is_missing_from_session",
                "Known rTorrent transfer is missing from session observation"))

    /** Only server-owned view names, never XML-RPC command fragments. */
    suspend fun listTransfers(view: String = "main"): List<RemoteTransfer> {
        require(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}").matches(view)) { tr("rpc.r_torrent_remote.invalid_view", "Invalid view") }
        val minimum = MINIMUM_FIELDS
        val extended = EXTENDED_FIELDS
        // Optional fields vary across rTorrent builds. Fall back only for
        // an explicit server-side command fault, not on timeouts or network loss.
        // A queue too large for one bounded reply is re-read in pages instead.
        val (rows, rich) = try {
            try {
                extractRows(call("d.multicall2", listOf("", view) + extended)) to true
            } catch (fault: RpcFault) {
                // A busy/forbidden RPC fault is not evidence that optional
                // rate fields are missing. Do not launch another full-list
                // request unless the server actually lacks a getter.
                if (!fault.isUnsupportedOptionalGetter()) throw fault
                extractRows(call("d.multicall2", listOf("", view) + minimum)) to false
            }
        } catch (_: RpcReplyTooLarge) {
            return listTransfersPaged(view)
        }
        require(rows.size <= MAX_TRANSFERS) { tr("rpc.r_torrent_remote.unexpectedly_large_torrent_list", "Unexpectedly large torrent list") }
        val fields = if (rich) extended.size else minimum.size
        return resolveInventoryDirectories(requireUniqueIdentities(rows.map { raw ->
            val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.invalid_torrent_row", "Invalid torrent row"))
            require(row.size == fields) { tr("rpc.r_torrent_remote.incompatible_rtorrent_field_layout",
                "Incompatible rTorrent field layout") }
            transferFromRow(row, rich)
        }))
    }

    /** Read metadata state in the same rTorrent row as size/progress. A
     * second request could combine a replaced placeholder with payload flags. */
    internal suspend fun listTransfersWithMetadata(view: String = "main"): List<RemoteTransfer> {
        require(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}").matches(view)) { tr("rpc.r_torrent_remote.invalid_view", "Invalid view") }
        return try {
            try {
                val rows = extractRows(call("d.multicall2", listOf("", view) + METADATA_FIELDS))
                require(rows.size <= MAX_TRANSFERS)
                resolveInventoryDirectories(requireUniqueIdentities(rows.map { raw ->
                    transferWithMetadata(raw as? List<*> ?: error(tr("rpc.r_torrent_remote.invalid_metadata_row", "Invalid metadata row")))
                }))
            } catch (_: RpcReplyTooLarge) {
                listTransfersPaged(view, includeMetadata = true)
            }
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            listTransfers(view)
        }
    }

    private fun transferWithMetadata(row: List<*>): RemoteTransfer {
        require(row.size == METADATA_FIELDS.size) { tr("rpc.r_torrent_remote.invalid_metadata_field_layout",
            "Invalid metadata field layout") }
        val flag = number(row[EXTENDED_FIELDS.size])
        require(flag in 0L..1L) { tr("rpc.r_torrent_remote.invalid_metadata_state_flag", "Invalid metadata state flag") }
        val failed = number(row[EXTENDED_FIELDS.size + 1])
        require(failed in 0L..1L) { tr("rpc.r_torrent_remote.invalid_file_check_flag", "Invalid file check flag") }
        val label = (row.last() as? String)?.takeIf { it.length <= 4_096 }
            ?.let { ClientLabelText.ruTorrent(it).filterNot(Char::isISOControl).trim() }
        val extra = EXTENDED_FIELDS.size + 2
        fun count(value: Any?) = nonNegativeNumber(value, tr("rpc.r_torrent_remote.peer_count", "peer count")).takeIf { it <= 10_000_000L }?.toInt()
        val facts = io.github.gamesbyian.chunks.model.ReportedTransferFacts
        return transferFromRow(row.take(EXTENDED_FIELDS.size), true).copy(metadataPending = flag == 1L, label = label,
            checkFailed = failed == 1L, connectedPeers = count(row[extra]), connectedSeeds = count(row[extra + 1]),
            finishedAtEpochMillis = facts.addedAtMillis(row[extra + 2]),
            remainingWantedBytes = wantedBytesLeft(row[extra + 3], row[extra + 4], row[extra + 5]),
            addedAtEpochMillis = facts.addedAtMillis((row[extra + 6] as? String)?.trim()?.toLongOrNull()),
            uploadedBytes = facts.counter(row[extra + 7]))
    }

    /**
     * `d.left_bytes` still counts skipped files, while `d.wanted_chunks` counts
     * only the missing pieces rTorrent will fetch (measured on 0.9.8). Pieces
     * are whole, so the smaller of the two never overstates a whole selection.
     */
    private fun wantedBytesLeft(left: Any?, wanted: Any?, chunkSize: Any?): Long {
        val bytes = nonNegativeNumber(left, tr("rpc.r_torrent_remote.bytes_left", "bytes left"))
        val pieces = nonNegativeNumber(wanted, tr("rpc.r_torrent_remote.wanted_piece_count", "wanted piece count"))
        val size = nonNegativeNumber(chunkSize, tr("rpc.r_torrent_remote.piece_size", "piece size"))
        return if (size != 0L && pieces > Long.MAX_VALUE / size) bytes else minOf(bytes, pieces * size)
    }

    /**
     * Large-queue path: one bounded `download_list` for identities, then
     * `system.multicall` pages of exact-hash getters. Any per-call fault (for
     * example a torrent erased mid-read) fails the whole snapshot closed rather
     * than publishing a partial or mixed list. Read-only; never retried here.
     */
    internal suspend fun listTransfersPaged(view: String, includeMetadata: Boolean = false): List<RemoteTransfer> {
        require(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}").matches(view)) { tr("rpc.r_torrent_remote.invalid_view", "Invalid view") }
        val minimum = MINIMUM_FIELDS
        val extended = if (includeMetadata) METADATA_FIELDS else EXTENDED_FIELDS
        val hashes = readViewIdentities(view)
        if (hashes.isEmpty()) {
            // Even an empty first read is not a stable snapshot: a server
            // could add a transfer before the paged fallback returns.
            check(readViewIdentities(view).isEmpty()) {
                tr("rpc.r_torrent_remote.rtorrent_view_membership_changed_during_paged_read",
                    "rTorrent view membership changed during paged read; refresh")
            }
            return emptyList()
        }

        fun getters(fields: List<String>) = fields.map { it.removeSuffix("=") }
        val rich = try {
            pagedRows(hashes.take(1), getters(extended))
            true
        } catch (fault: RpcFault) {
            // Large-list paging must not turn a transient operational error
            // into thousands of additional credentialed field reads.
            if (includeMetadata || !fault.isUnsupportedOptionalGetter()) throw fault
            false
        }
        val fields = getters(if (rich) extended else minimum)
        val transfers = ArrayList<RemoteTransfer>(hashes.size)
        for (page in hashes.chunked(PAGE_SIZE)) {
            val rows = pagedRowsWithinLimit(page, fields)
            for ((index, row) in rows.withIndex()) {
                val transfer = if (includeMetadata) transferWithMetadata(row) else transferFromRow(row, rich)
                require(transfer.hash.equals(page[index], ignoreCase = true)) {
                    tr("rpc.r_torrent_remote.rtorrent_returned_a_different_torrent_than_requested",
                        "rTorrent returned a different torrent than requested")
                }
                transfers += transfer
            }
        }
        // The view can change while thousands of exact-hash getters are read.
        // Refuse to publish a supposedly complete mixed-time inventory if its
        // membership changed; do not retry or assume that page success proves
        // a stable view. Reordering alone does not invalidate membership.
        val endHashes = readViewIdentities(view)
        check(hashes.size == endHashes.size &&
            hashes.map { it.uppercase(java.util.Locale.ROOT) }.toSet() ==
            endHashes.map { it.uppercase(java.util.Locale.ROOT) }.toSet()) {
            tr("rpc.r_torrent_remote.rtorrent_view_membership_changed_during_paged_read",
                "rTorrent view membership changed during paged read; refresh")
        }
        return resolveInventoryDirectories(requireUniqueIdentities(transfers))
    }

    private class UnresolvedRemoteDirectory : IllegalStateException(tr("rpc.r_torrent_remote.remote_directory_could_not_be_resolved",
        "Remote directory could not be resolved"))

    /** Only lexical child components are resolvable without server realpath/symlink evidence. */
    private fun relativeDirectorySuffix(raw: String): String {
        if (raw.isEmpty() || raw.length > 4096 ||
            raw.any { it.code < 32 || it.code == 127 || it == '\\' }) throw UnresolvedRemoteDirectory()
        if (raw in setOf(".", "./")) return ""
        val relative = raw.removePrefix("./").removeSuffix("/")
        if (!relative.split('/').all { it.isNotEmpty() && it != "." && it != ".." })
            throw UnresolvedRemoteDirectory()
        return relative
    }

    private suspend fun serverWorkingDirectory(): String {
        val cwd = try { call("system.cwd") as? String }
        catch (fault: RpcFault) {
            // Modern ruTorrent may forward this optional getter untrusted. This
            // exact method-scoped denial does not mean inventory authentication failed.
            val untrustedCwd = fault.code == "-507" && fault.message ==
                "Command \"system.cwd\" is not allowed for untrusted connections."
            if (!fault.isUnsupportedOptionalGetter() && !untrustedCwd) throw fault
            throw UnresolvedRemoteDirectory()
        } ?: throw UnresolvedRemoteDirectory()
        if (!RuTorrentDeleteData.safeDirectory(cwd, allowRoot = true)) throw UnresolvedRemoteDirectory()
        return cwd
    }

    /** Relative rTorrent roots are relative to THIS server process, never to Android. */
    private fun directoryAt(cwd: String, suffix: String): String {
        val directory = if (suffix.isEmpty()) cwd else cwd.trimEnd('/') + "/" + suffix
        if (directory.length > 4096) throw UnresolvedRemoteDirectory()
        return directory
    }

    private suspend fun resolveServerDirectory(raw: String): String {
        if (raw.startsWith('/')) return raw
        val suffix = relativeDirectorySuffix(raw)
        val cwd = serverWorkingDirectory()
        val directory = directoryAt(cwd, suffix)
        if (serverWorkingDirectory() != cwd) throw UnresolvedRemoteDirectory()
        return directory
    }

    private suspend fun observedDirectory(hash: String): String =
        resolveServerDirectory(call("d.directory", listOf(hash)) as? String ?: error(tr("rpc.r_torrent_remote.missing_remote_directory",
            "Missing remote directory")))

    /** A session-only operation can compare a raw relative root without authorizing any file access. */
    private suspend fun sessionDirectoryMatches(hash: String, reviewed: String): Boolean =
        if (reviewed.startsWith('/')) observedDirectory(hash) == reviewed
        else call("d.directory", listOf(hash)) == reviewed

    private suspend fun resolveInventoryDirectories(rows: List<RemoteTransfer>): List<RemoteTransfer> {
        val suffixes = rows.mapNotNull { row ->
            if (row.directory.startsWith('/')) null
            else try { row.directory to relativeDirectorySuffix(row.directory) }
            catch (_: UnresolvedRemoteDirectory) { null }
        }.toMap()
        if (suffixes.isEmpty()) return rows
        return try {
            // One shared read pair per snapshot, not two sequential RPCs per job.
            val cwd = serverWorkingDirectory()
            val resolved = rows.map { row ->
                val suffix = suffixes[row.directory] ?: return@map row
                try { row.copy(directory = directoryAt(cwd, suffix)) }
                catch (_: UnresolvedRemoteDirectory) { row }
            }
            if (serverWorkingDirectory() != cwd) rows else resolved
        } catch (_: UnresolvedRemoteDirectory) {
            // Keep unresolved rows readable. Auth/network/operational errors still propagate.
            rows
        }
    }

    private suspend fun readViewIdentities(view: String): List<String> {
        val hashes = extractRows(call("download_list", listOf("", view))).map {
            val hash = it as? String ?: error(tr("common.invalid_torrent_identity", "Invalid torrent identity"))
            require(identityPattern.matches(hash)) { tr("rpc.r_torrent_remote.invalid_torrent_infohash_in_client_view",
                "Invalid torrent infohash in client view") }
            hash
        }
        require(hashes.size <= MAX_TRANSFERS) { tr("rpc.r_torrent_remote.unexpectedly_large_torrent_list",
            "Unexpectedly large torrent list") }
        require(hashes.map { it.uppercase(java.util.Locale.ROOT) }.toSet().size == hashes.size) {
            tr("rpc.r_torrent_remote.rtorrent_client_view_contains_duplicate_transfer_identit",
                "rTorrent client view contains duplicate transfer identities")
        }
        return hashes
    }

    // Named/numbered gateways may allow the view getters but refuse exact multicall.
    // Reuse evidence on this transport from an existing paging request.
    @Volatile private var exactBatchObserved = false

    private suspend fun pagedRows(hashes: List<String>, getters: List<String>): List<List<Any?>> {
        val calls = hashes.flatMap { hash -> getters.map {
            // "d.custom=addtime" is the getter d.custom with one fixed argument.
            mapOf("methodName" to it.substringBefore('='), "params" to listOf(hash) +
                it.substringAfter('=', "").let { argument -> if (argument.isEmpty()) emptyList() else listOf(argument) })
        } }
        val results = extractRows(call("system.multicall", listOf(calls)))
        require(results.size == calls.size) { tr("rpc.r_torrent_remote.incomplete_rtorrent_multicall_reply",
            "Incomplete rTorrent multicall reply") }
        val rows = results.chunked(getters.size).map { row ->
            row.map { result ->
                val fault = result as? Map<*, *>
                if (fault != null) {
                    val code = fault["faultCode"]?.toString() ?: "unknown"
                    val unsupported = unsupportedGetter(code, fault["faultString"] as? String)
                    val message = if (unsupported) tr("rpc.r_torrent_remote.unsupported_method_in_rtorrent_field_read",
                        "Unsupported method in rTorrent field read")
                        else tr("rpc.r_torrent_remote.transfer_list_changed_or_a_field_is",
                            "Transfer list changed or a field is unavailable; refresh to try again")
                    throw RpcFault(code, message)
                }
                val single = result as? List<*> ?: error(tr("rpc.r_torrent_remote.invalid_multicall_result", "Invalid multicall result"))
                require(single.size == 1) { tr("rpc.r_torrent_remote.invalid_multicall_result", "Invalid multicall result") }
                single[0]
            }
        }
        if (!exactBatchObserved && getters.containsAll(EXACT_TRANSFER_GETTERS))
            exactBatchObserved = true
        return rows
    }

    /**
     * Only a *size-limited* read-only page may be retried as two smaller pages.
     * Server faults, timeouts, bad XML, identity mismatches and cancellations
     * still fail the entire snapshot. A single oversized row is irreducible.
     *
     * All pages retain their original order. The caller validates each
     * requested hash and re-reads view membership before publishing anything.
     */
    private suspend fun pagedRowsWithinLimit(
        hashes: List<String>, getters: List<String>
    ): List<List<Any?>> = try {
        pagedRows(hashes, getters)
    } catch (tooLarge: RpcReplyTooLarge) {
        if (hashes.size <= 1) throw tooLarge
        val middle = hashes.size / 2
        pagedRowsWithinLimit(hashes.subList(0, middle), getters) +
            pagedRowsWithinLimit(hashes.subList(middle, hashes.size), getters)
    }

    /** Progress and speeds of these exact transfers in one call; display only. One that has gone fails the read. */
    internal suspend fun readLiveProgress(hashes: List<String>): List<io.github.gamesbyian.chunks.LiveNumbers> {
        if (hashes.isEmpty()) return emptyList()
        require(hashes.all(identityPattern::matches)) { tr("rpc.r_torrent_remote.invalid_torrent_infohash", "Invalid torrent infohash") }
        return pagedRowsWithinLimit(hashes, listOf("d.hash", "d.completed_bytes", "d.state", "d.down.rate", "d.up.rate"))
            .mapIndexed { index, row ->
                val hash = row[0] as? String ?: error(tr("rpc.r_torrent_remote.missing_info_hash", "Missing info hash"))
                require(hash.equals(hashes[index], ignoreCase = true)) { tr("rpc.r_torrent_remote.rtorrent_answered_for_another_transfer",
                    "rTorrent answered for another transfer") }
                io.github.gamesbyian.chunks.LiveNumbers(hash, nonNegativeNumber(row[1], tr("rpc.r_torrent_remote.verified_bytes",
                    "verified bytes")),
                    nonNegativeNumber(row[3], tr("rpc.r_torrent_remote.download_rate", "download rate")), nonNegativeNumber(row[4], tr("rpc.r_torrent_remote.upload_rate",
                        "upload rate")),
                    downloading = number(row[2]) == 1L)
            }
    }

    private fun transferFromRow(row: List<*>, rich: Boolean): RemoteTransfer {
        val hash = row[0] as? String ?: error(tr("rpc.r_torrent_remote.missing_info_hash", "Missing info hash"))
        require(identityPattern.matches(hash)) { tr("rpc.r_torrent_remote.invalid_torrent_infohash_in_client_view",
            "Invalid torrent infohash in client view") }
        val size = nonNegativeNumber(row[2], tr("rpc.r_torrent_remote.torrent_size", "torrent size"))
        val completed = nonNegativeNumber(row[3], tr("rpc.r_torrent_remote.verified_bytes", "verified bytes"))
        require(completed <= size) { tr("rpc.r_torrent_remote.verified_bytes_exceed_torrent_size", "Verified bytes exceed torrent size") }
        val state = number(row[4])
        require(state in 0L..1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_state_flag", "Invalid rTorrent state flag") }
        // Names and directories later serve as optimistic-concurrency
        // witnesses for exact-session Remove and Move. Truncating a remote
        // value here changes that identity and falsely advertises a complete
        // inventory. Refuse unrepresentable rows instead of manufacturing
        // shorter paths or names. Do not trim otherwise valid literal spaces.
        val name = row[1] as? String ?: error(tr("rpc.r_torrent_remote.missing_torrent_name", "Missing torrent name"))
        val directory = row[5] as? String ?: error(tr("rpc.r_torrent_remote.missing_remote_path", "Missing remote path"))
        require(name.length <= 2048 && directory.length <= 4096) {
            tr("rpc.r_torrent_remote.rtorrent_returned_an_overlong_transfer_identity_refresh",
                "rTorrent returned an overlong transfer identity; refresh the account")
        }
        return RemoteTransfer(
            hash = hash,
            name = name,
            sizeBytes = size,
            completedBytes = completed,
            started = state == 1L,
            directory = directory,
            downBytesPerSecond = if (rich) nonNegativeNumber(row[6], tr("rpc.r_torrent_remote.download_rate", "download rate")) else null,
            upBytesPerSecond = if (rich) nonNegativeNumber(row[7], tr("rpc.r_torrent_remote.upload_rate", "upload rate")) else null,
            ratioThousandths = if (rich) nonNegativeNumber(row[8], "ratio") else null
        )
    }

    // A case-insensitive duplicate hash in a single server view cannot be
    // treated as two independent Transfers. Compose uses infohash for keys,
    // and all control RPCs target it exactly. Refuse the entire ambiguous
    // snapshot; never silently pick one row or merge differing metadata.
    private fun requireUniqueIdentities(parsed: List<RemoteTransfer>): List<RemoteTransfer> {
        val identities = HashSet<String>(parsed.size)
        require(parsed.all {
            identities.add(it.hash.uppercase(java.util.Locale.ROOT))
        }) { tr("rpc.r_torrent_remote.rtorrent_client_view_contains_duplicate_transfer_identit",
            "rTorrent client view contains duplicate transfer identities") }
        return parsed
    }

    /**
     * Load a NEW test transfer stopped at an explicit server directory.
     *
     * The d.directory.set post-load expression selects a parent destination
     * consistently for single- and multi-file transfers. For multi-file
     * torrents, rTorrent creates/uses a child named after the torrent.
     * There is no automatic retry,
     * external content download, filesystem move, or silent duplicate edit.
     * Real hosted-server acceptance is still required.
     */
    /** Refuse a stale default preview before sending even the first Add write. */
    private suspend fun prepareLoad(plan: StoppedRemoteAddPlan, namesTracker: Boolean, beforeLoad: suspend () -> Unit,
                                    torrentBytes: Int = 0) {
        if (plan.useRemoteDefault && plan.destination.isNotEmpty()) {
            check(defaultDirectory() == plan.destination) {
                tr("rpc.r_torrent_remote.remote_default_location_is_missing_or_changed",
                    "Remote default location is missing or changed. Review this Add again.")
            }
        }
        if (!namesTracker && dhtDisabled()) throw RTorrentNeedsTrackerException()
        requireRequestAccepted(torrentBytes)
        beforeLoad()
    }

    /**
     * A request over `network.xmlrpc.size_limit` is refused whole, by default above 512 KiB. A smaller file is not
     * asked about, and a version without the getter is left to the exact readback after the load.
     */
    private suspend fun requireRequestAccepted(torrentBytes: Int) {
        // Base64 plus the method, folder and other options around it.
        val needed = (torrentBytes + 2L) / 3 * 4 + 16_384
        if (needed <= DEFAULT_REQUEST_LIMIT) return
        val accepted = try { call("network.xmlrpc.size_limit") as? Long } catch (_: RpcFault) { null } ?: return
        if (accepted in 1 until needed) throw RTorrentRequestTooLargeException(accepted, needed)
    }

    /**
     * With `dht.mode.set = disable` rTorrent acknowledges a load without trackers, then drops it. Only that exact
     * report refuses; any other mode, or none, leaves the exact readback after the load to decide.
     */
    private suspend fun dhtDisabled(): Boolean {
        val report = try { call("dht.statistics") } catch (_: RpcFault) { return false }
        return (report as? Map<*, *>)?.get("dht") == "disable"
    }

    /**
     * What one load sets: the reviewed folder, and `addtime`, the custom value where ruTorrent and Flood record when a
     * transfer was added. rTorrent keeps no such time itself.
     */
    private fun loadOptions(plan: StoppedRemoteAddPlan): List<String> =
        listOfNotNull(("d.directory.set=" + plan.destination).takeUnless { plan.useRemoteDefault },
            "d.custom.set=addtime," + System.currentTimeMillis() / 1_000)

    suspend fun loadStopped(plan: StoppedRemoteAddPlan, beforeLoad: suspend () -> Unit = {}): RemoteAddOutcome {
        val existing = listTransfers("main")
        if (existing.any { it.hash.equals(plan.expectedInfoHash, ignoreCase = true) }) {
            return RemoteAddOutcome.AlreadyPresent(plan.expectedInfoHash)
        }
        // View membership cannot prove absence from the server session.
        // This exact-hash read is required before any non-idempotent load.
        if (lookupName(plan.expectedInfoHash) != null) {
            return RemoteAddOutcome.AlreadyPresent(plan.expectedInfoHash)
        }
        prepareLoad(plan, plan.namesTracker, beforeLoad)
        try {
            val params = listOf<Any>("", plan.source) + loadOptions(plan)
            call("load.verbose", params)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The backend may apply load before returning a timeout, fault,
            // truncated XML, or other malformed acknowledgement. None proves
            // rollback or authorizes a second Add.
            return RemoteAddOutcome.Uncertain(plan.expectedInfoHash)
        }
        return awaitFreshStoppedAddReadback(plan)
    }

    /**
     * Load exact validated v1 .torrent metadata bytes with an explicitly
     * chosen server directory. The raw bytes are sent as XML-RPC base64,
     * matching the manually testable Python load.raw_verbose protocol.
     *
     * No implicit start, automatic retry, overwrite, filesystem move or
     * post-failure cleanup. Live Seedhost acceptance remains separate.
     */
    suspend fun loadStoppedTorrentBytes(
        torrentBytes: ByteArray, destination: String, useRemoteDefault: Boolean = false,
        beforeLoad: suspend () -> Unit = {}
    ): RemoteAddOutcome =
        loadStoppedTorrentBytes(torrentBytes, destination, useRemoteDefault, beforeLoad, beforeWrite = {})

    internal suspend fun loadStoppedTorrentBytes(
        torrentBytes: ByteArray, destination: String, useRemoteDefault: Boolean,
        beforeLoad: suspend () -> Unit, beforeWrite: () -> Unit
    ): RemoteAddOutcome {
        val newMetainfo = TorrentMetainfoReader.forNewRemoteAdd(torrentBytes)
        val inspected = TorrentMetainfoReader.preview(torrentBytes)
        val hash = inspected.infoHashV1
        val link = "magnet:?xt=urn:btih:" + hash
        val plan = if (useRemoteDefault) StoppedRemoteAddPlan.fromMagnetAtRemoteDefault(link, destination)
            else StoppedRemoteAddPlan.fromMagnet(link, destination)
        if (listTransfers("main").any { it.hash.equals(hash, ignoreCase = true) }) {
            return RemoteAddOutcome.AlreadyPresent(hash)
        }
        if (lookupName(hash) != null) return RemoteAddOutcome.AlreadyPresent(hash)
        prepareLoad(plan, TorrentMetainfoReader.namesTracker(newMetainfo), beforeLoad, newMetainfo.size)
        try {
            val params = listOf<Any>("", newMetainfo) + loadOptions(plan)
            call("load.raw_verbose", params, beforeWrite)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (status: RpcHttpStatusException) {
            if (status.status == 413) throw RTorrentRequestTooLargeException.byWebServer()
            return RemoteAddOutcome.Uncertain(hash)
        } catch (_: Exception) {
            // A malformed acknowledgement may arrive after load.raw_verbose
            // was applied. Never retry an uncertain non-idempotent Add.
            return RemoteAddOutcome.Uncertain(hash)
        }
        return awaitFreshStoppedAddReadback(plan)
    }

    /**
     * Add-and-Start uses rTorrent's native start-on-load commands, the same
     * lifecycle entry point that ruTorrent uses for its ordinary Start option.
     * Stopped-only and priority-before-start adds retain the existing two-step
     * flow. The single non-idempotent load is preflighted and NEVER replayed.
     *
     * An ACK is insufficient: only this exact hash, expected parent directory,
     * and both started AND active flags can produce Started. This is engine
     * activity, not evidence of peers or downloaded bytes.
     */
    internal suspend fun loadStarted(plan: StoppedRemoteAddPlan, beforeLoad: suspend () -> Unit = {}): RemoteAddAndStart {
        val hash = plan.expectedInfoHash
        if (listTransfers("main").any { it.hash.equals(hash, ignoreCase = true) } ||
            lookupName(hash) != null) {
            return RemoteAddAndStart.AddedStopped(RemoteAddOutcome.AlreadyPresent(hash))
        }
        prepareLoad(plan, plan.namesTracker, beforeLoad)
        try {
            val params = listOf<Any>("", plan.source) + loadOptions(plan)
            call("load.start", params)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A failed acknowledgement can follow a successful load. No retry.
            return RemoteAddAndStart.StartNotVerified(hash, null)
        }
        return awaitNativeStartedReadback(plan)
    }

    internal suspend fun loadStartedTorrentBytes(
        torrentBytes: ByteArray, destination: String, useRemoteDefault: Boolean = false,
        beforeLoad: suspend () -> Unit = {}
    ): RemoteAddAndStart {
        val newMetainfo = TorrentMetainfoReader.forNewRemoteAdd(torrentBytes)
        val hash = TorrentMetainfoReader.preview(torrentBytes).infoHashV1
        val link = "magnet:?xt=urn:btih:" + hash
        val plan = if (useRemoteDefault) StoppedRemoteAddPlan.fromMagnetAtRemoteDefault(link, destination)
            else StoppedRemoteAddPlan.fromMagnet(link, destination)
        if (listTransfers("main").any { it.hash.equals(hash, ignoreCase = true) } ||
            lookupName(hash) != null) {
            return RemoteAddAndStart.AddedStopped(RemoteAddOutcome.AlreadyPresent(hash))
        }
        prepareLoad(plan, TorrentMetainfoReader.namesTracker(newMetainfo), beforeLoad, newMetainfo.size)
        try {
            val params = listOf<Any>("", newMetainfo) + loadOptions(plan)
            call("load.raw_start", params)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (status: RpcHttpStatusException) {
            if (status.status == 413) throw RTorrentRequestTooLargeException.byWebServer()
            return RemoteAddAndStart.StartNotVerified(hash, null)
        } catch (_: Exception) {
            return RemoteAddAndStart.StartNotVerified(hash, null)
        }
        return awaitNativeStartedReadback(plan)
    }

    /**
     * Explicit read-only recovery for the original native Add-with-Start
     * intent after a lost ACK, timeout or pending activation. The original
     * reviewed identity and Place must agree; no mutation is attempted.
     * Never use stopped-Add reconciliation for an already active torrent.
     */
    internal suspend fun reconcileStartedAdd(plan: StoppedRemoteAddPlan): RemoteAddAndStart =
        awaitNativeStartedReadback(plan)

    /** Read only, scoped to the submitted hash and reviewed server parent. */
    internal suspend fun readAddProgress(plan: StoppedRemoteAddPlan): RemoteAddProgress {
        val hash = plan.expectedInfoHash
        try {
            val name = lookupName(hash) ?: return RemoteAddProgress(registered = false)
            suspend fun metadataFlag(): Boolean? = try {
                val flag = number(call("d.is_meta", listOf(hash)))
                require(flag in 0L..1L) { tr("rpc.r_torrent_remote.invalid_metadata_flag", "Invalid metadata flag") }
                flag == 1L
            } catch (fault: RpcFault) {
                if (!fault.isUnsupportedOptionalGetter()) throw fault
                null
            }
            val pending = metadataFlag()
            val nativeMetadata = pending == true && plan.useRemoteDefault && plan.destination.isEmpty()
            if (!nativeMetadata && readVerifiedAddDirectory(hash, plan.destination, name) == null) {
                if (lookupName(hash) != name) return RemoteAddProgress(registered = true)
                error(tr("rpc.r_torrent_remote.the_registered_torrent_is_outside_the_reviewed",
                    "The registered torrent is outside the reviewed destination"))
            }
            val traffic = readTrafficSample(hash)
            val state = number(call("d.state", listOf(hash)))
            require(state in 0L..1L) { tr("rpc.r_torrent_remote.invalid_started_flag", "Invalid started flag") }
            // Metadata promotion replaces a placeholder with a new full job.
            // Never combine its tiny metadata size with payload counters.
            if (pending != metadataFlag()) return RemoteAddProgress(registered = true)
            check((call("d.hash", listOf(hash)) as? String)?.equals(hash, true) == true)
            return RemoteAddProgress(true, pending, state == 1L, traffic)
        } catch (fault: RpcFault) {
            if (!fault.isUnknownInfoHash()) throw fault
            // Upstream process_meta_download temporarily erases the exact
            // placeholder while recreating the full download. No write retry.
            return RemoteAddProgress(registered = false)
        }
    }

    /**
     * Confirm only the exact registered hash and reviewed parent Place.
     * Used after a lost Start reply when a peerless magnet may be registered
     * but not yet have metadata or active payload. This is deliberately less
     * than verification of requested Start and cannot attribute who added it.
     *
     * Do not use readAddProgress.registered here: metadata promotion can
     * momentarily expose a name without a stable/verified directory. The hash
     * must agree both before and after the existing strict folder readback.
     * A mismatched folder, vanished hash or fault cannot unlock a new Add.
     */
    internal suspend fun readRegisteredAddAtReviewedPlace(plan: StoppedRemoteAddPlan): Boolean {
        val hash = plan.expectedInfoHash
        val name = lookupName(hash) ?: return false
        suspend fun guardHash() {
            check((call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_session_identity_changed_during_add_recovery",
                    "rTorrent session identity changed during Add recovery")
            }
        }
        guardHash()
        val reviewedPlaceVerified = readVerifiedAddDirectory(hash, plan.destination, name) != null
        guardHash()
        return reviewedPlaceVerified
    }

    /**
     * Extra read-only proof for revoking an *unacknowledged* exact Add-session
     * acknowledgment on a newer, original-account readback. An empty main
     * view, failed RPC, bad flag, unknown metadata or one disappeared placeholder
     * are inconclusive. Repeated exact-hash reads are needed because rTorrent
     * can replace a magnet's metadata-only job with its final session entry.
     *
     * Null means no authoritative contrary witness. All checks issue d.* getters
     * only. Neither result grants authorization to replay the original write.
     */
    internal suspend fun readExactAddContradiction(
        plan: StoppedRemoteAddPlan
    ): RemoteAddContradiction? {
        val hash = plan.expectedInfoHash
        data class DifferentPlace(val name: String, val directory: String, val multi: Long)

        suspend fun stableDifferentPlace(): DifferentPlace? {
            // No concrete parent was reviewed for an unknown native default.
            // A later absolute payload root cannot contradict an empty preview.
            if (plan.useRemoteDefault && plan.destination.isEmpty()) return null
            val name = lookupName(hash) ?: return null
            // A malformed/partial metainfo name cannot establish a changed Place.
            if (name.isBlank() || name.length > 255 || name == "." || name == ".." ||
                name.any { it == '/' || it == '\\' || it.code < 32 }) return null
            suspend fun exactHash(): Boolean =
                (call("d.hash", listOf(hash)) as? String)?.equals(hash, true) == true
            if (!exactHash()) return null
            // Metadata promotion can temporarily replace the directory/name
            // and leave the exact hash unavailable. Never revoke in that phase.
            if (number(call("d.is_meta", listOf(hash))) != 0L) return null
            val directory = observedDirectory(hash)
            val multi = number(call("d.is_multi_file", listOf(hash)))
            if (multi !in 0L..1L) return null
            if (!exactHash() || lookupName(hash) != name) return null
            val expected = if (multi == 1L) plan.destination.trimEnd('/') + "/" + name
                else plan.destination
            if (directory == expected || directory.length !in 2..4096 ||
                !directory.startsWith("/") || directory.any { it.code < 32 || it.code == 127 } ||
                directory.split('/').drop(1).any { it.isBlank() || it == "." || it == ".." })
                return null
            return DifferentPlace(name, directory, multi)
        }

        return try {
            val initialName = lookupName(hash)
            if (initialName == null) {
                // d.name alone can momentarily disappear during magnet
                // promotion. Independently check d.hash and repeat both.
                if (sessionContainsExactHash(hash)) return null
                kotlinx.coroutines.delay(350L)
                if (lookupName(hash) != null || sessionContainsExactHash(hash)) null
                else RemoteAddContradiction.ABSENT
            } else {
                val first = stableDifferentPlace() ?: return null
                kotlinx.coroutines.delay(350L)
                val second = stableDifferentPlace()
                if (first == second) RemoteAddContradiction.WRONG_PLACE else null
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // 401/403, unknown capability, malformed reply and transient
            // session churn cannot revoke a previously legitimate positive.
            null
        }
    }

    /**
     * Bounded READ-ONLY post-load polling, never a second load or lifecycle
     * command. In-flight hashing or a server policy can delay activation.
     * Unknown readback must remain non-verified, with explicit user refresh.
     */
    private suspend fun awaitNativeStartedReadback(
        plan: StoppedRemoteAddPlan
    ): RemoteAddAndStart {
        val hash = plan.expectedInfoHash
        var observedState: Boolean? = null
        for (attempt in 0 until 8) {
            try {
                val name = lookupName(hash)
                if (name != null) {
                    suspend fun exactHash(): Boolean =
                        (call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true
                    if (!exactHash()) return RemoteAddAndStart.StartNotVerified(hash, null)
                    val destination = readVerifiedAddDirectory(hash, plan.destination, name)
                    val state = number(call("d.state", listOf(hash)))
                    val active = number(call("d.is_active", listOf(hash)))
                    if (!exactHash() || state !in 0L..1L || active !in 0L..1L)
                        return RemoteAddAndStart.StartNotVerified(hash, null)
                    observedState = state == 1L
                    if (destination == null) return RemoteAddAndStart.StartNotVerified(hash, null)
                    if (state == 1L && active == 1L) return RemoteAddAndStart.Started(hash)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return RemoteAddAndStart.StartNotVerified(hash, null)
            }
            if (attempt < 7) kotlinx.coroutines.delay(400L)
        }
        return RemoteAddAndStart.StartNotVerified(hash,
            observedState?.let { LifecycleOutcome.Pending(true, it) })
    }

    /**
     * rTorrent may acknowledge load.verbose/load.raw_verbose before the new
     * torrent is visible through the main view. Wait a bounded ~2.8s using
     * READ-ONLY exact-hash observations. This never repeats Add, changes a
     * directory or silently starts a torrent. Start-after-Add may proceed
     * once the original reviewed identity, stopped state and Place agree.
     * A gateway error or unknown result exits immediately without retrying.
     */
    private suspend fun awaitFreshStoppedAddReadback(
        plan: StoppedRemoteAddPlan
    ): RemoteAddOutcome {
        for (attempt in 0 until 8) {
            val outcome = reconcileStoppedAdd(plan)
            if (outcome !is RemoteAddOutcome.PendingVerification) return outcome
            if (attempt < 7) kotlinx.coroutines.delay(400L)
        }
        return RemoteAddOutcome.PendingVerification(plan.expectedInfoHash)
    }

    /**
     * READ ONLY: reconcile a previous stopped Add after an uncertain RPC reply.
     * Uses only server inventory + exact-hash directory/type/state getters.
     * Never invokes load, starts a torrent, changes a directory or retries.
     *
     * VerifiedStopped proves the desired observed state, NOT whether this
     * session or a different client originally added the torrent.
     */
    suspend fun reconcileStoppedAdd(plan: StoppedRemoteAddPlan): RemoteAddOutcome {
        return try {
            val matches = listTransfers("main").filter {
                it.hash.equals(plan.expectedInfoHash, ignoreCase = true)
            }
            if (matches.isEmpty()) {
                // A host may not publish newly loaded jobs in the main view.
                // An exact session lookup can still positively verify the
                // stopped destination without a second non-idempotent Add.
                reconcileStoppedAddOutsideMain(plan)
            } else if (matches.size != 1) {
                RemoteAddOutcome.PendingVerification(plan.expectedInfoHash)
            } else {
                val item = matches.single()
                val hash = plan.expectedInfoHash
                // A matching d.multicall2 row is a view observation, not an
                // exact-session witness for subsequent per-hash getters. Match
                // the hidden-view Add recovery: bracket directory and stopped
                // flags with read-only d.hash on THIS authenticated endpoint.
                // An inconsistent gateway must not release Start after Add.
                suspend fun guardHash() {
                    check((call("d.hash", listOf(hash)) as? String)
                        ?.equals(hash, ignoreCase = true) == true) {
                        tr("rpc.r_torrent_remote.rtorrent_returned_another_session_during_visible_add",
                            "rTorrent returned another session during visible Add readback")
                    }
                }
                guardHash()
                val directory = readVerifiedAddDirectory(hash, plan.destination, item.name)
                // d.state=0 can coexist transiently with an active engine.
                // The hidden-view readback already requires inactivity; the
                // visible main-view path must uphold the same stopped promise
                // before Add-and-Start can dispatch a second mutation.
                val state = number(call("d.state", listOf(hash)))
                val active = number(call("d.is_active", listOf(hash)))
                guardHash()
                if (!item.started && state == 0L && active == 0L && directory != null) {
                    RemoteAddOutcome.VerifiedStopped(plan.expectedInfoHash, directory)
                } else {
                    RemoteAddOutcome.PendingVerification(plan.expectedInfoHash)
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: RpcFault) {
            RemoteAddOutcome.PendingVerification(plan.expectedInfoHash)
        } catch (_: Exception) {
            // A successful Add followed by a malformed readback is uncertain,
            // not a failure that invites a duplicate load.
            RemoteAddOutcome.Uncertain(plan.expectedInfoHash)
        }
    }

    /**
     * No main-view row does not mean the load failed: a session can hold jobs
     * outside that view. Verify the exact infohash independently with bounded
     * read-only getters, both before and after checking its destination and
     * stopped/inactive state. Never issue load/start or infer absence from
     * view membership. All exceptions remain pending/uncertain in the caller.
     */
    private suspend fun reconcileStoppedAddOutsideMain(
        plan: StoppedRemoteAddPlan
    ): RemoteAddOutcome {
        val hash = plan.expectedInfoHash
        val name = lookupName(hash) ?: return RemoteAddOutcome.PendingVerification(hash)
        suspend fun guardHash() {
            check((call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_returned_another_infohash_during_exact_add",
                    "rTorrent returned another infohash during exact Add readback")
            }
        }
        guardHash()
        val directory = readVerifiedAddDirectory(hash, plan.destination, name)
        val state = number(call("d.state", listOf(hash)))
        val active = number(call("d.is_active", listOf(hash)))
        guardHash()
        return if (directory != null && state == 0L && active == 0L)
            RemoteAddOutcome.VerifiedStopped(hash, directory)
        else RemoteAddOutcome.PendingVerification(hash)
    }

    /**
     * A user-selected Add destination is the *parent* directory. rTorrent's
     * d.directory_base.set is NOT suitable here: for multi-file torrents it
     * suppresses the torrent-name subdirectory, potentially colliding with
     * unrelated existing files. Use d.directory.set and verify the resulting
     * root according to d.is_multi_file and the reported torrent name.
     */
    private suspend fun readVerifiedAddDirectory(
        hash: String, parent: String, name: String
    ): String? {
        val directory = observedDirectory(hash)
        // rTorrent defines this as a boolean. Treat malformed/unknown
        // gateway values as inconclusive, never as proof of a multi-file
        // root that can release an attempted Universal Add ticket.
        val multiFlag = number(call("d.is_multi_file", listOf(hash)))
        require(multiFlag == 0L || multiFlag == 1L) { tr("common.invalid_rtorrent_multi_file_flag", "Invalid rTorrent multi-file flag") }
        if (parent.isEmpty()) {
            // Native-default selection has no invented parent to compare against.
            // A magnet's metadata scratch directory is not its payload Place.
            if (number(call("d.is_meta", listOf(hash))) != 0L) return null
            if (!RuTorrentDeleteData.safeDirectory(directory, allowRoot = true)) return null
            if (multiFlag == 1L && (name.isBlank() || name == "." || name == ".." ||
                    name.any { it == '/' || it == '\\' || it.code < 32 || it.code == 127 } ||
                    !directory.endsWith("/$name"))) return null
            return directory.takeIf { observedDirectory(hash) == it }
        }
        val expected = if (multiFlag == 1L) {
            if (name.isBlank() || name == "." || name == ".." ||
                name.contains('/') || name.contains('\\') || name.any { it.code < 32 }) {
                return null
            }
            parent.trimEnd('/') + "/" + name
        } else parent
        return directory.takeIf { it == expected }
    }

    /**
     * Explicitly remove one known torrent identity from rTorrent's session.
     *
     * Name and path are optimistic concurrency guards against stale UI state.
     * No payload deletion, automatic retries, or implicit cleanup. An
     * HTTP timeout after d.erase is not proof of failure.
     */
    suspend fun eraseFromSession(hash: String, expectedName: String, expectedDirectory: String): SessionEraseOutcome =
        eraseFromSession(hash, expectedName, expectedDirectory) {}

    internal suspend fun eraseFromSession(
        hash: String, expectedName: String, expectedDirectory: String, beforeWrite: () -> Unit
    ): SessionEraseOutcome =
        TransferActionLog.remote(actionEnvironment, hash, TransferActionKind.REMOVE, SessionEraseOutcome::recorded) {
            eraseFromSessionNow(hash, expectedName, expectedDirectory, beforeWrite, it)
        }

    private suspend fun eraseFromSessionNow(
        hash: String, expectedName: String, expectedDirectory: String, beforeWrite: () -> Unit,
        recordWrite: () -> Unit
    ): SessionEraseOutcome {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) {
            tr("rpc.r_torrent_remote.only_exact_40_character_torrent_hashes_can", "Only exact 40-character torrent hashes can be erased")
        }
        require(expectedName.isNotBlank() && expectedDirectory.isNotBlank() && expectedDirectory.length <= 4096) {
            tr("rpc.r_torrent_remote.expected_current_torrent_name_and_directory", "Expected current torrent name and directory")
        }
        val matching = listTransfers("main").filter {
            it.hash.equals(hash, ignoreCase = true)
        }
        if (matching.isEmpty()) {
            // A view may hide a torrent without removing it from the session.
            // The exact-hash getter is independent of view membership.
            if (confirmedAbsentExactHash(hash)) return SessionEraseOutcome.AlreadyAbsent(hash)
            error(tr("rpc.r_torrent_remote.torrent_still_exists_outside_the_main_view",
                "Torrent still exists outside the main view; refresh before removal"))
        }
        require(matching.size == 1) { tr("rpc.r_torrent_remote.ambiguous_torrent_identity", "Ambiguous torrent identity") }
        require(matching.single().name == expectedName &&
            matching.single().directory == expectedDirectory) {
            tr("rpc.r_torrent_remote.torrent_name_or_location_changed_refresh_before",
                "Torrent name or location changed; refresh before removal")
        }
        // The main-view snapshot is not a lock. A second client can rename or
        // relocate the selected job while this confirmation is in progress.
        // Re-read exact-session identity and location immediately before erase,
        // refusing stale consent instead of relying on the unchanged hash alone.
        // These reads narrow the race; rTorrent exposes no atomic compare/erase.
        check(sessionContainsExactHash(hash)) { tr("rpc.r_torrent_remote.torrent_disappeared_before_removal_refresh",
            "Torrent disappeared before removal; refresh") }
        val latestName = lookupName(hash)
        val directoryMatches = sessionDirectoryMatches(hash, expectedDirectory)
        check(latestName == expectedName && directoryMatches) {
            tr("rpc.r_torrent_remote.torrent_name_or_location_changed_refresh_before",
                "Torrent name or location changed; refresh before removal")
        }
        check(sessionContainsExactHash(hash)) { tr("rpc.r_torrent_remote.torrent_disappeared_before_removal_refresh",
            "Torrent disappeared before removal; refresh") }
        requireNoPendingDataDeletion(hash)
        try {
            call("d.erase", listOf(hash)) {
                beforeWrite()
                recordWrite()
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (refused: ClientRefusedException) {
            throw refused
        } catch (_: Exception) {
            // Even a malformed success/fault envelope may follow an applied
            // erase. Never repeat an ambiguous session mutation.
            return SessionEraseOutcome.Uncertain(hash)
        }
        return try {
            if (confirmedAbsentExactHash(hash)) SessionEraseOutcome.VerifiedRemoved(hash)
            else SessionEraseOutcome.PendingRemoval(hash)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Invalid or unavailable readback never proves absence.
            SessionEraseOutcome.Uncertain(hash)
        }
    }


    /**
     * ruTorrent's erasedata marks a job in `d.custom5`, and a hook then deletes the files of any marked job that is
     * erased, whoever erases it. So what the client holds now decides, never what capability discovery found or whether
     * it ran: a clear mark, a client known to have no mark, or hooks known to ignore it. Other programs keep labels in
     * `custom5`, so a set mark matters only while something could act on it. Every refusal here means nothing was sent.
     */
    private suspend fun requireNoPendingDataDeletion(hash: String) {
        val marker = try { call("d.custom5", listOf(hash)) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) {
            if (failure is RpcFault && failure.isUnsupportedOptionalGetter() && listsNoDeletionMarker()) return
            throw uninspectedDeletionMarker()
        }
        if (marker == "" || marker == "0" || marker == 0L) return
        if (marker !is String && marker !is Long) throw uninspectedDeletionMarker()
        val hooks = try { call("method.get", listOf("", "event.download.erased")) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { throw uninspectedDeletionMarker() }
        if (!RuTorrentDeleteData.onlyBuiltInErasedHooks(hooks))
            throw ClientRefusedException(tr("rpc.r_torrent_remote.this_session_already_has_a_pending_data",
                "This session already has a pending data-deletion flag. Inspect its cleanup before session-only removal."))
    }

    /** A bare unknown-method fault can equally be a denial, so the client's own list has to agree. */
    private suspend fun listsNoDeletionMarker(): Boolean {
        val methods = try { listedMethods() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null } ?: return false
        return "d.erase" in methods && methods.none { it == "d.custom5" || it == "d.get_custom5" }
    }

    private fun uninspectedDeletionMarker() = ClientRefusedException(tr("rpc.r_torrent_remote.chunks_could_not_check_whether_this_client",
        "Chunks could not check whether this client has this transfer's files marked for deletion. Nothing was removed."))

    @Volatile private var deletionCapability: RemoteDeleteCapability? = null

    /** Bounded, non-mutating discovery, scoped to this immutable endpoint/principal. */
    suspend fun discoverDeleteDataCapability(force: Boolean = false): RemoteDeleteCapability {
        deletionCapability?.takeIf { !force && it.isFresh(addAccountScope()) }?.let { return it }
        fun snapshot(state: RemoteCapabilityState, adapter: RemoteDeleteAdapter?, reason: String) =
            RemoteDeleteCapability(state, adapter, reason, System.currentTimeMillis(), addAccountScope())
                .also { deletionCapability = it }
        val plugin = RuTorrentDeleteData.endpoint(endpoint) ?: return snapshot(
            RemoteCapabilityState.UNSUPPORTED, null, tr("rpc.r_torrent_remote.this_connection_has_no_validated_rutorrent_mount",
                "This connection has no validated ruTorrent mount."))
        return try {
            val status = readDeleteResource(plugin, "HEAD").first
            if (status in setOf(401, 403, 407)) return snapshot(RemoteCapabilityState.RESTRICTED,
                null, tr("rpc.r_torrent_remote.this_client_denied_access_to_the_deletion",
                    "This client denied access to the deletion endpoint."))
            val scriptUri = URI.create(plugin.toString().removeSuffix("action.php") + "init.js")
            val (scriptStatus, script) = readDeleteResource(scriptUri, "GET")
            if (scriptStatus == 200 && script.contains("plugins/erasedata/action.php") &&
                script.contains("rTorrentStub.prototype.removewithdata") &&
                script.contains("mode=removewithdata") && (status in 200..299 || status in setOf(405, 500)))
                return snapshot(RemoteCapabilityState.SUPPORTED, RemoteDeleteAdapter.ERASEDATA_HTTP,
                    tr("rpc.r_torrent_remote.the_rutorrent_client_advertises_its_deletion_endpoint",
                        "The ruTorrent client advertises its deletion endpoint; write permission is unverified."))
            if (scriptStatus == 200 && RuTorrentDeleteData.legacyBrowserAdapter(script) &&
                RuTorrentDeleteData.registeredLegacyHooks(call("method.get", listOf("", "event.download.erased")), auth.username))
                snapshot(RemoteCapabilityState.SUPPORTED, RemoteDeleteAdapter.REGISTERED_ERASE_HOOKS,
                    tr("rpc.r_torrent_remote.the_rutorrent_client_and_this_accounts_registered",
                        "The ruTorrent client and this account’s registered deletion hooks agree. Cleanup is asynchronous."))
            else snapshot(if (status == 404 && scriptStatus == 404) RemoteCapabilityState.UNSUPPORTED
                else RemoteCapabilityState.UNKNOWN, null,
                if (status == 405) tr("rpc.r_torrent_remote.the_plugin_route_refused_head_405_no",
                    "The plugin route refused HEAD (405); no supported adapter was verified.")
                else if (status == 404) tr("rpc.r_torrent_remote.the_plugin_endpoint_was_not_found_404",
                    "The plugin endpoint was not found (404); no safe alternative adapter was verified.")
                else tr("rpc.r_torrent_remote.no_safe_deletion_adapter_was_verified_endpoint",
                    "No safe deletion adapter was verified (endpoint HTTP {status}, client HTTP {scriptStatus}).",
                    status, scriptStatus))
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
          catch (_: RpcFault) { snapshot(RemoteCapabilityState.RESTRICTED, null,
              tr("rpc.r_torrent_remote.this_client_restricts_deletion_capability_introspection",
                  "This client restricts deletion capability introspection.")) }
          catch (failure: Exception) { snapshot(RemoteCapabilityState.UNKNOWN, null,
              tr("rpc.r_torrent_remote.remote_deletion_support_could_not_be_checked",
                  "Remote deletion support could not be checked ({javaClassSimpleName}). Reconnect or recheck.",
                  failure.javaClass.simpleName)) }
    }

    /** Read-only same-instance resources; authenticate only after their own challenge. */
    private suspend fun readDeleteResource(uri: URI, method: String): Pair<Int, String> {
        var authorization: String? = null
        repeat(2) { attempt ->
            val result = ClientRpcHttp.exchange(uri, auth.username, method, null, null,
                mapOf("Authorization" to authorization), timeoutMs = 5_000) { response ->
                val status = response.code
                if (status == 401 && attempt == 0 && auth.username.isNotEmpty()) {
                    authorization = HttpRpcAuthorization.fromChallenge(
                        response.headers("WWW-Authenticate"), auth, method, uri.rawPath)
                    null
                } else {
                    val text = if (method == "GET" && status == 200) {
                        val bytes = response.body.byteStream().readAtMost(150_001)
                        check(bytes.size <= 150_000) { tr("rpc.r_torrent_remote.oversized_capability_resource",
                            "Oversized capability resource") }
                        bytes.toString(Charsets.UTF_8)
                    } else ""
                    status to text
                }
            }
            if (result != null) return result
        }
        return 401 to ""
    }

    /**
     * Remove one exact reviewed rTorrent transfer AND ask ruTorrent erasedata
     * for non-force asynchronous payload cleanup. Only the matching mounted
     * ruTorrent instance qualifies. An HTTP acknowledgement is not file proof.
     * Never repeat the mutation after a timeout or unexpected response.
     */
    suspend fun removeWithDataViaRuTorrent(
        hash: String, expectedName: String, expectedDirectory: String
    ): RemoteDeleteDataOutcome = removeWithDataViaRuTorrent(hash, expectedName, expectedDirectory) {}

    internal suspend fun removeWithDataViaRuTorrent(
        hash: String, expectedName: String, expectedDirectory: String,
        onStage: (RemoteRemovalStage) -> Unit
    ): RemoteDeleteDataOutcome =
        TransferActionLog.remote(actionEnvironment, hash, TransferActionKind.REMOVE_DATA, RemoteDeleteDataOutcome::recorded) {
            removeWithDataViaRuTorrentNow(hash, expectedName, expectedDirectory, onStage, it)
        }

    private suspend fun removeWithDataViaRuTorrentNow(hash: String, expectedName: String, expectedDirectory: String,
        onStage: (RemoteRemovalStage) -> Unit, recordWrite: () -> Unit): RemoteDeleteDataOutcome {
        onStage(RemoteRemovalStage.CAPABILITY)
        val capability = discoverDeleteDataCapability(force = true)
        onStage(RemoteRemovalStage.TARGET)
        fun refused(reason: RemoteDeleteRefusal) = RemoteDeleteDataOutcome.Refused(reason)
        fun readFailure(failure: Exception, fallback: RemoteDeleteRefusal) = refused(
            if (failure is RpcHttpStatusException && failure.status in setOf(401, 403, 407))
                RemoteDeleteRefusal.AUTHENTICATION else fallback)
        require(Regex("[0-9a-fA-F]{40}").matches(hash))
        val plugin = RuTorrentDeleteData.endpoint(endpoint)
            ?: return RemoteDeleteDataOutcome.Unsupported
        if (!capability.actionable) return refused(
            if (capability.state == RemoteCapabilityState.RESTRICTED) RemoteDeleteRefusal.CAPABILITY_RESTRICTED
            else RemoteDeleteRefusal.CAPABILITY_UNKNOWN)
        if (expectedName.isBlank() ||
            !RuTorrentDeleteData.safeDirectory(expectedDirectory))
            return refused(RemoteDeleteRefusal.INVALID_REVIEW)

        fun identityRows(rows: List<RemoteTransfer>) = rows.map {
            Triple(it.hash.uppercase(java.util.Locale.ROOT), it.name, it.directory)
        }.toSet()
        fun coversMain(main: List<RemoteTransfer>, all: List<RemoteTransfer>): Boolean {
            val byHash = all.associateBy { it.hash.uppercase(java.util.Locale.ROOT) }
            val selected = byHash[hash.uppercase(java.util.Locale.ROOT)]
            if (selected == null || selected.name != expectedName ||
                selected.directory != expectedDirectory)
                return false
            return main.all { row ->
                val sessionRow = byHash[row.hash.uppercase(java.util.Locale.ROOT)]
                sessionRow != null && sessionRow.name == row.name &&
                    sessionRow.directory == row.directory
            }
        }
        val inventory = try { listTransfers("main") }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.INVENTORY_UNAVAILABLE) }
        val current = inventory.filter { it.hash.equals(hash, true) }
        if (current.size != 1 || current.single().name != expectedName ||
            current.single().directory != expectedDirectory)
            return refused(RemoteDeleteRefusal.TARGET_CHANGED)

        onStage(RemoteRemovalStage.SESSION)
        val allSession = try { listCompleteSessionTransfers() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.INCOMPLETE_SESSION) }
        if (!coversMain(inventory, allSession)) return refused(RemoteDeleteRefusal.INCOMPLETE_SESSION)
        onStage(RemoteRemovalStage.FILES)
        val files = try { listFiles(hash) }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.FILES_UNAVAILABLE) }
        if (!RuTorrentDeleteData.safeFilePaths(files))
            return refused(RemoteDeleteRefusal.UNSAFE_FILES)

        fun full(dir: String, file: String) =
            (dir.trimEnd('/') + "/" + file).lowercase(java.util.Locale.ROOT)
        val selectedPaths = files.map { full(expectedDirectory, it.path) }.toSet()
        suspend fun noSharedSessionFiles(rows: List<RemoteTransfer>): Boolean {
            val overlapping = ArrayList<RemoteTransfer>()
            for (other in rows) {
                if (other.hash.equals(hash, true)) continue
                val selectedRoot = expectedDirectory.trimEnd('/')
                val otherRoot = other.directory.trimEnd('/').ifEmpty { "/" }
                // A relative, dot-segment or otherwise ambiguous directory
                // cannot prove non-overlap, even if its text looks disjoint.
                if (!RuTorrentDeleteData.safeDirectory(other.directory, allowRoot = true))
                    return false
                fun nested(path: String, ancestor: String) =
                    ancestor == "/" || path == ancestor || path.startsWith("$ancestor/")
                if (!nested(selectedRoot, otherRoot) &&
                    !nested(otherRoot, selectedRoot)) continue
                overlapping += other
            }
            for (page in overlapping.chunked(25)) {
                val paths = readDeletionFilePaths(page.map { it.hash })
                for ((other, filesForOther) in page.zip(paths)) {
                    if (!RuTorrentDeleteData.safeFilePaths(filesForOther) ||
                        filesForOther.any { full(other.directory, it.path) in selectedPaths }) return false
                }
            }
            return true
        }
        val unshared = try { noSharedSessionFiles(allSession) }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.FILES_UNAVAILABLE) }
        if (!unshared) return refused(RemoteDeleteRefusal.SHARED_FILES)

        // Recheck both the exact target and session membership immediately
        // before the one permitted erasedata POST. If another client adds,
        // removes, renames or moves a job during the preflight, refuse instead
        // of deleting files that a newly registered job may share.
        val fresh = try {
            sessionContainsExactHash(hash) &&
                lookupName(hash) == expectedName &&
                observedDirectory(hash) == expectedDirectory &&
                sessionContainsExactHash(hash)
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
          catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.TARGET_CHANGED) }
        if (!fresh) return refused(RemoteDeleteRefusal.TARGET_CHANGED)
        val latestSession = try { listCompleteSessionTransfers() }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.INCOMPLETE_SESSION) }
        if (identityRows(allSession) != identityRows(latestSession) ||
            !coversMain(inventory, latestSession))
            return refused(RemoteDeleteRefusal.SESSION_CHANGED)
        val stillUnshared = try { noSharedSessionFiles(latestSession) }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.FILES_UNAVAILABLE) }
        if (!stillUnshared) return refused(RemoteDeleteRefusal.SHARED_FILES)
        val latestFiles = try { listFiles(hash) }
        catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.SESSION_CHANGED) }
        if (latestFiles != files) return refused(RemoteDeleteRefusal.SESSION_CHANGED)

        if (capability.adapter == RemoteDeleteAdapter.REGISTERED_ERASE_HOOKS) {
            val mapped = try {
                extractRows(call("f.multicall", listOf(hash, "", "f.path=", "f.frozen_path="))).map { raw ->
                    val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.invalid_frozen_file_mapping", "Invalid frozen file mapping"))
                    require(row.size == 2)
                    val path = row[0] as? String ?: error(tr("common.invalid_file_path", "Invalid file path"))
                    val frozen = row[1] as? String ?: error(tr("rpc.r_torrent_remote.invalid_frozen_path", "Invalid frozen path"))
                    path to frozen
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
              catch (failure: Exception) { return readFailure(failure, RemoteDeleteRefusal.FILES_UNAVAILABLE) }
            if (mapped.map { it.first } != files.map { it.path } || mapped.any { (path, frozen) ->
                    frozen.isNotEmpty() && frozen != expectedDirectory.trimEnd('/') + "/" + path })
                return refused(RemoteDeleteRefusal.UNSAFE_FILES)
        }
        onStage(RemoteRemovalStage.AUTHORIZATION)
        val accepted = try {
            if (capability.adapter == RemoteDeleteAdapter.REGISTERED_ERASE_HOOKS) {
                // Revalidate existing hooks immediately before the single batch.
                if (!RuTorrentDeleteData.registeredLegacyHooks(
                        call("method.get", listOf("", "event.download.erased")), auth.username))
                    return refused(RemoteDeleteRefusal.CAPABILITY_UNKNOWN)
                val commands = listOf(
                    mapOf("methodName" to "d.custom5.set", "params" to listOf(hash, "1")),
                    mapOf("methodName" to "d.delete_tied", "params" to listOf(hash)),
                    mapOf("methodName" to "d.erase", "params" to listOf(hash)))
                RuTorrentDeleteData.acceptedLegacyResponse(call("system.multicall", listOf(commands)) {
                    onStage(RemoteRemovalStage.SUBMITTING)
                    recordWrite()
                })
            } else {
                // Negotiate on this exact resource before the one write.
                val authorization = RTorrentWriteAuthorization.auxiliary(plugin, auth, plugin.rawPath)
                val bytes = "mode=removewithdata&hash=$hash&v=1".toByteArray(Charsets.US_ASCII)
                ClientRpcHttp.exchange(plugin, auth.username, "POST", bytes,
                    "application/x-www-form-urlencoded".toMediaType(),
                    mapOf("Accept" to "application/json", "Authorization" to authorization),
                    readTimeoutMs = 20_000, beforeDispatch = {
                        onStage(RemoteRemovalStage.SUBMITTING)
                        recordWrite()
                    }) { response ->
                    when (val status = response.code) {
                        401, 403, 407, 404, 405 -> throw RpcHttpStatusException(status)
                        !in 200..299 -> return@exchange false
                    }
                    val body = response.body ?: return@exchange false
                    if (body.contentLength() > 16_384L) return@exchange false
                    val received = body.byteStream().readAtMost(16_385)
                    received.size <= 16_384 && RuTorrentDeleteData.acceptedResponse(received.toString(Charsets.UTF_8))
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (failure: RpcHttpStatusException) {
            return refused(if (failure.status in setOf(401, 403, 407))
                RemoteDeleteRefusal.AUTHENTICATION else if (failure.status == 405)
                RemoteDeleteRefusal.PLUGIN_METHOD_REFUSED else RemoteDeleteRefusal.PLUGIN_UNAVAILABLE)
        } catch (_: Exception) { return RemoteDeleteDataOutcome.Uncertain(hash) }
        onStage(RemoteRemovalStage.VERIFYING)
        if (accepted) deletionCapability = capability.copy(authorization = RemoteCapabilityState.SUPPORTED)
        // A valid plugin response means it staged cleanup; its collector may
        // take a while and may refuse unsafe targets. No false "files deleted".
        return try {
            val absent = confirmedAbsentExactHash(hash)
            if (accepted) RemoteDeleteDataOutcome.QueuedForCleanup(hash, absent)
            else if (absent) RemoteDeleteDataOutcome.Partial(hash)
            else RemoteDeleteDataOutcome.Uncertain(hash)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) { RemoteDeleteDataOutcome.Uncertain(hash) }
    }

    /**
     * A new user action after an unsuccessful/uncertain session removal, never
     * an automatic command replay. Check the exact session, not the main view:
     * another client may have removed, replaced, renamed or moved the job.
     *
     * Missing/invalid RPC responses remain unavailable. Even a matching read
     * is not removal authority: eraseFromSession repeats its full fresh
     * main-view, exact-name and exact-directory preflight before writing.
     */
    suspend fun recheckSessionErase(
        hash: String, expectedName: String, expectedDirectory: String
    ): SessionEraseRecheck {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_torrent_identity", "Invalid torrent identity") }
        require(expectedName.isNotBlank() && expectedDirectory.isNotBlank() && expectedDirectory.length <= 4096) {
            tr("rpc.r_torrent_remote.invalid_reviewed_transfer_identity", "Invalid reviewed transfer identity")
        }
        // A magnet's metadata-only session can briefly disappear while
        // rTorrent replaces it. One unknown-hash reply is not proof that a
        // prior Remove completed. Confirm absence with a fresh exact read;
        // never use this observation to replay an uncertain mutation.
        suspend fun independentlyConfirmAbsence(): SessionEraseRecheck {
            kotlinx.coroutines.delay(350L)
            return if (sessionContainsExactHash(hash)) SessionEraseRecheck.Unavailable
                else SessionEraseRecheck.Absent
        }
        return try {
            if (!sessionContainsExactHash(hash)) return independentlyConfirmAbsence()
            val currentName = lookupName(hash)
            if (currentName == null) {
                // The job disappeared between d.hash and d.name. A different
                // client may already have re-added the same hash: observe
                // again before calling the old review absent. A fresh positive
                // identity is uncertain, never proof that the old one is gone.
                return if (sessionContainsExactHash(hash)) SessionEraseRecheck.Unavailable
                else independentlyConfirmAbsence()
            }
            val directoryMatches = sessionDirectoryMatches(hash, expectedDirectory)
            if (!sessionContainsExactHash(hash)) return independentlyConfirmAbsence()
            if (currentName == expectedName && directoryMatches)
                SessionEraseRecheck.PresentMatching
            else SessionEraseRecheck.Changed
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            SessionEraseRecheck.Unavailable
        }
    }

    /**
     * An exact-hash miss can be transient during magnet metadata promotion.
     * Two independently acquired misses are the minimum evidence for an
     * AlreadyAbsent or VerifiedRemoved result. A reappearance is inconclusive
     * and must never trigger another d.erase.
     */
    internal suspend fun confirmedAbsentExactHash(hash: String): Boolean {
        if (sessionContainsExactHash(hash)) return false
        kotlinx.coroutines.delay(350L)
        return !sessionContainsExactHash(hash)
    }

    /** Read-only session identity independent of any visible rTorrent view. */
    private suspend fun sessionContainsExactHash(hash: String): Boolean = try {
        val returned = call("d.hash", listOf(hash)) as? String
        check(returned?.equals(hash, ignoreCase = true) == true) {
            tr("rpc.r_torrent_remote.unexpected_rtorrent_exact_hash_identity_reply", "Unexpected rTorrent exact-hash identity reply")
        }
        true
    } catch (fault: RpcFault) {
        // Only rTorrent's "unknown info-hash" reply (legacy -501 or modern -500)
        // proves absence; other faults must never authorize mutation.
        if (fault.isUnknownInfoHash()) false else throw fault
    }

    /** Bounded read-only batches avoid two sequential HTTP calls per overlapping job. */
    private suspend fun readDeletionFilePaths(hashes: List<String>): List<List<RemoteFile>> {
        if (hashes.size == 1) return listOf(listFiles(hashes.single()))
        require(hashes.size in 1..25 && hashes.all { identityPattern.matches(it) })
        val calls = hashes.flatMap { hash -> listOf(
            mapOf("methodName" to "d.hash", "params" to listOf(hash)),
            mapOf("methodName" to "f.multicall", "params" to listOf(hash, "", "f.path=")),
            mapOf("methodName" to "d.hash", "params" to listOf(hash))) }
        val results = extractRows(call("system.multicall", listOf(calls)))
        require(results.size == calls.size) { tr("rpc.r_torrent_remote.incomplete_file_inventory", "Incomplete file inventory") }
        fun unwrap(value: Any?): Any? {
            val result = value as? List<*> ?: error(tr("rpc.r_torrent_remote.file_inventory_fault", "File inventory fault"))
            require(result.size == 1) { tr("rpc.r_torrent_remote.invalid_file_inventory_result", "Invalid file inventory result") }
            return result.single()
        }
        return hashes.mapIndexed { index, hash ->
            check((unwrap(results[index * 3]) as? String)?.equals(hash, true) == true &&
                (unwrap(results[index * 3 + 2]) as? String)?.equals(hash, true) == true) {
                tr("rpc.r_torrent_remote.file_inventory_identity_changed", "File inventory identity changed")
            }
            val rows = extractRows(unwrap(results[index * 3 + 1]))
            require(rows.size in 1..12_000) { tr("rpc.r_torrent_remote.invalid_file_count", "Invalid file count") }
            rows.map { row ->
                val columns = row as? List<*> ?: error(tr("common.invalid_file_path", "Invalid file path"))
                require(columns.size == 1)
                RemoteFile(columns.single() as? String ?: error(tr("common.invalid_file_path", "Invalid file path")), 0, 0)
            }
        }
    }

    /** A per-torrent read-only file inspector; never changes file priorities. */
    suspend fun listFiles(hash: String): List<RemoteFile> = listFiles(hash, expectedCount = null)

    private suspend fun listFiles(hash: String, expectedCount: Int?): List<RemoteFile> {
        require(Regex("[0-9a-fA-F]{40}([0-9a-fA-F]{24})?").matches(hash)) {
            tr("rpc.r_torrent_remote.invalid_info_hash", "Invalid info hash")
        }
        val response = call("f.multicall", listOf(hash, "", "f.path=", "f.size_bytes=", "f.priority="))
        val rows = extractRows(response)
        require(rows.size <= 12000) { tr("rpc.r_torrent_remote.too_many_files_in_torrent", "Too many files in torrent") }
        if (expectedCount != null && rows.size != expectedCount)
            throw IOException(tr("rpc.r_torrent_remote.rtorrent_file_roster_did_not_match_the",
                "rTorrent file roster did not match the reported file count"))
        return rows.map { item ->
            val columns = item as? List<*> ?: error(tr("rpc.r_torrent_remote.invalid_remote_file", "Invalid remote file"))
            require(columns.size == 3) { tr("rpc.r_torrent_remote.invalid_remote_file_fields", "Invalid remote file fields") }
            val path = columns[0] as? String ?: error(tr("rpc.r_torrent_remote.missing_file_path", "Missing file path"))
            require(path.isNotBlank() && path.length <= 4096) { tr("rpc.r_torrent_remote.invalid_remote_file_path",
                "Invalid remote file path") }
            val priority = number(columns[2])
            require(priority in 0L..2L) { tr("rpc.r_torrent_remote.invalid_remote_file_priority", "Invalid remote file priority") }
            RemoteFile(
                path = path,
                sizeBytes = nonNegativeNumber(columns[1], tr("rpc.r_torrent_remote.file_size", "file size")),
                priority = priority.toInt()
            )
        }
    }

    /** Check the exact job and file count before and after an explicit search read. */
    internal suspend fun readSearchFiles(hash: String, maxFiles: Int): List<RemoteFile> {
        require(maxFiles in 1..12000)
        val count = searchFileCount(hash)
        if (count > maxFiles) throw FileSearchLimitReached()
        if (count == 0L) return emptyList()
        val files = try {
            listFiles(hash, expectedCount = count.toInt())
        } catch (_: RpcReplyTooLarge) {
            throw FileSearchLimitReached()
        }
        if (searchFileCount(hash) != count) throw IOException(tr("rpc.r_torrent_remote.rtorrent_file_count_changed_during_search",
            "rTorrent file count changed during search"))
        return files
    }

    private suspend fun searchFileCount(hash: String): Long {
        val (reportedHash, reportedCount) = pagedRows(listOf(hash), listOf("d.hash", "d.size_files")).single()
        if (!(reportedHash as? String).equals(hash, ignoreCase = true))
            throw IOException(tr("rpc.r_torrent_remote.rtorrent_transfer_identity_changed_during_file_search",
                "rTorrent transfer identity changed during file search"))
        return (reportedCount as? Long)?.takeIf { it >= 0L }
            ?: throw IOException(tr("rpc.r_torrent_remote.invalid_rtorrent_file_count", "Invalid rTorrent file count"))
    }

    /** Snapshot capture may attribute priorities only to an independently observed exact hash. */
    internal suspend fun readSnapshotFiles(hash: String): List<RemoteFile> {
        require(Regex("[0-9a-f]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun checkIdentity() {
            check((call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed", "rTorrent transfer identity not confirmed")
            }
        }
        checkIdentity()
        val files = listFiles(hash)
        checkIdentity()
        return files
    }

    /** One file with rTorrent's own hash-verified chunk counts. */
    data class FileCompletion(
        val path: String, val sizeBytes: Long, val priority: Int,
        val completedChunks: Long, val sizeChunks: Long
    ) {
        /** Every chunk touching this file has passed rTorrent's hash check. */
        val verifiedComplete: Boolean get() = sizeChunks > 0 && completedChunks >= sizeChunks
    }

    /**
     * Read-only, identity-guarded per-file completion for Finish in Order.
     * Completion comes from the torrent's hash-verified chunk bitfield over
     * each file's half-open chunk range [f.range_first, f.range_second).
     * rTorrent 0.9.8's f.completed_chunks over-counts at file boundaries
     * (seen on the disposable rig), so it is not used.
     */
    suspend fun readFileCompletion(hash: String): List<FileCompletion> {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            check((call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed", "rTorrent transfer identity not confirmed")
            }
        }
        guardIdentity()
        val totalChunks = number(call("d.size_chunks", listOf(hash)))
        require(totalChunks in 0L..10_000_000L) { tr("common.invalid_chunk_count", "Invalid chunk count") }
        val bitfield = (call("d.bitfield", listOf(hash)) as? String).orEmpty().trim()
        require(bitfield.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' } &&
            bitfield.length.toLong() * 4 >= totalChunks) { tr("rpc.r_torrent_remote.invalid_chunk_bitfield", "Invalid chunk bitfield") }
        // Index each nibble once: a malicious/malformed overlapping file
        // inventory must not turn a bounded bitfield read into billions of
        // per-file piece checks. All ranges are still verified individually.
        val checkedPieces = RemoteVerifiedChunkIndex(bitfield, totalChunks)
        val rows = extractRows(call("f.multicall", listOf(hash, "", "f.path=", "f.size_bytes=",
            "f.priority=", "f.range_first=", "f.range_second=")))
        require(rows.size <= 12000) { tr("rpc.r_torrent_remote.too_many_files_in_torrent", "Too many files in torrent") }
        val files = rows.map { item ->
            val c = item as? List<*> ?: error(tr("rpc.r_torrent_remote.invalid_remote_file", "Invalid remote file"))
            require(c.size == 5) { tr("rpc.r_torrent_remote.invalid_remote_file_fields", "Invalid remote file fields") }
            val first = number(c[3])
            val second = number(c[4])
            require(first in 0..totalChunks && second in first..totalChunks) { tr("common.invalid_file_chunk_range",
                "Invalid file chunk range") }
            val path = c[0] as? String ?: error(tr("rpc.r_torrent_remote.missing_file_path", "Missing file path"))
            require(path.isNotBlank() && path.length <= 4096) { tr("rpc.r_torrent_remote.invalid_remote_file_path",
                "Invalid remote file path") }
            val priority = number(c[2])
            require(priority in 0L..2L) { tr("rpc.r_torrent_remote.invalid_remote_file_priority", "Invalid remote file priority") }
            FileCompletion(path, nonNegativeNumber(c[1], tr("rpc.r_torrent_remote.file_size", "file size")), priority.toInt(),
                completedChunks = checkedPieces.completedIn(first, second),
                sizeChunks = second - first)
        }
        guardIdentity()
        return files
    }

    /** This registration's own peer exchange switch, in any run state. Null when it is not this exact job. */
    internal suspend fun peerExchange(job: RemoteTransfer): RTorrentPeerExchange? {
        if (!Regex("[0-9a-fA-F]{40}").matches(job.hash)) return null
        val row = pagedRows(listOf(job.hash), listOf("d.hash", "d.name", "d.directory", "d.size_bytes", "d.is_meta",
            "d.load_date", "d.is_private", "d.peer_exchange")).single()
        if (!(row[0] as? String).equals(job.hash, ignoreCase = true) ||
            row.subList(1, 5) != listOf(job.name, job.directory, job.sizeBytes, 0L)) return null
        fun flag(at: Int) = when (row[at]) { 0L -> false; 1L -> true; else -> null }
        return RTorrentPeerExchange(flag(7) ?: return null, flag(6) ?: return null, job.name, job.directory,
            (row[5] as? Long)?.takeIf { it > 0 } ?: return null)
    }

    /** Where this registration looks for its files, whatever that is now. Null when it is not this exact job or it is being checked. */
    internal suspend fun transferFolder(job: RemoteTransfer): RTorrentFolder? {
        if (!Regex("[0-9a-fA-F]{40}").matches(job.hash) || !RTorrentFolder.plain(job.name)) return null
        val row = pagedRows(listOf(job.hash), listOf("d.hash", "d.name", "d.size_bytes", "d.is_meta", "d.hashing", "d.directory",
            "d.load_date", "d.state", "d.is_active", "d.is_multi_file")).single()
        if (!(row[0] as? String).equals(job.hash, ignoreCase = true) ||
            row.subList(1, 5) != listOf(job.name, job.sizeBytes, 0L, 0L)) return null
        fun flag(value: Any?) = (value as? Long)?.takeIf { it in 0L..1L }?.let { it == 1L }
        return RTorrentFolder((row[5] as? String)?.takeIf { it.startsWith("/") } ?: return null,
            stopped = !(flag(row[7]) ?: return null) && !(flag(row[8]) ?: return null), multiFile = flag(row[9]) ?: return null,
            job.name, job.sizeBytes, (row[6] as? Long)?.takeIf { it > 0 } ?: return null)
    }

    /** This registration's priority among the client's transfers, in any run state. Null when it is not this exact job. */
    internal suspend fun transferPriority(job: RemoteTransfer): RTorrentTransferPriority? {
        if (!Regex("[0-9a-fA-F]{40}").matches(job.hash)) return null
        val row = pagedRows(listOf(job.hash), listOf("d.hash", "d.name", "d.directory", "d.size_bytes", "d.is_meta",
            "d.load_date", "d.priority")).single()
        if (!(row[0] as? String).equals(job.hash, ignoreCase = true) ||
            row.subList(1, 5) != listOf(job.name, job.directory, job.sizeBytes, 0L)) return null
        val level = (row[6] as? Long)?.takeIf { it in 0L..3L } ?: return null
        return RTorrentTransferPriority(RTorrentTransferPriority.Level.entries[level.toInt()], job.name, job.directory,
            (row[5] as? Long)?.takeIf { it > 0 } ?: return null)
    }

    internal suspend fun transferLimits(job: RemoteTransfer): RTorrentTransferLimits? {
        if (job.started || job.metadataPending == true || !Regex("[0-9a-fA-F]{40}").matches(job.hash) ||
            !job.directory.startsWith("/") || job.name.isBlank() || job.completedBytes !in 0L until job.sizeBytes) return null
        val build = version()
        if (build !in setOf("0.9.8", "0.16.17")) return null
        val fields = listOf("d.hash", "d.name", "d.directory", "d.size_bytes", "d.completed_bytes",
            "d.state", "d.is_active", "d.is_open", "d.is_hash_checked", "d.hashing", "d.is_meta",
            "d.complete", "d.hashing_failed", "d.load_date")
        val keys = RTorrentTransferField.entries
        val row = pagedRows(listOf(job.hash), fields + keys.map { it.method }).single()
        if (!(row[0] as? String).equals(job.hash, ignoreCase = true) ||
            row.subList(1, 5) != listOf(job.name, job.directory, job.sizeBytes, job.completedBytes) ||
            row.subList(5, 7) != listOf(0L, 0L) || row.subList(9, 13) != listOf(0L, 0L, 0L, 0L)) return null
        // Chunks Stop closes the registration. Completed bytes then become a rounded
        // inventory witness only. Bind this state separately, never infer a piece map.
        val open = when (row.subList(7, 9)) {
            listOf(1L, 1L) -> true
            listOf(0L, 0L) -> false
            else -> return null
        }
        val loaded = (row[13] as? Long)?.takeIf { it > 0 } ?: return null
        val values = keys.associateWith { row[fields.size + it.ordinal] as? Long ?: return null }
        return RTorrentTransferLimits(this, job, build, loaded, open, values).takeIf { it.valid() && version() == build }
    }

    /** Observe a checked v1 registration without starting a check or changing its run state. */
    internal suspend fun readPieceMap(hash: String, active: Boolean = false): ReportedPieceMap? {
        if (!Regex("[0-9a-fA-F]{40}").matches(hash)) return null
        val build = version()
        if (build !in RTorrentPieceStates.versions) return null
        val fields = listOf("d.hash", "d.state", "d.is_active", "d.is_open", "d.is_hash_checked", "d.hashing",
            "d.is_meta", "d.directory", "d.size_chunks", "d.completed_chunks") +
            if (active) listOf("d.load_date") else emptyList()
        val before = pagedRows(listOf(hash), fields).single()
        val running = if (active) 1L else 0L
        if (!(before[0] as? String).equals(hash, ignoreCase = true) ||
            before.subList(1, 7) != listOf(running, running, 1L, 1L, 0L, 0L)) return null
        if (active && (before[10] as? Long ?: 0L) <= 0L) return null
        val place = before[7] as? String ?: return null
        if (!place.startsWith("/") || place.length > 4096) return null
        val count = (before[8] as? Long)?.takeIf { it in 1L..ReportedPieceMap.MAX_PIECES.toLong() } ?: return null
        val completed = (before[9] as? Long)?.takeIf { it in 0L..count } ?: return null
        val bitmap = call("d.bitfield", listOf(hash)) as? String ?: return null
        val result = RTorrentPieceStates.map(count.toInt(), completed.toInt(), bitmap) ?: return null
        val after = pagedRows(listOf(hash), fields + "d.bitfield").single()
        return result.takeIf { after == before + bitmap && version() == build }
    }

    /**
     * Change exactly one file's download priority after independently reading
     * and checking its index, path, byte length and expected old priority.
     *
     * rTorrent 0.9.x uses f.priority.set(hash:fINDEX, priority), followed
     * by d.update_priorities(hash). The second RPC is a distinct engine write;
     * if either acknowledgement is lost, do not replay either one.
     *
     * 0 = skip, 1 = normal, 2 = high. Skipped files can still contain
     * overlapping pieces; this does not erase physical payload bytes.
     */
    suspend fun setFilePriority(
        hash: String,
        fileIndex: Int,
        expectedPath: String,
        expectedSizeBytes: Long,
        expectedPriority: Int,
        desiredPriority: Int
    ): FilePriorityOutcome =
        setFilePriorityChecked(hash, fileIndex, expectedPath, expectedSizeBytes, expectedPriority, desiredPriority) { true }

    internal suspend fun setFilePriorityChecked(
        hash: String,
        fileIndex: Int,
        expectedPath: String,
        expectedSizeBytes: Long,
        expectedPriority: Int,
        desiredPriority: Int,
        layoutValid: (List<RemoteFile>) -> Boolean
    ): FilePriorityOutcome =
        TransferActionLog.remote(actionEnvironment, hash, TransferActionKind.FILE_PRIORITY, FilePriorityOutcome::recorded) {
            setFilePriorityCheckedNow(hash, fileIndex, expectedPath, expectedSizeBytes, expectedPriority, desiredPriority, layoutValid, it)
        }

    private suspend fun setFilePriorityCheckedNow(hash: String,
        fileIndex: Int,
        expectedPath: String,
        expectedSizeBytes: Long,
        expectedPriority: Int,
        desiredPriority: Int,
        layoutValid: (List<RemoteFile>) -> Boolean, recordWrite: () -> Unit): FilePriorityOutcome {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        require(fileIndex in 0..11999) { tr("rpc.r_torrent_remote.invalid_file_index", "Invalid file index") }
        require(expectedPath.isNotBlank() && expectedPath.length <= 4096 &&
            expectedPath.none { it.code < 32 }) { tr("rpc.r_torrent_remote.invalid_expected_file_path", "Invalid expected file path") }
        require(expectedSizeBytes >= 0) { tr("rpc.r_torrent_remote.invalid_file_byte_size", "Invalid file byte size") }
        require(expectedPriority in 0..2 && desiredPriority in 0..2) {
            tr("rpc.r_torrent_remote.file_priorities_must_be_0_1_or", "File priorities must be 0, 1, or 2")
        }

        val before = listFiles(hash)
        require(fileIndex < before.size && layoutValid(before)) { tr("rpc.r_torrent_remote.file_index_no_longer_exists_refresh",
            "File index no longer exists; refresh") }
        val original = before[fileIndex]
        require(original.path == expectedPath &&
            original.sizeBytes == expectedSizeBytes &&
            original.priority == expectedPriority) {
            tr("rpc.r_torrent_remote.file_identity_size_or_priority_changed_refresh",
                "File identity, size or priority changed; refresh before editing")
        }
        if (expectedPriority == desiredPriority) {
            return FilePriorityOutcome.Unchanged(hash, fileIndex, desiredPriority)
        }
        // A correctly shaped file row can outlive its original session.
        // Verify this exact hash on this exact endpoint immediately before
        // the first write. Any refusal here is known-before-mutation.
        check((call("d.hash", listOf(hash)) as? String)
            ?.equals(hash, ignoreCase = true) == true) {
            tr("rpc.r_torrent_remote.selected_rtorrent_session_changed_refresh_files_before",
                "Selected rTorrent session changed; refresh files before editing")
        }
        // The selected index and expected priority can change while another
        // client is editing this same job. A matching infohash alone does not
        // prove that :fINDEX still denotes the reviewed file or old priority.
        // Re-read the file layout and bracket it with a fresh exact-hash
        // witness immediately before the first write.
        val currentFiles = listFiles(hash)
        check(currentFiles.size == before.size && layoutValid(currentFiles) &&
            currentFiles.getOrNull(fileIndex)?.let {
                it.path == expectedPath && it.sizeBytes == expectedSizeBytes &&
                    it.priority == expectedPriority
            } == true) {
            tr("rpc.r_torrent_remote.file_index_size_or_priority_changed_refresh",
                "File index, size or priority changed; refresh before editing")
        }
        check((call("d.hash", listOf(hash)) as? String)
            ?.equals(hash, ignoreCase = true) == true) {
            tr("rpc.r_torrent_remote.selected_rtorrent_session_changed_during_file_review",
                "Selected rTorrent session changed during file review")
        }
        try {
            recordWrite()
            call("f.priority.set", listOf(hash + ":f" + fileIndex, desiredPriority))
            call("d.update_priorities", listOf(hash))
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Either priority write may have applied before a malformed
            // acknowledgement. Do not repeat either command automatically.
            return FilePriorityOutcome.Uncertain(hash, fileIndex)
        }

        return try {
            val after = listFiles(hash)
            // A post-write file row is not sufficient if the session moved,
            // vanished or the gateway returned a different exact hash.
            // The prior writes may already have applied: never replay them.
            val stillExact = try {
                (call("d.hash", listOf(hash)) as? String)
                    ?.equals(hash, ignoreCase = true) == true
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) { false }
            if (!stillExact || !layoutValid(after)) {
                FilePriorityOutcome.Uncertain(hash, fileIndex)
            } else {
                val observed = after.getOrNull(fileIndex)
                if (observed != null &&
                    observed.path == expectedPath &&
                    observed.sizeBytes == expectedSizeBytes &&
                    observed.priority == desiredPriority) {
                    FilePriorityOutcome.Verified(hash, fileIndex, desiredPriority)
                } else {
                    FilePriorityOutcome.PendingVerification(hash, fileIndex)
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: RpcFault) {
            FilePriorityOutcome.PendingVerification(hash, fileIndex)
        } catch (_: Exception) {
            // A malformed post-write file snapshot cannot establish success.
            FilePriorityOutcome.Uncertain(hash, fileIndex)
        }
    }

    /**
     * Request rTorrent's one built-in d.check_hash pass for the exactly
     * reviewed session job. This may briefly pause a running torrent; it
     * never selects another server, modifies paths or removes files.
     *
     * The caller must obtain explicit user consent for Recheck and hold its
     * own uncertainty latch. An accepted RPC is NOT proof that the check
     * completed or that any piece passed its hash. No retry on missing ACK.
     */
    /**
     * One strictly read-only status reconciliation after a queued or uncertain
     * Recheck. A finished-fast hash pass and a never-scheduled hash pass both
     * report NotChecking; neither licenses a new write without fresh review.
     */
    suspend fun observeHashRecheck(
        hash: String, expectedName: String, expectedDirectory: String
    ): RemoteHashRecheckObservation {
        require(Regex("[0-9a-fA-F]{40}").matches(hash) &&
            expectedName.isNotBlank() && expectedName.length <= 2048 &&
            expectedDirectory.startsWith("/") && expectedDirectory.length <= 4096) {
            tr("rpc.r_torrent_remote.invalid_exact_recheck_observation_target", "Invalid exact Recheck observation target")
        }
        return try {
            val first = call("d.hash", listOf(hash)) as? String
                ?: return RemoteHashRecheckObservation.Unavailable
            if (!first.equals(hash, ignoreCase = true))
                return RemoteHashRecheckObservation.Changed
            val name = call("d.name", listOf(hash)) as? String
                ?: return RemoteHashRecheckObservation.Unavailable
            val directory = observedDirectory(hash)
                ?: return RemoteHashRecheckObservation.Unavailable
            if (name != expectedName || directory != expectedDirectory)
                return RemoteHashRecheckObservation.Changed
            val checking = call("d.is_hash_checking", listOf(hash)) as? Long
                ?: return RemoteHashRecheckObservation.Unavailable
            if (checking !in 0L..1L) return RemoteHashRecheckObservation.Unavailable
            val phase = call("d.hashing", listOf(hash)) as? Long
                ?: return RemoteHashRecheckObservation.Unavailable
            if (phase !in 0L..3L) return RemoteHashRecheckObservation.Unavailable
            if (call("d.name", listOf(hash)) != expectedName ||
                observedDirectory(hash) != expectedDirectory)
                return RemoteHashRecheckObservation.Changed
            val last = call("d.hash", listOf(hash)) as? String
                ?: return RemoteHashRecheckObservation.Unavailable
            if (!last.equals(hash, ignoreCase = true))
                RemoteHashRecheckObservation.Changed
            else if (checking == 1L) RemoteHashRecheckObservation.Checking
            else if (phase > 0L) RemoteHashRecheckObservation.Queued
            else RemoteHashRecheckObservation.NotChecking
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (failure: RpcHttpStatusException) {
            if (failure.status in setOf(401, 403, 407)) RemoteHashRecheckObservation.AuthenticationRequired
            else RemoteHashRecheckObservation.Unavailable
        } catch (_: Exception) {
            RemoteHashRecheckObservation.Unavailable
        }
    }

    suspend fun requestHashRecheck(
        hash: String, expectedName: String, expectedDirectory: String
    ): RemoteHashRecheckOutcome =
        TransferActionLog.remote(actionEnvironment, hash, TransferActionKind.RECHECK, RemoteHashRecheckOutcome::recorded) {
            requestHashRecheckNow(hash, expectedName, expectedDirectory, it)
        }

    private suspend fun requestHashRecheckNow(
        hash: String, expectedName: String, expectedDirectory: String, recordWrite: () -> Unit
    ): RemoteHashRecheckOutcome {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) {
            tr("rpc.r_torrent_remote.only_exact_40_character_torrent_hashes_can_2",
                "Only exact 40-character torrent hashes can be rechecked")
        }
        require(expectedName.isNotBlank() && expectedName.length <= 2048 &&
            expectedDirectory.startsWith("/") && expectedDirectory.length <= 4096) {
            tr("rpc.r_torrent_remote.a_fresh_exact_torrent_name_and_absolute",
                "A fresh exact torrent name and absolute directory are required")
        }
        suspend fun currentIdentity() {
            check((call("d.hash", listOf(hash)) as? String)
                ?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.selected_rtorrent_session_changed_refresh_before_recheck",
                    "Selected rTorrent session changed; refresh before Recheck")
            }
            check(call("d.name", listOf(hash)) == expectedName &&
                observedDirectory(hash) == expectedDirectory) {
                tr("rpc.r_torrent_remote.torrent_name_or_location_changed_review_recheck",
                    "Torrent name or location changed; review Recheck again")
            }
        }
        fun exactFlag(raw: Any?): Boolean {
            require(raw is Long && raw in 0L..1L) {
                tr("rpc.r_torrent_remote.invalid_rtorrent_hashing_flag", "Invalid rTorrent hashing flag")
            }
            return raw == 1L
        }

        // Every refusal through here is before any mutation; a mere main
        // view row or matching infohash on a different account is inadequate.
        currentIdentity()
        val alreadyChecking = exactFlag(call("d.is_hash_checking", listOf(hash)))
        val phase = call("d.hashing", listOf(hash))
        require(phase is Long && phase in 0L..3L) { tr("rpc.r_torrent_remote.invalid_rtorrent_hashing_phase",
            "Invalid rTorrent hashing phase") }
        // The hash can remain unchanged while another client renames or moves
        // its session. Recheck the entire reviewed identity AFTER the flag
        // read, immediately before the only permitted scheduling write.
        // Any contradiction here is known-before-mutation, never retryable.
        currentIdentity()
        if (alreadyChecking) return RemoteHashRecheckOutcome.AlreadyChecking(hash)
        if (phase > 0L) return RemoteHashRecheckOutcome.AlreadyQueued(hash)

        try {
            // Never retry this non-idempotent scheduling command. Even an
            // XML-RPC fault or malformed ACK might arrive after scheduling.
            recordWrite()
            val acknowledgement = call("d.check_hash", listOf(hash))
            if (acknowledgement != 0L) return RemoteHashRecheckOutcome.Uncertain(hash)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return RemoteHashRecheckOutcome.Uncertain(hash)
        }
        return when (observeHashRecheck(hash, expectedName, expectedDirectory)) {
            RemoteHashRecheckObservation.Checking -> RemoteHashRecheckOutcome.HashingObserved(hash)
            RemoteHashRecheckObservation.NotChecking ->
                RemoteHashRecheckOutcome.SubmittedUnobserved(hash)
            RemoteHashRecheckObservation.Queued -> RemoteHashRecheckOutcome.SubmittedUnobserved(hash)
            RemoteHashRecheckObservation.Changed, RemoteHashRecheckObservation.Unavailable,
            RemoteHashRecheckObservation.AuthenticationRequired ->
                RemoteHashRecheckOutcome.Uncertain(hash)
        }
    }

    /**
     * Explicit hash-targeted lifecycle mutation. No retries: on transport loss
     * a command may already have applied, so the caller must refresh state.
     * Does not remove torrents, erase data or change any filesystem path.
     */
    suspend fun setStarted(hash: String, desiredStarted: Boolean): LifecycleOutcome =
        TransferActionLog.remote(actionEnvironment, hash, if (desiredStarted) TransferActionKind.START else TransferActionKind.STOP, LifecycleOutcome::recorded) {
            setStartedNow(hash, desiredStarted, it)
        }

    private suspend fun setStartedNow(
        hash: String, desiredStarted: Boolean, recordWrite: () -> Unit
    ): LifecycleOutcome {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun requireExactSessionHash() {
            // The UI-selected hash is not proof that the connected account
            // still owns that session. A stale, missing or contradictory
            // exact-hash getter must refuse BEFORE d.open/d.stop can run.
            // A failed initial read sends no mutation and is not an
            // ambiguous write eligible for retry.
            check((call("d.hash", listOf(hash)) as? String)
                ?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.selected_rtorrent_infohash_could_not_be_verified",
                    "Selected rTorrent infohash could not be verified; refresh this account")
            }
        }
        fun lifecycleFlag(value: Any?): Boolean {
            // XML-RPC int/i4/i8 all decode to Long. Engine flags must be
            // exactly 0 or 1: Number.toLong() would turn NaN/0.5 into stopped
            // and 1.9 into started, fabricating a verified postcondition.
            require(value is Long && value in 0L..1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_lifecycle_flag",
                "Invalid rTorrent lifecycle flag") }
            return value == 1L
        }
        // Do not allow an obsolete list selection to issue even the first
        // non-idempotent RPC against an unknown/replaced job.
        requireExactSessionHash()
        try {
            // Mirror ruTorrent's proven lifecycle commands. d.start alone
            // can leave state=1 yet paused/inactive; the server UI sends
            // d.open, d.start, d.resume to actually begin traffic.
            // Stop likewise closes after stopping. Every step targets
            // the exact hash; a lost ACK aborts without any retries.
            val commands = if (desiredStarted) listOf("d.open", "d.start", "d.resume")
                else listOf("d.stop", "d.close")
            recordWrite()
            for (method in commands) call(method, listOf(hash))
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A lost, faulting or malformed reply may follow an applied write.
            // A previous step may also have applied before this one failed.
            // No exception here proves rollback or authorizes a retry.
            return LifecycleOutcome.Uncertain(desiredStarted)
        }
        return try {
            val observed = lifecycleFlag(call("d.state", listOf(hash)))
            // d.state is not itself proof of actual peer/piece activity. The
            // active bit is a separate engine-level postcondition, and both
            // remain scoped to the exact selected infohash.
            val active = if (observed == desiredStarted) try {
                lifecycleFlag(call("d.is_active", listOf(hash)))
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
              catch (_: RpcFault) { null } else null
            // A second independent exact-hash witness brackets the
            // asynchronous observation. Failure after a write stays
            // uncertain, never success or permission to replay it.
            requireExactSessionHash()
            if (observed == desiredStarted && active == desiredStarted)
                LifecycleOutcome.Verified(desiredStarted)
            else LifecycleOutcome.Pending(desiredStarted, observed)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // After accepted writes, unavailable, malformed or nonnumeric
            // state readback cannot establish the requested postcondition.
            LifecycleOutcome.Uncertain(desiredStarted)
        }
    }

    /**
     * A method-unavailable XML-RPC fault is a bounded optional-capability
     * fallback. An XML-RPC envelope may also contain an operational error
     * despite HTTP 200. Busy, permission, unknown hash and opaque faults
     * must retain their original failure, never trigger a substitute read.
     */
    private fun RpcFault.isUnsupportedOptionalGetter(): Boolean = unsupportedGetter(code, message)

    private fun unsupportedGetter(code: String, message: String?): Boolean {
        if (code != "-32601" && code != "-506") return false
        val reason = message.orEmpty().lowercase(java.util.Locale.ROOT)
        return "method" in reason &&
            listOf("not found", "not defined", "unknown", "unsupported").any { it in reason }
    }

    /**
     * Read-only post-Start diagnosis. Optional calls are best-effort so older
     * restricted RPC gateways remain usable; do not emit server fault text.
     * This does not imply progress from rTorrent's started bit.
     */
    suspend fun readActivity(hash: String): RemoteTransferActivity {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun get(method: String, binaryFlag: Boolean = false): Long? = try {
            val result = number(call(method, listOf(hash)))
            // Activity/open are engine Boolean flags, not truthy counters.
            // Malformed responses must not fabricate a connected/active job.
            if (binaryFlag) {
                require(result in 0L..1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_flag", "Invalid rTorrent {method} flag", method) }
                result
            } else result.takeIf { it >= 0L }
        } catch (fault: RpcFault) {
            // Older servers may omit optional getters. Only a recognizable
            // "method unavailable" RPC fault can become an unknown statistic.
            // A 200 XML-RPC envelope can also carry backend busy/permission
            // faults. Those, and a vanished exact hash, must stop inspection.
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        // HTTP 401/403/407/429, TLS/socket loss, truncated or malformed XML,
        // and cancellation MUST propagate. Swallowing them would send up to
        // four more requests against an expired login and falsely report a
        // connected server with merely unavailable optional statistics.
        return RemoteTransferActivity(
            active = get("d.is_active", binaryFlag = true)?.let { it == 1L },
            open = get("d.is_open", binaryFlag = true)?.let { it == 1L },
            connectedPeers = get("d.peers_connected"),
            downloadBytesPerSecond = get("d.down.rate")
        )
    }

    /**
     * Read-only exact-target traffic sample. A d.hash guard before AND after
     * optional getters prevents attributing a vanished/replaced torrent's
     * counters to this selection. Faulting optional getters become unknown,
     * never zero. A disconnected client receives a failure, not fake samples.
     */
    suspend fun readTrafficSample(hash: String): RemoteTrafficSample {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            val returned = call("d.hash", listOf(hash)) as? String
            check(returned?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed", "rTorrent transfer identity not confirmed")
            }
        }
        suspend fun optionalNumber(method: String): Long? = try {
            number(call(method, listOf(hash))).takeIf { it >= 0L }
        } catch (fault: RpcFault) {
            // Optional counters can be unsupported on older rTorrent.
            // HTTP 401/503, lost transport, invalid XML and an XML-RPC
            // operational fault cannot become "unknown bytes" while the
            // client silently continues with five more credentialed reads.
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        guardIdentity()
        val received = optionalNumber("d.down.total")
        val verified = optionalNumber("d.completed_bytes")
        val size = optionalNumber("d.size_bytes")
        val active = optionalNumber("d.is_active")?.let {
            require(it in 0L..1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_activity_flag", "Invalid rTorrent activity flag") }
            it == 1L
        }
        val peers = optionalNumber("d.peers_connected")
        val rate = optionalNumber("d.down.rate")
        guardIdentity()
        return RemoteTrafficSample(
            hash = hash, monotonicNanos = System.nanoTime(),
            receivedBytes = received, verifiedBytes = verified,
            expectedBytes = size, active = active, peers = peers,
            rateBytesPerSecond = rate
        )
    }

    /**
     * Source-exact, read-only rTorrent counters for future seeding-policy
     * capability negotiation. No policy is applied here. Uploaded/downloaded
     * totals can have different provenance after imports or server resets,
     * and a completion timestamp is NOT accumulated active seeding time.
     *
     * Bracket reads with d.hash so an invalidated or wrong-target snapshot
     * cannot be mistaken for evidence authorizing a later Stop. Unsupported
     * optional getters remain unknown; auth, transport and operational faults
     * propagate without silently switching to unlimited/default behavior.
     */
    suspend fun readSeedingEvidence(hash: String): RemoteSeedingEvidence {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            val returned = call("d.hash", listOf(hash)) as? String
            check(returned?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed", "rTorrent transfer identity not confirmed")
            }
        }
        suspend fun optionalCounter(method: String): Long? = try {
            number(call(method, listOf(hash))).also { value ->
                require(value >= 0L) { tr("rpc.r_torrent_remote.invalid_remote_seeding_counter", "Invalid remote seeding counter") }
            }
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        suspend fun optionalThrottleName(): String? = try {
            val value = call("d.throttle_name", listOf(hash)) as? String
                ?: throw IllegalArgumentException(tr("rpc.r_torrent_remote.invalid_rtorrent_throttle_name",
                    "Invalid rTorrent throttle name"))
            require(value.length <= 128 && value.none { it.isISOControl() }) {
                tr("rpc.r_torrent_remote.unsafe_remote_throttle_name", "Unsafe remote throttle name")
            }
            value.takeIf { it.isNotBlank() }
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }

        guardIdentity()
        val uploaded = optionalCounter("d.up.total")
        val downloaded = optionalCounter("d.down.total")
        val complete = optionalCounter("d.complete")?.let {
            require(it in 0L..1L) { tr("rpc.r_torrent_remote.invalid_remote_completion_flag", "Invalid remote completion flag") }
            it == 1L
        }
        val active = optionalCounter("d.is_active")?.let {
            require(it in 0L..1L) { tr("rpc.r_torrent_remote.invalid_remote_activity_flag", "Invalid remote activity flag") }
            it == 1L
        }
        val finishedAt = optionalCounter("d.timestamp.finished")?.takeIf { it > 0 }
        val throttle = optionalThrottleName()
        guardIdentity()
        return RemoteSeedingEvidence(
            accountScope = addAccountScope(),
            infoHashV1 = hash.lowercase(java.util.Locale.ROOT),
            uploadedBytes = uploaded, downloadedBytes = downloaded,
            complete = complete, active = active,
            finishedAtEpochSeconds = finishedAt,
            throttleName = throttle
        )
    }

    /** Tracker addresses of a public transfer, or [Private] (never read). */
    sealed class PublicTrackers {
        object Private : PublicTrackers()
        data class Urls(val urls: List<String>) : PublicTrackers()
    }

    /**
     * Read-only: enabled tracker URLs for an explicit user Copy of one
     * **non-private** transfer. Private transfers return [PublicTrackers.Private]
     * before any t.url is read, so passkeys are never fetched. Identity is
     * guarded before and after; the caller still filters credential-like URLs.
     */
    /** d.is_meta for one exact transfer; null where this rTorrent has no such getter. */
    internal suspend fun readMetadataPending(hash: String): Boolean? {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        return try {
            val flag = number(call("d.is_meta", listOf(hash)))
            require(flag in 0L..1L) { tr("rpc.r_torrent_remote.invalid_metadata_flag", "Invalid metadata flag") }
            flag == 1L
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
    }

    /**
     * The tracker HOST names of one exact private transfer (D-REMOTE-PRIVATE-TRACKER-HOSTS-20261203).
     * Each `t.url` is reduced to its host inside this read and the rest, including any passkey, is
     * discarded at once. Null unless rTorrent still reports the transfer as private afterwards.
     */
    internal suspend fun readPrivateTrackerHosts(hash: String): List<String>? {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun sameTransfer() = (call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true
        if (!sameTransfer() || number(call("d.is_private", listOf(hash))) != 1L) return null
        val count = number(call("d.tracker_size", listOf(hash)))
        require(count in 0L..64L) { tr("rpc.r_torrent_remote.unbounded_or_invalid_tracker_inventory",
            "Unbounded or invalid tracker inventory") }
        val hosts = if (count == 0L) emptyList() else {
            val rows = extractRows(call("t.multicall", listOf(hash, "", "t.url=", "t.is_enabled=")))
            require(rows.size.toLong() == count) { tr("rpc.r_torrent_remote.tracker_inventory_changed_during_read",
                "Tracker inventory changed during read") }
            trackerHostsOnly(rows.mapNotNull { raw ->
                val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_tracker_row", "Malformed tracker row"))
                require(row.size == 2) { tr("rpc.r_torrent_remote.unsupported_tracker_field_layout", "Unsupported tracker field layout") }
                (row[0] as? String)?.takeIf { number(row[1]) == 1L }
            })
        }
        if (number(call("d.is_private", listOf(hash))) != 1L || !sameTransfer()) return null
        return hosts
    }

    suspend fun readPublicTrackers(hash: String): PublicTrackers {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            val returned = call("d.hash", listOf(hash)) as? String
            check(returned?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed", "rTorrent transfer identity not confirmed")
            }
        }
        guardIdentity()
        if (number(call("d.is_private", listOf(hash))) != 0L) return PublicTrackers.Private
        val count = number(call("d.tracker_size", listOf(hash)))
        require(count in 0L..64L) { tr("rpc.r_torrent_remote.unbounded_or_invalid_tracker_inventory",
            "Unbounded or invalid tracker inventory") }
        if (count == 0L) return PublicTrackers.Urls(emptyList())
        val rows = extractRows(call("t.multicall", listOf(hash, "", "t.url=", "t.is_enabled=")))
        require(rows.size.toLong() == count) { tr("rpc.r_torrent_remote.tracker_inventory_changed_during_read",
            "Tracker inventory changed during read") }
        val urls = rows.mapNotNull { raw ->
            val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_tracker_row", "Malformed tracker row"))
            require(row.size == 2) { tr("rpc.r_torrent_remote.unsupported_tracker_field_layout", "Unsupported tracker field layout") }
            (row[0] as? String)?.takeIf { number(row[1]) == 1L }
        }
        // Privacy can change while tracker URLs are being read. Do not return
        // any URLs until a fresh server-side privacy check still says public.
        // An RPC fault here fails closed rather than exposing a passkey.
        if (number(call("d.is_private", listOf(hash))) != 0L) {
            return PublicTrackers.Private
        }
        guardIdentity()
        return PublicTrackers.Urls(urls)
    }

    /**
     * Bounded privacy-safe tracker health. NEVER query t.url, t.id, t.message
     * or any tracker passkey here (only [readPublicTrackers], for an explicit
     * Copy of a non-private transfer, reads t.url). Every command here is a read-only getter scoped
     * to one freshly guarded infohash. Older servers may omit recent-peer
     * counters; those become unknown rather than zero.
     */
    suspend fun readTrackerHealth(hash: String): RemoteTrackerHealth? {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            val returned = call("d.hash", listOf(hash)) as? String
            check(returned?.equals(hash, ignoreCase = true) == true) {
                tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed", "rTorrent transfer identity not confirmed")
            }
        }
        guardIdentity()
        val count = number(call("d.tracker_size", listOf(hash)))
        require(count in 0L..256L) { tr("rpc.r_torrent_remote.unbounded_or_invalid_tracker_inventory",
            "Unbounded or invalid tracker inventory") }
        if (count == 0L) {
            guardIdentity()
            return RemoteTrackerHealth(0, 0, 0, 0, 0)
        }
        val core = listOf("t.is_enabled=", "t.success_counter=", "t.failed_counter=")
        val withPeers = core + "t.latest_sum_peers="
        var peerDataSupported = true
        val rows = try {
            extractRows(call("t.multicall", listOf(hash, "") + withPeers))
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (fault: RpcFault) {
            // Only a recognized missing optional getter allows a read-only
            // three-field fallback. Server-busy, permission and disappeared
            // infohash faults are operational failures, not capabilities.
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            peerDataSupported = false
            extractRows(call("t.multicall", listOf(hash, "") + core))
        }
        require(rows.size.toLong() == count) { tr("rpc.r_torrent_remote.tracker_inventory_changed_during_read",
            "Tracker inventory changed during read") }
        var enabled = 0
        var successes = 0L
        var failures = 0L
        var maxPeers = 0L
        for (raw in rows) {
            val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_tracker_row", "Malformed tracker row"))
            require(row.size == (if (peerDataSupported) 4 else 3)) {
                tr("rpc.r_torrent_remote.unsupported_tracker_field_layout", "Unsupported tracker field layout")
            }
            val isEnabled = number(row[0])
            require(isEnabled == 0L || isEnabled == 1L) { tr("rpc.r_torrent_remote.invalid_tracker_enabled_state",
                "Invalid tracker enabled state") }
            if (isEnabled == 1L) enabled++
            val ok = number(row[1])
            val failed = number(row[2])
            require(ok >= 0L && failed >= 0L) { tr("rpc.r_torrent_remote.invalid_tracker_history_counter",
                "Invalid tracker history counter") }
            successes = Math.addExact(successes, ok)
            failures = Math.addExact(failures, failed)
            if (peerDataSupported) {
                val peers = number(row[3])
                require(peers >= 0L) { tr("rpc.r_torrent_remote.invalid_announced_peer_count", "Invalid announced-peer count") }
                maxPeers = maxOf(maxPeers, peers)
            }
        }
        guardIdentity()
        return RemoteTrackerHealth(
            total = count.toInt(), enabled = enabled,
            successfulAnnounces = successes, failedAnnounces = failures,
            maxAnnouncedPeers = if (peerDataSupported) maxPeers else null
        )
    }

    /**
     * F08.07 read-only: the direction of the peers rTorrent is connected to now for one freshly guarded infohash,
     * from `p.is_incoming` with `p.address` (classified and counted, never returned). Null when this rTorrent does
     * not provide the peer getters; any other fault, a malformed row or a changed identity is an error, never zero.
     */
    suspend fun readPeerDirections(hash: String): io.github.gamesbyian.chunks.model.RemotePeerDirections? {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            val returned = call("d.hash", listOf(hash)) as? String
            check(returned?.equals(hash, ignoreCase = true) == true) { tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed",
                "rTorrent transfer identity not confirmed") }
        }
        guardIdentity()
        val rows = try {
            extractRows(call("p.multicall", listOf(hash, "") + PEER_DIRECTION_FIELDS))
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            return null
        }
        require(rows.size <= io.github.gamesbyian.chunks.model.RemotePeerDirections.MAX_PEERS) { tr("rpc.r_torrent_remote.too_many_rtorrent_peers",
            "Too many rTorrent peers") }
        val builder = io.github.gamesbyian.chunks.model.RemotePeerDirections.Builder()
        for (raw in rows) {
            val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_peer_row", "Malformed rTorrent peer row"))
            require(row.size == 2) { tr("rpc.r_torrent_remote.unsupported_rtorrent_peer_field_layout",
                "Unsupported rTorrent peer field layout") }
            val incoming = number(row[0])
            require(incoming == 0L || incoming == 1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_peer_direction",
                "Invalid rTorrent peer direction") }
            builder.peer(incoming = incoming == 1L, address = row[1] as? String)
        }
        guardIdentity()
        return builder.build()
    }

    /** F04.11 read-only: each connected peer of one freshly guarded infohash, with rTorrent's own peer ID. */
    internal suspend fun readConnectedPeers(hash: String): List<Pair<String, io.github.gamesbyian.chunks.model.RemoteConnectedPeer>> {
        guardPeerTransfer(hash)
        val rows = extractRows(call("p.multicall", listOf(hash, "") + PEER_LIST_FIELDS))
        require(rows.size <= io.github.gamesbyian.chunks.model.RemoteConnectedPeer.MAX_PEERS) { tr("rpc.r_torrent_remote.too_many_rtorrent_peers",
            "Too many rTorrent peers") }
        val peers = rows.map { raw ->
            val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_peer_row", "Malformed rTorrent peer row"))
            require(row.size == PEER_LIST_FIELDS.size) { tr("rpc.r_torrent_remote.unsupported_rtorrent_peer_field_layout",
                "Unsupported rTorrent peer field layout") }
            val id = (row[0] as? String)?.takeIf { it.matches(Regex("[0-9a-fA-F]{40}")) } ?: error(tr("rpc.r_torrent_remote.invalid_rtorrent_peer_id",
                "Invalid rTorrent peer ID"))
            id to io.github.gamesbyian.chunks.model.RemoteConnectedPeer(
                address = (row[1] as? String)?.let(io.github.gamesbyian.chunks.engine.LocalPeerAddress::canonical),
                port = number(row[2]).toInt().takeIf { it in 1..65535 },
                client = (row[3] as? String).orEmpty().take(64),
                downBytesPerSecond = number(row[4]).coerceAtLeast(0L), upBytesPerSecond = number(row[5]).coerceAtLeast(0L),
                incoming = number(row[6]) == 1L)
        }
        guardPeerTransfer(hash)
        return peers
    }

    private suspend fun guardPeerTransfer(hash: String) {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        check((call("d.hash", listOf(hash)) as? String)?.equals(hash, ignoreCase = true) == true) {
            tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed", "rTorrent transfer identity not confirmed") }
    }

    /** ONE write that hands rTorrent one exact peer for this transfer; never replayed. */
    internal suspend fun addPeer(hash: String, address: String, port: Int) {
        val peer = exactPeerEndpoint(address, port)
        guardPeerTransfer(hash)
        call("add_peer", listOf(hash, peer))
    }

    /** O219: each tracker address with its group. The built-in DHT entry has no address. Null without these getters. */
    internal suspend fun readTrackerAddresses(hash: String): List<ClientSource>? {
        guardPeerTransfer(hash)
        val rows = try {
            extractRows(call("t.multicall", listOf(hash, "", "t.type=", "t.group=", "t.url=", "t.is_enabled=")))
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            return null
        }
        guardPeerTransfer(hash)
        return rows.mapIndexedNotNull { index, raw ->
            val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_tracker_row", "Malformed rTorrent tracker row"))
            require(row.size == 4) { tr("rpc.r_torrent_remote.unsupported_rtorrent_tracker_field_layout",
                "Unsupported rTorrent tracker field layout") }
            val enabled = number(row[3])
            require(enabled in 0L..1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_tracker_enabled_flag",
                "Invalid rTorrent tracker enabled flag") }
            if (number(row[0]) == 3L) null
            else ClientSource(row[2] as? String ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_tracker_row",
                "Malformed rTorrent tracker row")), number(row[1]).toInt(),
                nativeId = index.toLong(), enabled = enabled == 1L)
        }
    }

    /**
     * Free bytes on the disk of this transfer's folder. rTorrent keeps a transfer active when that disk is full. For a
     * closed transfer it answers 0 whatever the disk holds, so only an open transfer has an answer.
     */
    /** rTorrent does not say how it found a peer. It counts DHT nodes only while its DHT runs, and only checked pieces. */
    internal suspend fun readPeerOrigins(hash: String): io.github.gamesbyian.chunks.model.PeerOrigins {
        guardPeerTransfer(hash)
        val dht = try { call("dht.statistics") as? Map<*, *> } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        val pieces = call("d.completed_chunks", listOf(hash)) as? Long
        val size = call("d.chunk_size", listOf(hash)) as? Long
        val total = call("d.size_bytes", listOf(hash)) as? Long
        guardPeerTransfer(hash)
        return io.github.gamesbyian.chunks.model.PeerOrigins(verifiedBytes = io.github.gamesbyian.chunks.model.PeerOrigins.pieces(pieces, size, total),
            dhtNodes = if (dht?.get("active") == 0L) 0L else (dht?.get("nodes") as? Long)?.takeIf { it >= 0 })
    }

    internal suspend fun freeSpace(hash: String): Long? {
        guardPeerTransfer(hash)
        val bytes = call("d.free_diskspace", listOf(hash)) as? Long
        val open = call("d.is_open", listOf(hash)) == 1L
        guardPeerTransfer(hash)
        return bytes?.takeIf { it >= 0 && open }
    }

    /** ruTorrent's label for this transfer, and every label in use. rTorrent itself gives the field no meaning. */
    internal suspend fun readAssignedLabel(hash: String): String? {
        guardPeerTransfer(hash)
        val own = assignedLabelValue(hash) ?: return null
        guardPeerTransfer(hash)
        return own
    }

    private suspend fun assignedLabelValue(hash: String): String? =
        (call("d.custom1", listOf(hash)) as? String)?.let(ClientLabelText::ruTorrent)

    internal suspend fun readLabels(hash: String): Pair<String, List<String>>? {
        guardPeerTransfer(hash)
        val own = assignedLabelValue(hash) ?: return null
        val all = extractRows(call("d.multicall2", listOf("", "main", "d.custom1="))).map { row ->
            (row as? List<*>)?.singleOrNull() as? String ?: throw IOException(tr("rpc.r_torrent_remote.invalid_rtorrent_label_row",
                "Invalid rTorrent label row"))
        }
        guardPeerTransfer(hash)
        return own to all.map(ClientLabelText::ruTorrent)
    }

    internal suspend fun setLabel(hash: String, label: String) {
        guardPeerTransfer(hash)
        call("d.custom1.set", listOf(hash, ClientLabelText.toRuTorrent(label)))
    }

    /** ONE write to the tracker at the place it was listed, sent only while that place still holds the same address. */
    internal suspend fun switchTracker(hash: String, listed: ClientSource, on: Boolean) {
        guardPeerTransfer(hash)
        val tracker = "$hash:t${requireNotNull(listed.nativeId)}"
        if (call("t.url", listOf(tracker)) != listed.address) throw ClientRefusedException(tr("rpc.r_torrent_remote.the_trackers_changed",
            "The trackers changed"))
        call("t.is_enabled.set", listOf(tracker, if (on) 1L else 0L))
    }

    /** ONE write that adds one tracker to this transfer as [group]; never replayed. */
    internal suspend fun addTracker(hash: String, group: Int, address: String) {
        require(address.length in 1..2_048 && address.none { it <= ' ' }) { tr("rpc.r_torrent_remote.invalid_tracker_address",
            "Invalid tracker address") }
        guardPeerTransfer(hash)
        call("d.tracker.insert", listOf(hash, group.toString(), address))
    }

    /** Bans exactly one listed peer from this transfer, then disconnects it. Neither write is replayed. */
    internal suspend fun dropPeer(hash: String, address: String, port: Int): Boolean {
        val id = readConnectedPeers(hash).singleOrNull { it.second.address == address && it.second.port == port }?.first ?: return false
        call("p.banned.set", listOf("$hash:p$id", 1L))
        // The ban alone may already have ended the connection; the caller's fresh peer list decides.
        try { call("p.disconnect", listOf("$hash:p$id")) } catch (_: RpcFault) { }
        return true
    }

    /**
     * F08.11 read-only, on request: rTorrent's own swarm counts for one freshly guarded infohash. Connected peers and
     * connected seeds (`d.peers_connected`, `d.peers_complete`), known addresses (connected plus
     * `d.peers_not_connected`), and the largest scrape among enabled, already-scraped, non-DHT trackers
     * (`t.scrape_complete`, `t.scrape_incomplete` with `t.scrape_time_last` > 0; never `t.url`). rTorrent does not
     * report piece availability. A missing getter is unknown, never zero; any other fault, a malformed value or a
     * changed identity is an error. Null when nothing is reported.
     */
    /** Null when this build does not answer d.is_hash_checking for the exact transfer. */
    suspend fun readChecking(hash: String): Boolean? {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        return try {
            when (call("d.is_hash_checking", listOf(hash)) as? Long) { 0L -> false; 1L -> true; else -> null }
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
    }

    suspend fun readSwarmHealth(hash: String): io.github.gamesbyian.chunks.model.SwarmHealthFacts? {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            val returned = call("d.hash", listOf(hash)) as? String
            check(returned?.equals(hash, ignoreCase = true) == true) { tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed",
                "rTorrent transfer identity not confirmed") }
        }
        suspend fun optional(method: String): Long? = try {
            nonNegativeNumber(call(method, listOf(hash)), method)
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        guardIdentity()
        val connected = optional("d.peers_connected")
        val complete = optional("d.peers_complete")
        val notConnected = optional("d.peers_not_connected")
        val rows = try {
            extractRows(call("t.multicall", listOf(hash, "") + SCRAPE_FIELDS))
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            null
        }
        var seeds: Long? = null
        var leechers: Long? = null
        if (rows != null) {
            require(rows.size <= io.github.gamesbyian.chunks.model.RemoteTrackerStatus.MAX_TRACKERS + 1) { tr("rpc.r_torrent_remote.too_many_rtorrent_trackers",
                "Too many rTorrent trackers") }
            for (raw in rows) {
                val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_tracker_row",
                    "Malformed rTorrent tracker row"))
                require(row.size == SCRAPE_FIELDS.size) { tr("rpc.r_torrent_remote.unsupported_rtorrent_tracker_field_layout",
                    "Unsupported rTorrent tracker field layout") }
                val type = number(row[0])
                require(type in 1L..3L) { tr("rpc.r_torrent_remote.unrecognized_rtorrent_tracker_type",
                    "Unrecognized rTorrent tracker type") }
                val enabled = number(row[1])
                require(enabled == 0L || enabled == 1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_tracker_enabled_flag",
                    "Invalid rTorrent tracker enabled flag") }
                val scrapedSeeds = nonNegativeNumber(row[2], tr("rpc.r_torrent_remote.scrape_seeds", "scrape seeds"))
                val scrapedLeechers = nonNegativeNumber(row[3], tr("rpc.r_torrent_remote.scrape_leechers", "scrape leechers"))
                val scrapedAt = nonNegativeNumber(row[4], tr("rpc.r_torrent_remote.scrape_time", "scrape time"))
                // DHT, a disabled tracker, or one never scraped: its zeros are not a measurement.
                if (type == 3L || enabled == 0L || scrapedAt == 0L) continue
                seeds = maxOf(seeds ?: 0L, scrapedSeeds)
                leechers = maxOf(leechers ?: 0L, scrapedLeechers)
            }
        }
        guardIdentity()
        fun count(value: Long?): Int? = value?.takeIf { it <= 10_000_000L }?.toInt()
        val peers = count(connected)
        return io.github.gamesbyian.chunks.model.SwarmHealthFacts("rTorrent", peers,
            count(complete)?.let { if (peers != null) minOf(it, peers) else it }, count(seeds), count(leechers),
            if (connected != null && notConnected != null) count(connected + notConnected) else null, null)
            .takeIf { it.reportsAnything }
    }

    /**
     * F08.12 read-only: rTorrent's own latest announce outcome for each tracker of one freshly guarded infohash, as
     * counts. `t.type` 3 (rTorrent's DHT pseudo tracker) is skipped; `t.url` is never read. A tracker with a request
     * in flight is announcing; otherwise the later of its last success and last failure decides; neither is not
     * contacted yet. Null when this rTorrent lacks the tracker getters; any other fault, a malformed row or a changed
     * identity is an error, never zero.
     */
    suspend fun readTrackerStatus(hash: String): io.github.gamesbyian.chunks.model.TrackerFacts? {
        require(Regex("[0-9a-fA-F]{40}").matches(hash)) { tr("common.invalid_v1_torrent_hash", "Invalid v1 torrent hash") }
        suspend fun guardIdentity() {
            val returned = call("d.hash", listOf(hash)) as? String
            check(returned?.equals(hash, ignoreCase = true) == true) { tr("rpc.r_torrent_remote.rtorrent_transfer_identity_not_confirmed",
                "rTorrent transfer identity not confirmed") }
        }
        guardIdentity()
        val rows = try {
            extractRows(call("t.multicall", listOf(hash, "", "t.type=", "t.is_enabled=", "t.is_busy=",
                "t.success_time_last=", "t.failed_time_last=")))
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (fault: RpcFault) {
            if (!fault.isUnsupportedOptionalGetter()) throw fault
            return null
        }
        require(rows.size <= io.github.gamesbyian.chunks.model.RemoteTrackerStatus.MAX_TRACKERS + 1) { tr("rpc.r_torrent_remote.too_many_rtorrent_trackers",
            "Too many rTorrent trackers") }
        val builder = io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Builder()
        for (raw in rows) {
            val row = raw as? List<*> ?: error(tr("rpc.r_torrent_remote.malformed_rtorrent_tracker_row", "Malformed rTorrent tracker row"))
            require(row.size == 5) { tr("rpc.r_torrent_remote.unsupported_rtorrent_tracker_field_layout",
                "Unsupported rTorrent tracker field layout") }
            val type = number(row[0])
            require(type in 1L..3L) { tr("rpc.r_torrent_remote.unrecognized_rtorrent_tracker_type", "Unrecognized rTorrent tracker type") }
            val enabled = number(row[1])
            val busy = number(row[2])
            require(enabled == 0L || enabled == 1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_tracker_enabled_flag",
                "Invalid rTorrent tracker enabled flag") }
            require(busy == 0L || busy == 1L) { tr("rpc.r_torrent_remote.invalid_rtorrent_tracker_busy_flag",
                "Invalid rTorrent tracker busy flag") }
            val success = nonNegativeNumber(row[3], tr("rpc.r_torrent_remote.tracker_success_time", "tracker success time"))
            val failed = nonNegativeNumber(row[4], tr("rpc.r_torrent_remote.tracker_failure_time", "tracker failure time"))
            if (type == 3L) continue
            builder.tracker(rTorrentTrackerOutcome(busy == 1L, success, failed))
        }
        guardIdentity()
        return builder.build()
    }

    private fun extractRows(response: Any?): List<*> =
        response as? List<*> ?: error(tr("rpc.r_torrent_remote.unexpected_rtorrent_array_reply", "Unexpected rTorrent array reply"))

    private fun number(value: Any?): Long =
        value as? Long ?: throw IllegalArgumentException(tr("rpc.r_torrent_remote.expected_integral_rtorrent_value",
            "Expected integral rTorrent value"))

    private fun nonNegativeNumber(value: Any?, field: String): Long =
        number(value).also { require(it >= 0L) { tr("rpc.r_torrent_remote.invalid_negative_rtorrent",
            "Invalid negative rTorrent {field}",
            field) } }

    internal suspend fun call(
        method: String, params: List<Any> = emptyList(), beforeWrite: (() -> Unit)? = null
    ): Any? = withContext(Dispatchers.IO) {
        val request = XmlRpcCodec.request(method, params).toByteArray(Charsets.UTF_8)
        val requestTarget = (endpoint.rawPath?.ifEmpty { "/" } ?: "/") +
            (endpoint.rawQuery?.let { "?" + it } ?: "")
        if (isReadOnlyRpcMethod(method, params)) return@withContext readRpc(request, requestTarget)
        // A 401 can arrive after a gateway has applied the write.
        val authorization = RTorrentWriteAuthorization.rpc(endpoint, auth, requestTarget) { acceptedReadAuthHeaders }
        ClientRpcHttp.exchange(endpoint, auth.username, "POST", request, RTORRENT_XML_CONTENT_TYPE,
            mapOf("Accept" to "text/xml", "Authorization" to authorization), readTimeoutMs = 15_000,
            beforeDispatch = beforeWrite, read = ::readRpcResponse)
    }

    private fun readRpcResponse(response: okhttp3.Response): Any? {
        requireRpcSuccess(response.code)
        val body = response.body ?: throw IOException(tr("rpc.r_torrent_remote.missing_rtorrent_rpc_response",
            "Missing rTorrent RPC response"))
        requireRpcReplySize(body.contentLength())
        return body.byteStream().bufferedReader(Charsets.UTF_8).use(::decodeRpcReply)
    }

    private data class ReadReply(val value: Any?, val challenge: List<String>? = null)

    private suspend fun readRpc(request: ByteArray, requestTarget: String): Any? {
        suspend fun exchange(authorization: String?): ReadReply = ClientRpcHttp.exchange(
            endpoint, auth.username, "POST", request, RTORRENT_XML_CONTENT_TYPE,
            mapOf("Accept" to "text/xml", "Authorization" to authorization), readTimeoutMs = 15_000
        ) { response ->
            if (response.code == HttpURLConnection.HTTP_UNAUTHORIZED &&
                authorization == null && auth.username.isNotEmpty()) {
                ReadReply(null, response.headers.values("WWW-Authenticate"))
            } else {
                ReadReply(readRpcResponse(response))
            }
        }
        val first = exchange(null)
        val headers = first.challenge ?: return first.value
        val authorization = try {
            HttpRpcAuthorization.fromChallenge(headers, auth, "POST", requestTarget)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw RpcHttpStatusException(HttpURLConnection.HTTP_UNAUTHORIZED)
        }
        val reply = exchange(authorization)
        // Only a successfully decoded, authenticated read supplies challenge
        // evidence for this exact endpoint's first write attempt.
        if (headers.size in 1..8 && headers.sumOf { it.length } <= 16_384) {
            acceptedReadAuthHeaders = headers
        }
        acceptedReadChallenge = true
        return reply.value
    }

    private fun requireRpcSuccess(status: Int) {
        if (status in 200..299) return
        if (status in 100..599) throw RpcHttpStatusException(status)
        throw IOException(tr("rpc.r_torrent_remote.invalid_rtorrent_http_response", "Invalid rTorrent HTTP response"))
    }

    private fun requireRpcReplySize(length: Long) {
        if (length > MAX_RPC_REPLY) throw RpcReplyTooLarge(tr("rpc.r_torrent_remote.rpc_response_exceeded_4_mib",
            "RPC response exceeded 4 MiB"))
    }

    private fun decodeRpcReply(reader: BufferedReader): Any? {
        val buffer = CharArray(4096)
        val xml = StringBuilder()
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            xml.append(buffer, 0, read)
            requireRpcReplySize(xml.length.toLong())
        }
        return try {
            XmlRpcCodec.response(xml.toString())
        } catch (tooWide: XmlRpcSizeLimitExceeded) {
            throw RpcReplyTooLarge(tooWide.message.orEmpty())
        }
    }

    private companion object {
        private const val MAX_RPC_REPLY = 4_194_304L
        private val TRAFFIC_GETTERS = listOf("throttle.global_down.total", "throttle.global_up.total")
            .map { mapOf("methodName" to it, "params" to emptyList<Any>()) }
        private val BANDWIDTH_GETTERS = listOf(RTorrentNetworkMethod.DOWNLOAD_RATE.getter, RTorrentNetworkMethod.UPLOAD_RATE.getter)
            .map { mapOf("methodName" to it, "params" to emptyList<Any>()) }
        /** rTorrent 0.9.8 has getters for these; DHT mode and encryption have setters only, so they are not offered. */
        private val NETWORK_GETTERS = RTorrentNetworkMethod.entries
            .map { mapOf("methodName" to it.getter, "params" to emptyList<Any>()) }
        private val DOWNLOAD_GETTERS = listOf("directory.default", "system.file.allocate")
            .map { mapOf("methodName" to it, "params" to emptyList<Any>()) }
        private val ADVANCED_GETTERS = AdvancedSetting.rTorrent.map { mapOf("methodName" to it.key, "params" to emptyList<Any>()) }
        private const val DEFAULT_REQUEST_LIMIT = 524_288L
        private val DISK_GETTERS = listOf("pieces.memory.max", "network.max_open_files")
            .map { mapOf("methodName" to it, "params" to emptyList<Any>()) }
        // No method is retryable just because its name *looks* like a getter.
        // A future setter, or a setter smuggled inside a multicall, must never
        // inherit the read-only HTTP 401 challenge/replay path.
        private val DIRECT_READ_METHODS = setOf(
            "system.client_version", "system.listMethods", "directory.default", "dht.statistics",
            "download_list", "network.local_address", "network.bind_address",
            "network.listen.port", "d.hash", "d.name", "d.size_bytes",
            "d.completed_bytes", "d.state", "d.directory", "d.down.rate",
            "d.up.rate", "d.ratio", "d.is_multi_file", "d.size_chunks", "d.size_files",
            "d.bitfield", "d.is_private", "d.is_active", "d.is_open", "d.is_hash_checked", "d.completed_chunks",
            "d.peers_connected", "d.down.total", "d.up.total", "d.complete",
            "d.timestamp.finished", "d.throttle_name", "d.tracker_size",
            // Explicit rTorrent read-only diagnostic getters. Never classify
            // methods by name prefix; .set variants remain write-only.
            "network.xmlrpc.size_limit", "d.custom5", "d.message", "d.hashing", "d.hashing_failed", "d.is_hash_checking", "d.is_meta",
            // F08.11 Check swarm: connected seeds and known-but-unconnected peers.
            "d.load_date", "d.peers_min", "d.peers_max", "d.uploads_min", "d.uploads_max",
            "d.downloads_min", "d.downloads_max", "d.peers_complete", "d.peers_not_connected",
            "d.peer_exchange", "d.custom1", "d.free_diskspace", "d.priority",
            "d.left_bytes", "d.wanted_chunks", "d.chunk_size"
        )
        private val FILE_READ_FIELDS = setOf(
            "f.path=", "f.size_bytes=", "f.priority=", "f.frozen_path=",
            "f.completed_chunks=", "f.size_chunks=",
            "f.range_first=", "f.range_second="
        )
        private val PEER_DIRECTION_FIELDS = listOf("p.is_incoming=", "p.address=")
        private val PEER_LIST_FIELDS = listOf("p.id=", "p.address=", "p.port=", "p.client_version=", "p.down_rate=",
            "p.up_rate=", "p.is_incoming=")
        private val SCRAPE_FIELDS = listOf("t.type=", "t.is_enabled=", "t.scrape_complete=", "t.scrape_incomplete=",
            "t.scrape_time_last=")
        private val TRACKER_READ_FIELDS = setOf(
            "t.url=", "t.is_enabled=", "t.success_counter=",
            "t.failed_counter=", "t.latest_sum_peers=",
            // F08.12 Check trackers (readTrackerStatus): announce outcome getters only.
            "t.type=", "t.is_busy=", "t.success_time_last=", "t.failed_time_last=",
            // F08.11 Check swarm (readSwarmHealth): scrape counts and time.
            "t.scrape_complete=", "t.scrape_incomplete=", "t.scrape_time_last="
        )

        private fun isReadOnlyRpcMethod(method: String, params: List<Any>): Boolean {
            if (method == "method.get") return params == listOf("", "event.download.erased")
            if (method in DIRECT_READ_METHODS) return true
            if (method == RTorrentDailyLimits.RECORD) return params.isEmpty()
            if (method == "d.multicall2") {
                if (params == listOf("", "main", "d.custom1=")) return true
                return params.size in 3..(2 + METADATA_FIELDS.size) &&
                    params.drop(2).all { it is String && it in METADATA_FIELDS }
            }
            // F08.07 peer directions and F04.11 connected peers: exactly these peer getters, nothing else.
            if (method == "p.multicall")
                return params.size > 2 && params[0] is String && params[1] == "" &&
                    params.drop(2).let { it == PEER_DIRECTION_FIELDS || it == PEER_LIST_FIELDS }
            if (method == "f.multicall" || method == "t.multicall") {
                val allowed = if (method == "f.multicall") FILE_READ_FIELDS else TRACKER_READ_FIELDS
                return params.size in 3..8 &&
                    params.drop(2).all { it is String && it in allowed }
            }
            if (method == "system.multicall") {
                val nested = params.singleOrNull() as? List<*> ?: return false
                if (nested == TRAFFIC_GETTERS || nested == BANDWIDTH_GETTERS || nested == NETWORK_GETTERS || nested == DISK_GETTERS ||
                    nested == DOWNLOAD_GETTERS || nested == ADVANCED_GETTERS) return true
                // Production paging emits one exact-hash getter per entry.
                // Refuse nested multicall recursion and unrecognized methods.
                return nested.isNotEmpty() && nested.size <= PAGE_SIZE * METADATA_FIELDS.size &&
                    nested.all { item ->
                        val fields = item as? Map<*, *> ?: return@all false
                        val name = fields["methodName"] as? String ?: return@all false
                        val args = fields["params"] as? List<*> ?: return@all false
                        (name in DIRECT_READ_METHODS && name.startsWith("d.") &&
                            args.size == 1 && args.single() is String) ||
                            (name == "d.custom" && args.size == 2 && args[0] is String && args[1] == ADD_TIME.substringAfter('=')) ||
                            (name == "f.multicall" && args.size == 3 &&
                                args[0] is String && args[1] == "" && args[2] == "f.path=")
                    }
            }
            return false // all unknown future RPCs are single-dispatch
        }
        const val MAX_TRANSFERS = 12_000
        const val PAGE_SIZE = 250
        val MINIMUM_FIELDS = listOf("d.hash=", "d.name=", "d.size_bytes=", "d.completed_bytes=",
            "d.state=", "d.directory=")
        val EXTENDED_FIELDS = MINIMUM_FIELDS + listOf("d.down.rate=", "d.up.rate=", "d.ratio=")
        private val EXACT_TRANSFER_GETTERS = EXTENDED_FIELDS.map { it.removeSuffix("=") }
        private const val ADD_TIME = "d.custom=addtime"
        /** The metadata and failed-check flags, connected peers and seeds, finish time, bytes left, add time,
         * bytes sent, then ruTorrent's label. */
        val METADATA_FIELDS = EXTENDED_FIELDS + listOf("d.is_meta=", "d.hashing_failed=", "d.peers_connected=",
            "d.peers_complete=", "d.timestamp.finished=", "d.left_bytes=", "d.wanted_chunks=", "d.chunk_size=",
            ADD_TIME, "d.up.total=", "d.custom1=")
        val identityPattern = Regex("[0-9a-fA-F]{40}([0-9a-fA-F]{24})?")
    }
}

/** A well-formed reply was too large for one bounded read; a paged read may work. */
class RpcReplyTooLarge(message: String) : IOException(message)

internal class FileSearchLimitReached : IOException(tr("rpc.r_torrent_remote.this_file_list_exceeds_the_search_limit",
    "This file list exceeds the search limit"))

/** One rTorrent tracker's latest outcome from its busy flag and last success/failure times (0 = never). */
internal fun rTorrentTrackerOutcome(busy: Boolean, successTimeLast: Long, failedTimeLast: Long) = when {
    busy -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.UPDATING
    successTimeLast == 0L && failedTimeLast == 0L -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.NOT_CONTACTED
    successTimeLast >= failedTimeLast -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.WORKING
    else -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.FAILING
}

/**
 * rTorrent 0.9 applies `network.max_open_files.set` (verified by real-daemon readback). Current
 * rTorrent keeps the command only as a deprecated stub that logs and discards the value
 * (0.16.29 read back unchanged after 4093 and 4099), so the write would be acknowledged
 * without effect. Only the verified 0.9 line is offered for editing; any other or unknown
 * version shows the limit read-only.
 */
internal fun openFileLimitReadOnlyReason(version: String?): String? {
    val parts = version?.trim()?.split('.')?.map { it.toIntOrNull() }
    if (parts != null && parts.size >= 2 && parts[0] == 0 && parts[1] == 9) return null
    return tr("rpc.r_torrent_remote.this_rtorrent_version_does_not_apply_open",
        "This rTorrent version does not apply open-file limit changes Chunks can verify")
}
