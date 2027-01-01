package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.LatestTrackerAnnounce
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.IOException
import java.math.BigDecimal
import java.net.URI
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

internal const val DELUGE_REVIEWED_QUEUE_VERSION = "2.2.0"
/** Versions whose torrent options, queue and piece reports were reviewed in source and exercised on a real daemon. */
internal val delugeReviewedVersions = setOf("2.1.1", "2.1.2.dev0", DELUGE_REVIEWED_QUEUE_VERSION, "2.2.1.dev0+20250824")
/** Taking a job off the client to free its queue place has its own evidence, on one version only. */
internal val delugeStopOnlyVersions = delugeReviewedVersions - DELUGE_REVIEWED_QUEUE_VERSION
internal val delugeAdmissionVersions = delugeReviewedVersions
internal val delugeQueueOrderVersions = delugeReviewedVersions
internal val delugeTransferSettingsVersions = delugeReviewedVersions

/** States in which Deluge accepts one transfer's own limits; not while it moves or allocates files. */
private val LIMIT_STATES = setOf("Paused", "Queued", "Downloading", "Seeding", "Checking")

private val DELUGE_GLOBAL_RATE_KEYS = listOf("max_download_speed", "max_upload_speed")
private const val DELUGE_SLOW = "dont_count_slow_torrents"
/** Ordered as [QueueField]: downloading, seeding, overall. */
private val DELUGE_QUEUE_KEYS = listOf("max_active_downloading", "max_active_seeding", "max_active_limit")
/** The target and active jobs whose topics one full-queue Start review reads. */
private const val MAX_ADMISSION_CHOICES = 32
private val DELUGE_QUEUE_READBACK_DELAYS_MS = listOf(0L, 250L, 500L, 1000L, 1000L)

/**
 * Authenticated Deluge Web JSON-RPC client bound to ONE explicit daemon host
 * ID. Torrent methods are the daemon's own `core.*`, proxied by the Web UI.
 *
 * Deluge's Web UI keeps one daemon connection per web server. The client
 * reuses it when the selected host already reports Connected and otherwise
 * connects only the selected, registered, online host.
 *
 * Every operation runs inside one [DelugeRoutingOwner] bracket for its Web UI
 * (#2072), so Chunks' own sessions on other daemons behind the same Web UI never
 * rebind the slot mid-bracket. That is local serialization only; the pre/post
 * status checks below remain the safety net against anyone else.
 *
 * Pre-execution failures (web session "Not authenticated", code 1) allow one
 * re-login. Errors after possible daemon dispatch leave a mutation uncertain.
 */
internal class DelugeClient(
    credentials: RemoteCredentials,
    daemonHostId: String,
    wire: DelugeReadOnlyRpc.Wire = DelugeReadOnlyRpc.HttpWire,
    private val routing: DelugeRoutingOwner = DelugeRoutingOwner.forEndpoint(
        DelugeReadOnlyRpc.validateEndpoint(credentials.endpoint))
) : TorrentClient, ReviewedQueueClient, ReviewedAdmissionClient, PieceMapClient, TransferSettingsClient, PeerFilterClient,
    PeerBindingClient, AdvancedSettingsClient, AssignedClientLabels {
    private val core = DelugeClientCore(credentials, daemonHostId, wire, routing)
    private val host = daemonHostId
    override val actionEnvironment by lazy { actionEnvironment(io.github.gamesbyian.chunks.model.RemoteBackendKind.DELUGE, credentials, daemonHostId) }
    override val kind = TorrentClientKind.DELUGE
    override fun reviewsStarts(version: String?) = version in delugeAdmissionVersions
    override fun ordersQueue(version: String?) = version in delugeQueueOrderVersions
    override fun reportsPieces(version: String?) = version in DelugePieceStates.versions
    override fun changesTransferSettings(version: String?) = version in delugeTransferSettingsVersions

    private suspend fun <T> routed(block: suspend () -> T): T = routing.bracket(host, block)

    override val reportsTrackerStatus: Boolean get() = true
    override val supportsAnnounce: Boolean get() = true
    override suspend fun latestTrackerAnnounce(hash: String) = routed { core.latestTrackerAnnounce(hash) }
    override val reportsLabels get() = core.reportsLabels
    override suspend fun labels(hash: String) = routed { core.labels(hash) }
    override suspend fun assignedLabelValues(hash: String, word: String) = routed { core.assignedLabelValues(hash, word) }
    override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) =
        routed { core.changeLabel(hash, fresh, label, on) }
    override val sourceKinds get() = core.sourceKinds
    override suspend fun sources(hash: String, kind: ClientSourceKind) = routed { core.sources(hash, kind) }
    override suspend fun changeSource(hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?) =
        routed { core.changeSource(hash, kind, fresh, add, remove) }
    override suspend fun orderTrackers(hash: String, tiers: List<List<ClientSource>>) = routed { core.orderTrackers(hash, tiers) }

    override suspend fun session() = routed { core.session() }
    override suspend fun setNativeDefaultDirectory(reviewed: NativeDownloads, directory: String) =
        routed { core.setNativeDefaultDirectory(reviewed, directory) }
    override suspend fun setNativeSecondDirectory(reviewed: NativeDownloads, target: NativeDownloads.Directory) =
        routed { core.setNativeSecondDirectory(reviewed, target) }
    override suspend fun childDirectories(path: String) = routed { core.childDirectories(path) }
    override suspend fun nativeBandwidth() = routed { core.nativeBandwidth() }
    override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) =
        routed { core.setNativeBandwidth(reviewed, field, target) }
    override suspend fun nativeQueue() = routed { core.nativeQueue() }
    override suspend fun trafficTotals() = routed { core.trafficTotals() }
    override val portTestService get() = core.portTestService
    override suspend fun testIncomingPort() = routed { core.testIncomingPort() }
    suspend fun queueLimitActivity(): DelugeQueueActivity? = routed {
        val first = core.queueLimitActivity()
        first.takeIf { it == core.queueLimitActivity() }
    }

    override suspend fun reviewAdmission(hash: String): RemoteAdmission? = routed {
        val first = core.admissionSnapshot(this, hash, true) ?: return@routed null
        require(first.matches(core.admissionSnapshot(this, hash, false), emptySet()))
        first
    }

    override suspend fun applyAdmissionStep(review: RemoteAdmission, mode: RemoteAdmission.Mode,
        selected: Set<String>, stopped: Set<String>, removals: Set<String>): ClientOperationOutcome = routed {
        applyReviewedAdmissionStep(review, mode, selected, stopped, removals,
            snapshot = { core.admissionSnapshot(this, review.target.hash, false) },
            send = { id, stop, remove, boundary -> core.admissionWrite(this, review, id, stop, remove, boundary) })
    }

    override suspend fun readPieceMap(hash: String, sessionVersion: String): ReportedPieceMap? = routed {
        if (sessionVersion in DelugePieceStates.versions) core.readPieceMap(hash, sessionVersion) else null
    }

    override suspend fun queueRoster(): ReviewedQueueRoster = routed { core.queueRoster(this) }

    override suspend fun moveInStoppedQueue(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderMove
    ): ClientOperationOutcome = routed {
        moveReviewedStoppedQueue(hash, reviewed, direction, DELUGE_QUEUE_READBACK_DELAYS_MS,
            observeReadback = { expected -> core.queueRoster(this, reviewed to expected) }
        ) { exact, beforeWrite ->
            core.requireV1Topic(exact)
            core.moveQueue(exact, direction, beforeWrite)
        }
    }

    /** The bundled Scheduler plugin, or null when this Deluge does not have it. */
    suspend fun weekSchedule(): DelugeWeekSchedule? = routed { core.weekSchedule() }
    suspend fun weekScheduleNow(): DelugeWeekSchedule.Mode? = routed { core.weekScheduleNow() }
    suspend fun setWeekSchedule(field: DelugeScheduleField, target: DelugeScheduleTarget) = routed { core.setWeekSchedule(field, target) }

    override val advancedSettings get() = AdvancedSetting.deluge
    override suspend fun advancedValues() = routed { core.advancedValues() }
    override suspend fun setAdvanced(setting: AdvancedSetting, value: Any) = routed { core.setAdvanced(setting, value) }
    override suspend fun peerBinding(): ClientPeerBinding? = routed { core.peerBinding() }
    override suspend fun setPeerBinding(field: PeerBindingField, target: PeerBindingTarget) = routed { core.setPeerBinding(field, target) }
    override suspend fun peerFilter(): ClientPeerFilter? = routed { core.peerFilter() }
    override suspend fun setPeerFilter(field: PeerFilterField, target: PeerFilterTarget) = routed { core.setPeerFilter(field, target) }
    override suspend fun updatePeerFilter(reviewed: ClientPeerFilter) = routed { core.updatePeerFilter(reviewed) }

    override suspend fun nativeSeedingLimits() = routed { core.nativeSeedingLimits() }
    override suspend fun nativeNetwork() = routed { core.nativeNetwork() }
    override suspend fun nativeDiskCache() = routed { core.nativeDiskCache() }
    override suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) =
        routed { core.setNativeDiskCache(reviewed, field, target) }
    override suspend fun freeSpaceFor(hash: String) = routed { core.freeSpaceFor(hash) }
    override val reportsPeerOrigins: Boolean get() = true
    override suspend fun peerOrigins(hash: String) = routed { core.peerOrigins(hash) }
    override suspend fun nativeDownloads() = routed { core.nativeDownloads() }
    override suspend fun setNativeDownloads(reviewed: NativeDownloads, field: DownloadsField, on: Boolean) =
        routed { core.setNativeDownloads(reviewed, field, on) }
    override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) =
        routed { core.setNativeNetwork(reviewed, field, target) }
    override suspend fun setNativeSeedingLimit(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) =
        routed { core.setNativeSeedingLimit(reviewed, field, target) }
    override suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) =
        routed { core.setNativeQueue(reviewed, field, target) }
    override suspend fun transferSource(hash: String) = routed { core.transferSource(hash) }
    /** A short turn at a time, so a long list never holds up this client's other commands. */
    override suspend fun provenV1(hashes: List<String>, progress: (Int) -> Unit): Set<String> {
        val proven = LinkedHashSet<String>()
        hashes.chunked(8).forEachIndexed { index, part ->
            proven += routed { core.provenV1(part) { progress(index * 8 + it) } }
        }
        return proven
    }
    override suspend fun torrents() = routed { core.torrents() }
    override suspend fun liveProgress(hashes: List<String>) = routed { core.liveProgress(hashes) }
    override suspend fun torrent(hash: String) = routed { core.torrent(hash) }
    override suspend fun files(hash: String) = routed { core.files(hash) }
    override suspend fun searchFiles(hash: String, maxFiles: Int) = routed { core.searchFiles(hash, maxFiles) }
    override suspend fun add(request: ClientAddRequest) = routed { core.add(request) }
    override suspend fun setStarted(hash: String, started: Boolean) = routed { core.setStarted(hash, started) }
    override suspend fun remove(hash: String, deleteData: Boolean) = routed { core.remove(hash, deleteData) }
    override suspend fun removeJob(hash: String, beforeWrite: () -> Unit) =
        routed { core.removeJob(hash, beforeWrite) }
    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) =
        routed { core.setFilePriorities(hash, priorities) }
    override suspend fun setFilePriorities(
        hash: String, priorities: Map<Int, ClientFilePriority>, validateSnapshot: (List<ClientFile>) -> Boolean
    ) = routed { core.setFilePriorities(hash, priorities, validateSnapshot) }
    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) =
        routed { core.setLocation(hash, directory, moveData) }
    override suspend fun reannounce(hash: String) = routed { core.reannounce(hash) }
    override val supportsPeerAdd get() = true
    override suspend fun addPeer(hash: String, address: String, port: Int) = routed { core.addPeer(hash, address, port) }
    override suspend fun connectedPeers(hash: String) = routed { core.connectedPeers(hash) }
    override suspend fun recheck(hash: String) = routed { core.recheck(hash) }
    override val renamesFiles get() = true
    override suspend fun renameProblem() = routed { core.renameProblem() }
    override suspend fun showsOnlyFirst(existing: String, absent: String) = routed { core.showsOnlyFirst(existing, absent) }
    override suspend fun rename(hash: String, change: ClientRename) = routed { core.rename(hash, change) }
    override suspend fun transferLimits(hash: String) = routed { core.transferLimits(hash) }
    override suspend fun changeTransferLimit(before: ClientTransferLimits, field: String, target: Long) =
        routed { core.changeTransferLimit(before, field, target) }

    override suspend fun uploadCapStepBytes() = routed { core.uploadCapStepBytes() }
    override suspend fun uploadCapBytesPerSecond(hash: String) = routed { core.uploadCapBytesPerSecond(hash) }
    override suspend fun setUploadCapBytesPerSecond(hash: String, bytesPerSecond: Long) =
        routed { core.setUploadCapBytesPerSecond(hash, bytesPerSecond) }
    override suspend fun seedingFacts(hash: String) = routed { core.seedingFacts(hash) }
}

/** The unrouted Deluge operations. Only [DelugeClient] constructs it; it brackets every wire call itself too. */
internal class DelugeClientCore(
    credentials: RemoteCredentials,
    private val daemonHostId: String,
    private val wire: DelugeReadOnlyRpc.Wire,
    private val routing: DelugeRoutingOwner
) : TorrentClient, AssignedClientLabels {
    override val kind = TorrentClientKind.DELUGE
    private val auth = credentials
    private val endpoint: URI = DelugeReadOnlyRpc.validateEndpoint(credentials.endpoint)
    private var cookie: String? = null
    private var daemonMethods: Set<String>? = null
    private var daemonVersion: String? = null
    private val nextId = AtomicInteger(10)

    init {
        require(daemonHostId.matches(Regex("[A-Za-z0-9._:-]{1,128}"))) { tr("common.explicit_deluge_daemon_id_required",
            "Explicit Deluge daemon ID required") }
    }

    private val legacyPriorities: Boolean
        get() = daemonVersion?.substringBefore('.')?.toIntOrNull()?.let { it < 2 } ?: false

    override suspend fun nativeBandwidth(): NativeBandwidth? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val result = call("core.get_config_values", JSONArray().put(JSONArray(DELUGE_GLOBAL_RATE_KEYS)))
            as? JSONObject ?: return null
        if (result.length() != DELUGE_GLOBAL_RATE_KEYS.size) return null
        val download = delugeBandwidthLimit(result.opt(DELUGE_GLOBAL_RATE_KEYS[0])) ?: return null
        val upload = delugeBandwidthLimit(result.opt(DELUGE_GLOBAL_RATE_KEYS[1])) ?: return null
        return NativeBandwidth(download, upload, alternate = null, nativeStepBytes = null)
    }

    /** Deluge does not say how it found a peer. Deluge 1.3 and 2 name the DHT node count differently. */
    override suspend fun peerOrigins(hash: String): io.github.gamesbyian.chunks.model.PeerOrigins? {
        val exact = ClientHashes.requireHash(hash)
        connect()
        val row = call("core.get_torrent_status", JSONArray().put(exact)
            .put(JSONArray(listOf("hash", "pieces", "is_seed", "piece_length", "total_size"))), searchBounded = true)
            as? JSONObject ?: return null
        if (!(row.opt("hash") as? String).equals(exact, ignoreCase = true)) return null
        val session = if ("core.get_session_status" in daemonMethods.orEmpty()) call("core.get_session_status",
            JSONArray().put(JSONArray(listOf("dht_nodes", "dht.dht_nodes")))) as? JSONObject else null
        // A seed leaves its piece states out. Elsewhere state 3 is a piece that passed its check.
        val total = exactWireInteger(row.opt("total_size"))?.takeIf { it >= 0 }
        val size = exactWireInteger(row.opt("piece_length"))?.takeIf { it > 0 }
        val pieces = row.optJSONArray("pieces")?.takeIf { it.length() <= ReportedPieceMap.MAX_PIECES }
        val verified = when {
            row.opt("is_seed") == true -> total
            pieces == null || total == null || size == null -> null
            else -> (0 until pieces.length()).sumOf { index ->
                if (exactWireInteger(pieces.opt(index)) == 3L) minOf(size, total - index * size).coerceAtLeast(0) else 0L }
        }
        return io.github.gamesbyian.chunks.model.PeerOrigins(verifiedBytes = verified,
            dhtNodes = (exactWireInteger(session?.opt("dht.dht_nodes")) ?: exactWireInteger(session?.opt("dht_nodes")))?.takeIf { it >= 0 })
    }

    override suspend fun freeSpaceFor(hash: String): Long? {
        connect()
        if ("core.get_free_space" !in daemonMethods.orEmpty()) return null
        val folder = torrent(hash)?.downloadDirectory ?: return null
        return (call("core.get_free_space", JSONArray().put(ClientHashes.requireDirectory(folder))) as? Number)?.toLong()?.takeIf { it >= 0 }
    }

    override suspend fun session(): ClientSessionInfo {
        connect()
        val dir = (call("core.get_config_value", JSONArray().put("download_location")) as? String)
            ?.takeIf { it.startsWith("/") }
        val methods = daemonMethods.orEmpty()
        val caps = buildSet {
            add(ClientCapability.ADD_STOPPED); add(ClientCapability.ADD_TO_DIRECTORY)
            if ("core.add_torrent_file" in methods) add(ClientCapability.ADD_TORRENT_FILE)
            if ("core.add_torrent_magnet" in methods) add(ClientCapability.ADD_MAGNET)
            if (methods.any { it.startsWith("core.pause_torrent") } &&
                methods.any { it.startsWith("core.resume_torrent") }) add(ClientCapability.START_STOP)
            if ("core.set_torrent_options" in methods) add(ClientCapability.FILE_PRIORITIES)
            if ("core.remove_torrent" in methods) { add(ClientCapability.REMOVE); add(ClientCapability.REMOVE_WITH_DATA) }
            if ("core.move_storage" in methods) add(ClientCapability.SET_LOCATION)
            if ("core.force_recheck" in methods) add(ClientCapability.RECHECK)
            if ("core.get_magnet_uri" in methods) add(ClientCapability.EXPORT_JOB)
        }
        val levels = if (legacyPriorities)
            setOf(ClientFilePriority.SKIP, ClientFilePriority.NORMAL, ClientFilePriority.HIGH)
        else ClientFilePriority.entries.toSet()
        return ClientSessionInfo(kind, daemonVersion ?: "unknown", dir, caps, levels,
            browsesDirectories = "core.get_completion_paths" in methods)
    }

    /** `core.get_completion_paths` with a trailing separator: that folder's non-hidden subfolders. */
    override suspend fun childDirectories(path: String): List<String> {
        val folder = ClientHashes.requireDirectory(path)
        connect()
        if ("core.get_completion_paths" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.this_deluge_cannot_list_folders", "This Deluge cannot list folders"))
        val result = call("core.get_completion_paths", JSONArray().put(JSONObject()
            .put("completion_text", folder.trimEnd('/') + "/").put("show_hidden_files", false))) as? JSONObject
            ?: throw java.io.IOException(tr("rpc.deluge_client.deluge_did_not_report_folders", "Deluge did not report folders"))
        val rows = result.optJSONArray("paths") ?: throw java.io.IOException(tr("rpc.deluge_client.deluge_did_not_report_folders",
            "Deluge did not report folders"))
        return childFolders(folder, (0 until minOf(rows.length(), MAX_CHILD_FOLDERS)).map { rows.opt(it) as? String })
    }

    override suspend fun transferSource(hash: String): ClientAddSource? {
        val exact = ClientHashes.requireHash(hash)
        connect()
        if ("core.get_magnet_uri" !in daemonMethods.orEmpty()) return null
        // A list locator can be a truncated v2 digest, and private is false before metadata.
        // Never turn either observation alone into a transferable public v1 magnet.
        suspend fun read(): Pair<Long, ClientAddSource.Magnet>? {
            val row = readFileRow(exact, listOf("hash", "num_pieces", "time_added", "name", "trackers", "private"),
                searchBounded = true)
            if (row.opt("hash") != exact || row.opt("private") != false ||
                (row.exactFileInteger("num_pieces") ?: 0L) <= 0L) return null
            val added = row.exactFileInteger("time_added")?.takeIf { it > 0 } ?: return null
            val trackers = row.optJSONArray("trackers")?.let { list ->
                (0 until list.length()).mapNotNull { list.optJSONObject(it)?.opt("url") as? String }
            }.orEmpty()
            return added to ClientMagnets.build(exact, row.optString("name"), trackers)
        }
        val before = read() ?: return null
        val magnet = call("core.get_magnet_uri", JSONArray().put(exact), searchBounded = true) as? String ?: return null
        if (!ReviewedQueueRoster.hasOnlyReportedV1Topic(exact, magnet)) return null
        val after = read() ?: return null
        return before.second.takeIf { before.first == after.first && it.uri == after.second.uri }
    }

    override suspend fun provenV1(hashes: List<String>, progress: (Int) -> Unit): Set<String> {
        connect()
        if (!daemonMethods.orEmpty().containsAll(setOf("core.get_magnet_uri", "core.get_torrents_status"))) return emptySet()
        val proven = LinkedHashSet<String>()
        val exact = hashes.map(ClientHashes::requireHash)
        val rows = call("core.get_torrents_status", JSONArray().put(JSONObject().put("id", JSONArray(exact)))
            .put(JSONArray(listOf("num_pieces")))) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.deluge_identities_unavailable",
                "Deluge identities unavailable"))
        exact.forEachIndexed { index, hash ->
            // Until its metadata arrives, a hybrid job added by its v1 hash looks like a plain one.
            val described = (rows.optJSONObject(hash)?.exactFileInteger("num_pieces") ?: 0L) > 0L
            val magnet = if (!described) null else call("core.get_magnet_uri", JSONArray().put(hash), searchBounded = true) as? String
            if (magnet != null && ReviewedQueueRoster.hasOnlyReportedV1Topic(hash, magnet)) proven += hash
            progress(index + 1)
        }
        return proven
    }

    override suspend fun torrents(): List<ClientTorrent> = status(JSONObject())
    override suspend fun liveProgress(hashes: List<String>): List<ClientTorrent> = if (hashes.isEmpty()) emptyList()
        else status(JSONObject().put("id", JSONArray(hashes.map(ClientHashes::requireHash))))

    override suspend fun torrent(hash: String): ClientTorrent? {
        val exact = ClientHashes.requireHash(hash)
        return exactProtocolRow(status(JSONObject().put("id", JSONArray().put(exact))), exact) { it.hash }
    }

    override suspend fun latestTrackerAnnounce(hash: String): LatestTrackerAnnounce? {
        val exact = ClientHashes.requireHash(hash)
        connect()
        val result = call("core.get_torrents_status", JSONArray()
            .put(JSONObject().put("id", JSONArray().put(exact)))
            .put(JSONArray(listOf("tracker_status")))) as? JSONObject ?: return null
        val key = exactProtocolRow(result.keys().asSequence().toList(), exact) { it } ?: return null
        return delugeLatestTrackerAnnounce(result.optJSONObject(key)?.opt("tracker_status"))
    }

    override val reportsLabels: Boolean get() = true

    /** Only while Deluge's Label plugin is on: then every transfer has a `label`, empty for none. */
    override suspend fun assignedLabelValues(hash: String, word: String): List<String>? {
        if (word != "label") return null
        val exact = ClientHashes.requireHash(hash)
        connect()
        val row = readFileRow(exact, listOf("hash", "label"), searchBounded = false)
        if (!(row.opt("hash") as? String).equals(exact, ignoreCase = true)) throw IOException(tr("rpc.deluge_client.deluge_reported_another_transfer",
            "Deluge reported another transfer"))
        val label = row.opt("label") as? String ?: return null
        return listOfNotNull(label.takeIf { it.isNotEmpty() })
    }

    override suspend fun labels(hash: String): List<ClientLabelField>? {
        val values = assignedLabelValues(hash, "label") ?: return null
        val known = call("label.get_labels", JSONArray()) as? JSONArray ?: return null
        return listOf(ClientLabelField("label", single = true, values,
            ClientLabelText.known(ClientLabelText.strings(known)), createdFirst = true, plainNames = true))
    }

    /** A Deluge label can carry its own limits, queue rules and folder, which it applies to a transfer or resets when it is taken off. */
    override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) {
        connect()
        val creates = on && fresh.creates(label)
        for (name in (fresh.values + label).distinct()) {
            if (creates && name == label) continue
            val options = call("label.get_options", JSONArray().put(name)) as? JSONObject
                ?: throw ClientLabelRefusedException(tr("rpc.deluge_client.deluge_did_not_say_what_that_label",
                    "Deluge did not say what that label does, so nothing was changed."))
            if (listOf("apply_max", "apply_queue", "apply_move_completed").any { options.opt(it) != false })
                throw ClientLabelRefusedException(tr("rpc.deluge_client.the_label_also_sets_limits_queue_rules",
                    "The label {name} also sets limits, queue rules or a folder in Deluge. Change it in Deluge.",
                    name))
        }
        if (creates) call("label.add", JSONArray().put(label), mutating = true)
        call("label.set_torrent", JSONArray().put(ClientHashes.requireHash(hash)).put(if (on) label else ""), mutating = true)
    }

    override val sourceKinds: Set<ClientSourceKind> get() = setOf(ClientSourceKind.TRACKER)

    override suspend fun sources(hash: String, kind: ClientSourceKind): ClientSources? {
        if (kind != ClientSourceKind.TRACKER) return null
        val exact = ClientHashes.requireHash(hash)
        connect()
        val row = readFileRow(exact, listOf("hash", "trackers"), searchBounded = false)
        if (!(row.opt("hash") as? String).equals(exact, ignoreCase = true)) throw IOException(tr("rpc.deluge_client.deluge_reported_another_transfer",
            "Deluge reported another transfer"))
        val rows = row.optJSONArray("trackers") ?: return null
        val edits = "core.set_torrent_trackers" in daemonMethods.orEmpty()
        return ClientSourceText.list(ClientSourceText.rows(rows) { value ->
            val tracker = value as? JSONObject ?: throw IOException(tr("rpc.deluge_client.invalid_deluge_tracker_row",
                "Invalid Deluge tracker row"))
            ClientSource(tracker.opt("url") as? String ?: throw IOException(tr("rpc.deluge_client.invalid_deluge_tracker_row",
                "Invalid Deluge tracker row")),
                (tracker.opt("tier") as? Number)?.toInt() ?: throw IOException(tr("rpc.deluge_client.invalid_deluge_tracker_row",
                    "Invalid Deluge tracker row")))
        }, adds = edits, removes = edits, orders = edits)
    }

    override suspend fun orderTrackers(hash: String, tiers: List<List<ClientSource>>) {
        connect()
        val list = JSONArray()
        tiers.forEachIndexed { tier, sources -> sources.forEach { list.put(JSONObject().put("url", it.address).put("tier", tier)) } }
        call("core.set_torrent_trackers", JSONArray().put(ClientHashes.requireHash(hash)).put(list), mutating = true)
    }

    /** Deluge takes only the whole list, so [fresh] is written back with this one difference. */
    override suspend fun changeSource(
        hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?
    ) {
        if (kind != ClientSourceKind.TRACKER) throw ClientRefusedException(tr("rpc.deluge_client.deluge_does_not_report_web_seeds",
            "Deluge does not report web seeds"))
        require((add == null) != (remove == null))
        connect()
        val list = JSONArray()
        fresh.entries.filter { it !== remove }.forEach { list.put(JSONObject().put("url", it.address).put("tier", it.tier ?: 0)) }
        add?.let { list.put(JSONObject().put("url", it).put("tier", (fresh.entries.maxOfOrNull { e -> e.tier ?: 0 } ?: -1) + 1)) }
        if (list.length() != fresh.entries.size + (if (add != null) 1 else -1)) throw ClientRefusedException(tr("rpc.deluge_client.the_tracker_list_changed",
            "The tracker list changed"))
        call("core.set_torrent_trackers", JSONArray().put(ClientHashes.requireHash(hash)).put(list), mutating = true)
    }

    override suspend fun files(hash: String): List<ClientFile> = readFiles(hash, null)

    override suspend fun searchFiles(hash: String, maxFiles: Int): List<ClientFile> {
        require(maxFiles in 1..10_000)
        return readFiles(hash, maxFiles)
    }

    private suspend fun readFiles(hash: String, maxFiles: Int?): List<ClientFile> {
        val exact = ClientHashes.requireHash(hash)
        connect()
        val identityFields = listOf("hash", "num_files")
        val expectedCount = maxFiles?.let { budget ->
            fileRosterCount(readFileRow(exact, identityFields, searchBounded = true), exact).also { count ->
                if (count > budget) throw FileSearchLimitReached()
            }
        }
        val fields = (if (expectedCount == null) emptyList() else identityFields) +
            listOf("files", "file_priorities", "file_progress")
        val row = readFileRow(exact, fields, searchBounded = expectedCount != null)
        val files = row.optJSONArray("files") ?: throw ClientRefusedException(tr("rpc.deluge_client.deluge_does_not_know_this_transfer",
            "Deluge does not know this transfer"))
        if (expectedCount != null && (fileRosterCount(row, exact) != expectedCount ||
                files.length().toLong() != expectedCount))
            throw IOException(tr("rpc.deluge_client.deluge_file_roster_changed_or_was_incomplete",
                "Deluge file roster changed or was incomplete"))
        if (files.length() == 0) return emptyList()
        val priorities = row.optJSONArray("file_priorities") ?: JSONArray()
        if (priorities.length() != files.length()) throw IOException(tr("rpc.deluge_client.inconsistent_deluge_file_priorities",
            "Inconsistent Deluge file priorities"))
        if (maxFiles != null && files.length() > maxFiles) throw FileSearchLimitReached()
        val progress = row.optJSONArray("file_progress")?.takeIf { it.length() == files.length() }
        return exactIndexedFiles(files).map { (index, file) ->
            val size = file.exactFileInteger("size")?.takeIf { it >= 0 }
                ?: throw IOException(tr("rpc.deluge_client.invalid_deluge_file_length", "Invalid Deluge file length"))
            val priority = exactWireInteger(priorities.opt(index))?.takeIf { it in 0L..7L }
                ?: throw IOException(tr("rpc.deluge_client.invalid_deluge_file_priority", "Invalid Deluge file priority"))
            val fraction = exactProgressFraction(progress?.opt(index))
            ClientFile(index, file.exactFilePath("path"), size,
                fraction?.let { (size * it).toLong() },
                fromDeluge(priority.toInt()))
        }
    }

    private suspend fun readFileRow(exact: String, fields: List<String>, searchBounded: Boolean): JSONObject =
        call("core.get_torrent_status", JSONArray().put(exact).put(JSONArray(fields)),
            searchBounded = searchBounded) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.deluge_file_list_unavailable",
                "Deluge file list unavailable"))

    private fun fileRosterCount(row: JSONObject, exact: String): Long {
        if (!(row.opt("hash") as? String).equals(exact, ignoreCase = true))
            throw IOException(tr("rpc.deluge_client.deluge_file_roster_belongs_to_another_transfer",
                "Deluge file roster belongs to another transfer"))
        return row.exactFileInteger("num_files")?.takeIf { it >= 0 }
            ?: throw IOException(tr("rpc.deluge_client.invalid_deluge_file_count", "Invalid Deluge file count"))
    }

    override suspend fun add(request: ClientAddRequest) {
        connect()
        val options = JSONObject().put("add_paused", !request.startNow)
        request.directory?.let { options.put("download_location", it) }
        val result = when (val source = request.source) {
            is ClientAddSource.TorrentFile -> call("core.add_torrent_file", JSONArray()
                .put(source.infoHash + ".torrent")
                .put(Base64.getEncoder().encodeToString(TorrentMetainfoReader.forNewRemoteAdd(source.bytes)))
                .put(options), mutating = true)
            is ClientAddSource.Magnet -> call("core.add_torrent_magnet",
                JSONArray().put(source.uri).put(options), mutating = true)
        }
        if (result == null) throw ClientRefusedException(tr("rpc.deluge_client.deluge_declined_the_add_duplicate_or_invalid",
            "Deluge declined the Add (duplicate or invalid)"))
        val added = (result as? String)?.lowercase()
        if (added != request.source.infoHash) throw ClientWriteUncertainException(tr("rpc.deluge_client.deluge_registered_a_different_identity",
            "Deluge registered a different identity"))
    }

    override suspend fun setStarted(hash: String, started: Boolean) {
        connect()
        val exact = ClientHashes.requireHash(hash)
        val verb = if (started) "resume" else "pause"
        val methods = daemonMethods.orEmpty()
        // Deluge 2 has <verb>_torrents(list) and single-id <verb>_torrent;
        // Deluge 1.3's <verb>_torrent takes a list.
        if ("core.${verb}_torrents" in methods) {
            call("core.${verb}_torrents", JSONArray().put(JSONArray().put(exact)), mutating = true)
        } else if (legacyPriorities) {
            call("core.${verb}_torrent", JSONArray().put(JSONArray().put(exact)), mutating = true)
        } else {
            call("core.${verb}_torrent", JSONArray().put(exact), mutating = true)
        }
    }

    override suspend fun remove(hash: String, deleteData: Boolean) = removeChecked(hash, deleteData) {}

    override suspend fun removeJob(hash: String, beforeWrite: () -> Unit) =
        removeChecked(hash, deleteData = false, beforeWrite = beforeWrite)

    private suspend fun removeChecked(hash: String, deleteData: Boolean, beforeWrite: () -> Unit) {
        connect()
        val removed = call("core.remove_torrent", JSONArray().put(ClientHashes.requireHash(hash)).put(deleteData),
            mutating = true, beforeWrite = beforeWrite)
        when (removed) {
            true -> Unit
            false -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_declined_the_removal", "Deluge declined the removal"))
            else -> throw ClientWriteUncertainException(tr("rpc.deluge_client.deluge_did_not_identify_the_removal_result",
                "Deluge did not identify the removal result"))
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
        // Deluge replaces the whole vector; build it from a fresh read.
        val current = files(exact)
        val positional = current.sortedBy { it.index }
        if (positional.withIndex().any { (index, row) -> row.index != index } ||
            priorities.keys.any { it !in positional.indices } || !validateSnapshot(current)) {
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_file_list_changed_refresh_first",
                "Deluge file list changed; refresh first"))
        }
        val vector = JSONArray()
        positional.forEach { file ->
            vector.put(toDeluge(priorities[file.index] ?: file.priority))
        }
        call("core.set_torrent_options", JSONArray().put(JSONArray().put(exact))
            .put(JSONObject().put("file_priorities", vector)), mutating = true)
    }

    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) {
        if (!moveData) throw ClientRefusedException(tr("rpc.deluge_client.deluge_can_only_change_location_by_moving",
            "Deluge can only change location by moving files"))
        connect()
        call("core.move_storage", JSONArray().put(JSONArray().put(ClientHashes.requireHash(hash)))
            .put(ClientHashes.requireDirectory(directory)), mutating = true)
    }

    override suspend fun reannounce(hash: String) {
        connect()
        call("core.force_reannounce", JSONArray().put(JSONArray().put(ClientHashes.requireHash(hash))), mutating = true)
    }

    override suspend fun addPeer(hash: String, address: String, port: Int) {
        exactPeerEndpoint(address, port)
        connect()
        if ("core.connect_peer" !in daemonMethods.orEmpty()) throw ClientRefusedException(tr("rpc.deluge_client.this_deluge_does_not_take_peers",
            "This Deluge does not take peers"))
        call("core.connect_peer", JSONArray().put(ClientHashes.requireHash(hash)).put(address).put(port), mutating = true)
    }

    override suspend fun connectedPeers(hash: String): List<io.github.gamesbyian.chunks.model.RemoteConnectedPeer> {
        val exact = ClientHashes.requireHash(hash)
        connect()
        val row = call("core.get_torrent_status", JSONArray().put(exact).put(JSONArray().put("hash").put("peers"))) as? JSONObject
        if (row == null || !exact.equals(row.opt("hash") as? String, ignoreCase = true))
            throw IOException(tr("rpc.deluge_client.deluge_did_not_confirm_this_transfer", "Deluge did not confirm this transfer"))
        return delugeConnectedPeers(row)
    }

    override val renamesFiles: Boolean get() = true

    override suspend fun renameProblem(): String? {
        connect()
        return if (daemonMethods.orEmpty().containsAll(listOf("core.glob", "core.rename_files", "core.rename_folder"))) null
            else tr("rpc.deluge_client.this_deluge_does_not_rename_files_for", "This Deluge does not rename files for Chunks")
    }

    private suspend fun pathShown(path: String): Boolean {
        val exact = ClientHashes.requireDirectory(path)
        // Every character that a glob reads as a pattern stands for itself.
        val pattern = exact.map { if (it in "*?[") "[$it]" else it.toString() }.joinToString("")
        val rows = call("core.glob", JSONArray().put(pattern)) as? JSONArray
            ?: throw IOException(tr("rpc.deluge_client.deluge_did_not_report_this_path", "Deluge did not report this path"))
        if (rows.length() == 0) return false
        if (rows.length() != 1 || rows.opt(0) != exact) throw IOException(tr("rpc.deluge_client.deluge_did_not_report_this_path",
            "Deluge did not report this path"))
        return true
    }

    override suspend fun showsOnlyFirst(existing: String, absent: String): Boolean {
        connect()
        return pathShown(existing) && !pathShown(absent)
    }

    override suspend fun rename(hash: String, change: ClientRename) {
        val exact = ClientHashes.requireHash(hash)
        connect()
        if (change.index == null) call("core.rename_folder",
            JSONArray().put(exact).put(change.from + "/").put(change.to + "/"), mutating = true)
        else call("core.rename_files", JSONArray().put(exact)
            .put(JSONArray().put(JSONArray().put(change.index).put(change.to))), mutating = true)
    }

    override suspend fun recheck(hash: String) {
        connect()
        call("core.force_recheck", JSONArray().put(JSONArray().put(ClientHashes.requireHash(hash))), mutating = true)
    }

    private fun toDeluge(p: ClientFilePriority): Int = if (legacyPriorities) when (p) {
        ClientFilePriority.SKIP -> 0
        ClientFilePriority.LOW, ClientFilePriority.NORMAL -> 1
        ClientFilePriority.HIGH -> 2
    } else when (p) {
        ClientFilePriority.SKIP -> 0
        ClientFilePriority.LOW -> 1
        ClientFilePriority.NORMAL -> 4
        ClientFilePriority.HIGH -> 7
    }

    private fun fromDeluge(v: Int): ClientFilePriority = if (legacyPriorities) when (v) {
        0 -> ClientFilePriority.SKIP
        1 -> ClientFilePriority.NORMAL
        else -> ClientFilePriority.HIGH
    } else when (v) {
        0 -> ClientFilePriority.SKIP
        in 1..3 -> ClientFilePriority.LOW
        in 5..7 -> ClientFilePriority.HIGH
        else -> ClientFilePriority.NORMAL
    }

    /** The own limits of one v1 transfer. [review] is the one being changed: a running one stays readable when its run state moves. */
    suspend fun transferLimits(hash: String, review: ClientTransferLimits? = null): ClientTransferLimits {
        val exact = ClientHashes.requireHash(hash)
        requireDedicatedQueueHost(delugeTransferSettingsVersions)
        require("core.set_torrent_options" in daemonMethods.orEmpty())
        val generation = admissionGeneration
        var running = review?.running
        suspend fun read(): ClientTransferLimits {
            val fields = listOf("hash", "state", "total_size", "time_added", "save_path",
                "max_download_speed", "max_upload_speed", "max_connections", "max_upload_slots",
                "is_finished", "num_pieces", "total_wanted", "prioritize_first_last_pieces", "sequential_download", "file_priorities")
            val row = readFileRow(exact, fields, searchBounded = true)
            require(row.opt("hash") == exact && row.opt("state") in LIMIT_STATES)
            val active = running ?: (row.opt("state") != "Paused").also { running = it }
            require(active || row.opt("state") == "Paused")
            val values = listOf("download", "upload").associateWith { direction ->
                val raw = row.opt("max_${direction}_speed")
                val rate = requireNotNull(delugeBandwidthLimit(raw))
                require(rate.bytesPerSecond > 0 || (raw as Number).toDouble() == -1.0)
                rate.bytesPerSecond
            }
            val total = requireNotNull(row.exactFileInteger("total_size"))
            val wanted = row.exactFileInteger("total_wanted")
            val orderable = !active && row.opt("is_finished") == false && (row.exactFileInteger("num_pieces") ?: 0L) > 1L &&
                wanted != null && wanted in 1..total
            val sequential = row.opt("sequential_download") as? Boolean
            val edges = row.opt("prioritize_first_last_pieces") as? Boolean
            val normal = row.optJSONArray("file_priorities")?.takeIf { files ->
                files.length() in 1..1024 && (0 until files.length()).all { exactWireInteger(files.opt(it)) == 4L }
            }
            return ClientTransferLimits(generation, exact, requireNotNull(row.exactFileInteger("time_added")),
                row.opt("save_path") as String, total, values,
                counts = buildMap {
                    fun count(key: String) = row.exactFileInteger(key)?.takeIf { it == -1L || it in 1..ClientNetworkEditor.MAX_PEERS }
                    count("max_connections")?.let { put("peers", it) }
                    count("max_upload_slots")?.let { put("upload-slots", it) }
                },
                normalFiles = normal?.length()?.takeIf { orderable && wanted == total },
                edgeFlag = edges.takeIf { !active },
                settingsVersion = daemonVersion, running = active,
                sequentialFlag = sequential?.takeIf { orderable })
        }
        val before = read()
        val magnet = call("core.get_magnet_uri", JSONArray().put(exact), searchBounded = true) as String
        require(ReviewedQueueRoster.hasOnlyReportedV1Topic(exact, magnet) && read() == before)
        requireDedicatedQueueHost(delugeTransferSettingsVersions)
        require(admissionGeneration === generation)
        return before
    }

    suspend fun changeTransferLimit(before: ClientTransferLimits, field: String, target: Long) =
        before.change(field, target, { transferLimits(before.hash, before) }) { dispatch ->
            val option = when (field) {
                "first-last" -> JSONObject().put("prioritize_first_last_pieces", target == 1L)
                "sequential" -> JSONObject().put("sequential_download", target == 1L)
                "peers" -> JSONObject().put("max_connections", target)
                "upload-slots" -> JSONObject().put("max_upload_slots", target)
                else -> JSONObject().put("max_${field}_speed", if (target == 0L) -1.0 else (target / 1024).toDouble())
            }
            call("core.set_torrent_options", JSONArray().put(JSONArray().put(before.hash))
                .put(option), mutating = true, reauthenticate = false) {
                require(admissionGeneration === before.generation)
                dispatch()
            }
        }

    // Deluge's per-torrent max_upload_speed is KiB/s (a float; -1 = unlimited),
    // set with core.set_torrent_options. 1024-byte steps are stored exactly.
    override suspend fun uploadCapStepBytes(): Long? {
        connect()
        return 1024L.takeIf { "core.set_torrent_options" in daemonMethods.orEmpty() }
    }

    override suspend fun uploadCapBytesPerSecond(hash: String): Long? {
        val exact = ClientHashes.requireHash(hash)
        connect()
        val result = call("core.get_torrents_status",
            JSONArray().put(JSONObject().put("id", JSONArray().put(exact))).put(JSONArray().put("max_upload_speed"))) as? JSONObject
            ?: return null
        if (result.length() != 1) return null
        val row = result.keys().asSequence().firstOrNull { it.equals(exact, ignoreCase = true) }
            ?.let(result::getJSONObject) ?: return null
        return delugeBandwidthLimit(row.opt("max_upload_speed"))?.bytesPerSecond
    }

    private fun delugeBandwidthLimit(value: Any?): NativeBandwidth.Limit? {
        val kib = value as? Number ?: return null
        // Deluge expresses limits in KiB/s, including fractional values.
        // Do not round an inexact read into a false confirmation of a write.
        val decimal = kib.toString().toBigDecimalOrNull() ?: return null
        // Bound exponent/scale before multiplication and exact integer conversion.
        // A KiB fraction representing whole bytes needs at most ten decimal places.
        if (decimal.scale() !in -40..40) return null
        if (decimal.compareTo(BigDecimal.valueOf(-1L)) == 0 || decimal.signum() == 0)
            return NativeBandwidth.Limit(false, 0L, decimal.toLong())
        if (decimal.signum() < 0) return null
        return try {
            NativeBandwidth.Limit(true, decimal.multiply(BigDecimal.valueOf(1024L)).longValueExact())
        } catch (_: ArithmeticException) { null }
    }

    /**
     * The stop-at-ratio limit and whether the daemon then removes the torrent. Deluge's other ratio
     * and time keys rotate its queue rather than stop seeding, so they are not presented as limits.
     */
    override suspend fun nativeSeedingLimits(): NativeSeedingLimits? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val keys = listOf("stop_seed_at_ratio", "stop_seed_ratio", "remove_seed_at_ratio")
        val result = call("core.get_config_values", JSONArray().put(JSONArray(keys))) as? JSONObject ?: return null
        if (result.length() != keys.size) return null
        val ratio = exactWireDecimal(result.opt("stop_seed_ratio"))?.takeIf { it.signum() >= 0 } ?: return null
        val removes = result.opt("remove_seed_at_ratio") as? Boolean ?: return null
        return NativeSeedingLimits(
            NativeSeedingLimits.Ratio(result.opt("stop_seed_at_ratio") as? Boolean ?: return null, ratio),
            null, null, if (removes) SeedLimitAction.REMOVE_JOB else SeedLimitAction.STOP, storesDisabledLimits = true)
    }

    /** Download defaults from one exact daemon config read; Deluge has no partial-file suffix. */
    override suspend fun nativeDownloads(): NativeDownloads? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val keys = listOf("download_location", "move_completed", "move_completed_path", "add_paused", "pre_allocate_storage",
            "queue_new_to_top")
        val result = call("core.get_config_values", JSONArray().put(JSONArray(keys))) as? JSONObject ?: return null
        val expected = if (result.has("queue_new_to_top")) keys else keys.dropLast(1)
        if (result.length() != expected.size || !expected.all(result::has)) return null
        fun flag(key: String) = result.opt(key) as? Boolean
        fun path(key: String) = (result.opt(key) as? String)?.takeIf { it.startsWith("/") && it.length <= 4096 }
        return NativeDownloads(
            path("download_location"),
            path("move_completed_path")?.let { dir -> flag("move_completed")?.let { NativeDownloads.Directory(it, dir) } },
            flag("add_paused") ?: return null,
            flag("pre_allocate_storage") ?: return null,
            null, flag("queue_new_to_top"))
    }

    /** One `core.set_config` of exactly one download-default switch. */
    override suspend fun setNativeDownloads(reviewed: NativeDownloads, field: DownloadsField, on: Boolean) {
        val key = when (field) {
            DownloadsField.ADD_PAUSED -> "add_paused"
            DownloadsField.PREALLOCATE -> "pre_allocate_storage"
            DownloadsField.QUEUE_NEW_FIRST -> if (reviewed.queueNewFirst != null) "queue_new_to_top"
                else throw ClientRefusedException(tr("rpc.deluge_client.deluge_did_not_report_its_queue_default",
                    "Deluge did not report its queue default"))
            DownloadsField.PARTIAL_SUFFIX -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_partial_file_suffix",
                "Deluge has no partial-file suffix"))
        }
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_download_defaults",
                "Deluge cannot change its download defaults"))
        call("core.set_config", JSONArray().put(JSONObject().put(key, on)), mutating = true, reauthenticate = false)
    }

    override suspend fun setNativeDefaultDirectory(reviewed: NativeDownloads, directory: String) {
        val folder = ClientHashes.requireDirectory(directory)
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_download_defaults",
                "Deluge cannot change its download defaults"))
        call("core.set_config", JSONArray().put(JSONObject().put("download_location", folder)),
            mutating = true, reauthenticate = false)
    }

    /** Deluge copies this into each torrent as it is added, so transfers already there keep theirs. */
    override suspend fun setNativeSecondDirectory(reviewed: NativeDownloads, target: NativeDownloads.Directory) {
        val folder = ClientHashes.requireDirectory(target.path)
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_download_defaults",
                "Deluge cannot change its download defaults"))
        call("core.set_config", JSONArray().put(JSONObject().put("move_completed", target.enabled)
            .put("move_completed_path", folder)), mutating = true, reauthenticate = false)
    }

    /** Network settings from one exact daemon config read (-1 peers = unlimited; `utpex` is PeX). */
    override suspend fun nativeNetwork(): NativeNetwork? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val keys = listOf("listen_ports", "enc_in_policy", "dht", "utpex", "lsd", "upnp",
            "max_connections_global", "max_connections_per_torrent",
            "max_upload_slots_global", "max_upload_slots_per_torrent", "max_connections_per_second")
        val result = call("core.get_config_values", JSONArray().put(JSONArray(keys))) as? JSONObject ?: return null
        if (result.length() != keys.size) return null
        fun flag(key: String) = result.opt(key) as? Boolean
        fun peers(key: String): NativeNetwork.Limit? = exactWireInteger(result.opt(key))
            ?.takeIf { it == -1L || it in 1..Int.MAX_VALUE.toLong() }?.let { NativeNetwork.Limit(it > 0, it) }
        val ports = result.optJSONArray("listen_ports")
        val port = ports?.takeIf { it.length() == 2 }?.let { exactWireInteger(it.opt(0)) }
            ?.takeIf { it == exactWireInteger(ports.opt(1)) && it in 0..65_535 }
        return NativeNetwork(port,
            encryptionOf(result.opt("enc_in_policy")),
            flag("dht") ?: return null, flag("utpex") ?: return null, flag("lsd") ?: return null,
            flag("upnp") ?: return null,
            peers("max_connections_global") ?: return null, peers("max_connections_per_torrent") ?: return null,
            unlimitedPeersExpressible = true,
            uploadSlotsGlobal = peers("max_upload_slots_global") ?: return null,
            uploadSlotsPerTorrent = peers("max_upload_slots_per_torrent") ?: return null,
            attemptsPerSecond = peers("max_connections_per_second")?.takeIf { it.count in 1L..100L })
    }

    /**
     * `cache_size` (16 KiB blocks) and `cache_expiry` (seconds) from one exact config read. libtorrent 2
     * removed its disk cache and ignores both, so with a 2.x engine, or one whose version cannot be
     * confirmed, they are reported with the reason and never offered for change.
     */
    override suspend fun nativeDiskCache(): NativeDiskCache? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val keys = listOf("cache_size", "cache_expiry")
        val result = call("core.get_config_values", JSONArray().put(JSONArray(keys))) as? JSONObject ?: return null
        if (result.length() != keys.size) return null
        val blocks = exactWireInteger(result.opt("cache_size"))?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
        val expiry = exactWireInteger(result.opt("cache_expiry"))?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
        val engine = if ("core.get_libtorrent_version" in daemonMethods.orEmpty())
            call("core.get_libtorrent_version", JSONArray()) as? String else null
        val ignored = when (engine?.takeIf { it.matches(Regex("[12]([.][0-9]{1,6}){2,3}")) }?.first()) {
            '1' -> null
            '2' -> tr("rpc.deluge_client.deluge_runs_libtorrent_which_ignores_these_cache",
                "Deluge runs libtorrent {engine}, which ignores these cache settings",
                engine)
            else -> tr("rpc.deluge_client.could_not_confirm_whether_this_deluges_libtorrent",
                "Could not confirm whether this Deluge's libtorrent applies its cache settings")
        }
        return NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to blocks * 16, DiskCacheField.CACHE_EXPIRY to expiry),
            sizeStepKiB = 16, cacheIgnoredReason = ignored)
    }

    /** One `core.set_config` of exactly one cache key; only offered on a confirmed libtorrent 1.x engine. */
    override suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) {
        reviewed.cacheIgnoredReason?.let { throw ClientRefusedException(it) }
        val value = (target as? DiskCacheTarget.Value)?.value ?: throw ClientRefusedException(tr("common.choose_a_number",
            "Choose a number"))
        val config = when (field) {
            DiskCacheField.CACHE_SIZE -> JSONObject().put("cache_size", value / 16)
            DiskCacheField.CACHE_EXPIRY -> JSONObject().put("cache_expiry", value)
            else -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_such_disk_setting", "Deluge has no such disk setting"))
        }
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_cache_settings",
                "Deluge cannot change its cache settings"))
        call("core.set_config", JSONArray().put(config), mutating = true, reauthenticate = false)
    }

    private suspend fun plugins(method: String): Set<String>? =
        (call(method, JSONArray()) as? JSONArray)?.let { names -> (0 until names.length()).mapNotNull { names.opt(it) as? String }.toSet() }

    suspend fun weekSchedule(): DelugeWeekSchedule? {
        connect()
        if (!daemonMethods.orEmpty().containsAll(setOf("core.get_enabled_plugins", "core.get_available_plugins"))) return null
        val enabled = plugins("core.get_enabled_plugins") ?: throw IOException(tr("rpc.deluge_client.deluge_did_not_report_its_plugins",
            "Deluge did not report its plugins"))
        if (DelugeWeekSchedule.PLUGIN !in enabled) return DelugeWeekSchedule(null, null)
            .takeIf { DelugeWeekSchedule.PLUGIN in plugins("core.get_available_plugins").orEmpty() }
        val config = call("scheduler.get_config", JSONArray()) as? JSONObject
        return config?.let(DelugeWeekSchedule::parse) ?: throw IOException(tr("rpc.deluge_client.deluge_reported_an_unreadable_schedule",
            "Deluge reported an unreadable schedule"))
    }

    suspend fun weekScheduleNow(): DelugeWeekSchedule.Mode? {
        connect()
        return when (call("scheduler.get_state", JSONArray())) {
            "Green" -> DelugeWeekSchedule.Mode.NORMAL
            "Yellow" -> DelugeWeekSchedule.Mode.SLOW
            "Red" -> DelugeWeekSchedule.Mode.STOPPED
            else -> null
        }
    }

    /** One plugin switch, or one `scheduler.set_config` of exactly one key. */
    suspend fun setWeekSchedule(field: DelugeScheduleField, target: DelugeScheduleTarget) {
        connect()
        if (field == DelugeScheduleField.PLUGIN) {
            val on = (target as? DelugeScheduleTarget.Plugin)?.on ?: throw ClientRefusedException(tr("common.choose_on_or_off",
                "Choose on or off"))
            val method = if (on) "core.enable_plugin" else "core.disable_plugin"
            if (method !in daemonMethods.orEmpty()) throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_plugins",
                "Deluge cannot change its plugins"))
            call(method, JSONArray().put(DelugeWeekSchedule.PLUGIN), mutating = true, reauthenticate = false)
            return
        }
        val (key, value) = when (field) {
            DelugeScheduleField.HOURS -> "button_state" to DelugeWeekSchedule.wire((target as? DelugeScheduleTarget.Hours)?.hours
                ?: throw ClientRefusedException(tr("common.choose_the_days_and_hours", "Choose the days and hours")))
            else -> (if (field == DelugeScheduleField.SLOW_DOWN) "low_down" else "low_up") to
                ((target as? DelugeScheduleTarget.Limit) ?: throw ClientRefusedException(tr("common.choose_a_limit", "Choose a limit"))).let { it.kib ?: -1L }
        }
        call("scheduler.set_config", JSONArray().put(JSONObject().put(key, value)), mutating = true, reauthenticate = false)
    }

    private fun encryptionOf(policy: Any?) = when (exactWireInteger(policy)) {
        0L -> NativeNetwork.Encryption.REQUIRED
        1L -> NativeNetwork.Encryption.PREFERRED
        2L -> NativeNetwork.Encryption.DISABLED
        else -> NativeNetwork.Encryption.UNKNOWN
    }

    suspend fun advancedValues(): ClientAdvancedSettings? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val reply = call("core.get_config_values", JSONArray().put(JSONArray(AdvancedSetting.deluge.map { it.key }))) as? JSONObject ?: return null
        return ClientAdvancedSettings(AdvancedSetting.read(AdvancedSetting.deluge, reply))
    }

    suspend fun setAdvanced(setting: AdvancedSetting, value: Any) {
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty() || setting !in AdvancedSetting.deluge || !setting.accepts(value))
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_that_setting", "Deluge cannot change that setting"))
        call("core.set_config", JSONArray().put(JSONObject().put(setting.key, value)), mutating = true, reauthenticate = false)
    }

    suspend fun peerBinding(): ClientPeerBinding? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val result = call("core.get_config_values", JSONArray().put(JSONArray(listOf("listen_ports", "random_port", "enc_in_policy",
            "enc_out_policy", "listen_interface", "outgoing_interface")))) as? JSONObject ?: return null
        val ports = result.optJSONArray("listen_ports")?.takeIf { it.length() == 2 } ?: return null
        fun port(index: Int) = exactWireInteger(ports.opt(index))?.takeIf { it in 0..65_535 }
        val incoming = encryptionOf(result.opt("enc_in_policy"))
        // Deluge 1.3 has no outgoing interface. It then answers with null for that key.
        return ClientPeerBinding((port(0) ?: return null)..(port(1) ?: return null), result.opt("random_port") as? Boolean, randomIsNow = true,
            incoming.takeIf { it == encryptionOf(result.opt("enc_out_policy")) } ?: NativeNetwork.Encryption.UNKNOWN,
            listOf(NativeNetwork.Encryption.REQUIRED, NativeNetwork.Encryption.PREFERRED, NativeNetwork.Encryption.DISABLED),
            listenOn = result.opt("listen_interface") as? String, connectFrom = result.opt("outgoing_interface") as? String)
            .now(openPort = if ("core.get_listen_port" in daemonMethods.orEmpty())
                exactWireInteger(call("core.get_listen_port", JSONArray()))?.takeIf { it in 0..65_535 } else null)
    }

    /** One `core.set_config` of one setting. Deluge keeps a port as a range, and encryption as one rule for each direction. */
    suspend fun setPeerBinding(field: PeerBindingField, target: PeerBindingTarget) {
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty()) throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_settings",
            "Deluge cannot change its settings"))
        val change = JSONObject()
        when {
            field == PeerBindingField.PORT && target is PeerBindingTarget.Port ->
                change.put("listen_ports", JSONArray().put(target.port).put(target.port))
            field == PeerBindingField.RANDOM && target is PeerBindingTarget.Switch -> change.put("random_port", target.on)
            field == PeerBindingField.ENCRYPTION && target is PeerBindingTarget.Rule -> {
                val policy = when (target.encryption) {
                    NativeNetwork.Encryption.REQUIRED -> 0
                    NativeNetwork.Encryption.PREFERRED -> 1
                    NativeNetwork.Encryption.DISABLED -> 2
                    else -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_such_encryption_rule",
                        "Deluge has no such encryption rule"))
                }
                change.put("enc_in_policy", policy).put("enc_out_policy", policy)
            }
            field == PeerBindingField.LISTEN_ON && target is PeerBindingTarget.Place -> change.put("listen_interface", target.value)
            field == PeerBindingField.CONNECT_FROM && target is PeerBindingTarget.Place -> change.put("outgoing_interface", target.value)
            else -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_such_setting", "Deluge has no such setting"))
        }
        call("core.set_config", JSONArray().put(change), mutating = true, reauthenticate = false)
    }

    /** Deluge's bundled Blocklist plugin, or null when this Deluge does not have it. */
    suspend fun peerFilter(): ClientPeerFilter? {
        connect()
        if (!daemonMethods.orEmpty().containsAll(setOf("core.get_enabled_plugins", "core.get_available_plugins"))) return null
        val enabled = plugins("core.get_enabled_plugins") ?: throw IOException(tr("rpc.deluge_client.deluge_did_not_report_its_plugins",
            "Deluge did not report its plugins"))
        if (ClientPeerFilter.PLUGIN !in enabled) return ClientPeerFilter(false, null, sourceIsFile = false)
            .takeIf { ClientPeerFilter.PLUGIN in plugins("core.get_available_plugins").orEmpty() }
        val config = call("blocklist.get_config", JSONArray()) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.deluge_reported_no_list_settings",
            "Deluge reported no list settings"))
        val status = call("blocklist.get_status", JSONArray()) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.deluge_reported_no_list_state",
            "Deluge reported no list state"))
        return ClientPeerFilter(true, config.opt("url") as? String ?: "", sourceIsFile = false,
            onStart = config.opt("load_on_start") as? Boolean, updates = true)
            .loaded(exactWireInteger(status.opt("num_blocked"))?.takeIf { it >= 0 },
                (config.opt("last_update") as? Number)?.toDouble()?.takeIf { it.isFinite() })
    }

    /** One plugin switch, or one `blocklist.set_config` of exactly one key. */
    suspend fun setPeerFilter(field: PeerFilterField, target: PeerFilterTarget) {
        connect()
        if (field == PeerFilterField.ON && target is PeerFilterTarget.Switch) {
            val method = if (target.on) "core.enable_plugin" else "core.disable_plugin"
            if (method !in daemonMethods.orEmpty()) throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_plugins",
                "Deluge cannot change its plugins"))
            call(method, JSONArray().put(ClientPeerFilter.PLUGIN), mutating = true, reauthenticate = false)
            return
        }
        val change = JSONObject()
        when {
            field == PeerFilterField.SOURCE && target is PeerFilterTarget.Source -> change.put("url", target.value)
            field == PeerFilterField.ON_START && target is PeerFilterTarget.Switch -> change.put("load_on_start", target.on)
            else -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_such_setting", "Deluge has no such setting"))
        }
        call("blocklist.set_config", JSONArray().put(change), mutating = true, reauthenticate = false)
    }

    /** Deluge answers the same when the download failed. Only its own time of the last good download then stays as it was. */
    suspend fun updatePeerFilter(reviewed: ClientPeerFilter): (ClientPeerFilter) -> Boolean {
        connect()
        val before = peerFilter()?.loadedAt ?: 0.0
        call("blocklist.check_import", JSONArray().put(true), mutating = true, reauthenticate = false)
        return { (it.loadedAt ?: 0.0) > before }
    }

    /** One `core.set_config` of exactly one network key. */
    override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
        if (field == NetworkField.ATTEMPTS_PER_SECOND && ClientNetworkEditor.representable(reviewed, field, target) != null)
            throw ClientRefusedException(tr("common.unsupported_connection_attempt_rate", "Unsupported connection attempt rate"))
        val key = when (field) {
            NetworkField.DHT -> "dht"
            NetworkField.PEX -> "utpex"
            NetworkField.LSD -> "lsd"
            NetworkField.PORT_FORWARDING -> "upnp"
            NetworkField.GLOBAL_UPLOAD_CEILING, NetworkField.GLOBAL_DOWNLOAD_CEILING,
            NetworkField.MIN_UPLOAD_SLOTS, NetworkField.MIN_DOWNLOAD_SLOTS,
            NetworkField.NORMAL_MINIMUM, NetworkField.SEED_MINIMUM, NetworkField.SEED_PEERS, NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> throw ClientRefusedException(tr("common.rtorrent_default_only",
                "rTorrent default only"))
            NetworkField.PEERS_GLOBAL -> "max_connections_global"
            NetworkField.PEERS_PER_TORRENT -> "max_connections_per_torrent"
            NetworkField.ATTEMPTS_PER_SECOND -> "max_connections_per_second"
            NetworkField.UPLOAD_SLOTS_GLOBAL -> "max_upload_slots_global"
            NetworkField.UPLOAD_SLOTS_PER_TORRENT -> "max_upload_slots_per_torrent"
        }
        val config = JSONObject()
        when (target) {
            is NetworkTarget.Switch -> config.put(key, target.on)
            NetworkTarget.Inherit -> throw ClientRefusedException(tr("common.no_inherited_peer_limit_here", "No inherited peer limit here"))
            NetworkTarget.Unlimited -> config.put(key, -1)
            is NetworkTarget.Count -> config.put(key, target.count.takeIf { it in 1..Int.MAX_VALUE.toLong() }
                ?: throw ClientRefusedException(tr("rpc.deluge_client.invalid_deluge_limit", "Invalid Deluge limit")))
        }
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_network_settings",
                "Deluge cannot change its network settings"))
        call("core.set_config", JSONArray().put(config), mutating = true)
    }

    /** One `core.set_config` of only the changed stop-at-ratio keys. */
    override suspend fun setNativeSeedingLimit(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) {
        if (target.keepOff && ClientSeedingLimitEditor.representable(reviewed, field, target) != null)
            throw ClientRefusedException(tr("common.review_this_inactive_seeding_limit_again", "Review this inactive seeding limit again"))
        val current = reviewed.ratio?.takeIf { field == SeedingLimitField.RATIO }
            ?: throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_only_a_ratio_limit", "Deluge has only a ratio limit"))
        val config = JSONObject()
        when (target) {
            SeedingLimitTarget.Off -> config.put("stop_seed_at_ratio", false)
            is SeedingLimitTarget.Ratio -> {
                config.put("stop_seed_ratio", target.value.toDouble())
                if (!current.enabled && !target.keepOff) config.put("stop_seed_at_ratio", true)
            }
            else -> throw ClientRefusedException(tr("common.choose_a_ratio", "Choose a ratio"))
        }
        val generation = admissionGeneration
        connect()
        if (generation !== admissionGeneration || "core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.review_the_selected_deluge_daemon_and_seeding",
                "Review the selected Deluge daemon and seeding limits again"))
        // A new session must recheck the action at the limit before any write.
        call("core.set_config", JSONArray().put(config), mutating = true, reauthenticate = false)
    }

    /** Activity evidence for a daemon-wide setting. No per-transfer authority is inferred. */
    suspend fun queueLimitActivity(): DelugeQueueActivity {
        connect()
        if ("core.get_torrents_status" !in daemonMethods.orEmpty())
            throw IOException(tr("rpc.deluge_client.deluge_activity_read_unavailable", "Deluge activity read unavailable"))
        val fields = JSONArray(listOf("name", "queue", "state", "is_auto_managed", "is_finished", "time_added"))
        val rows = call("core.get_torrents_status", JSONArray().put(JSONObject()).put(fields),
            searchBounded = true) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.deluge_activity_unavailable",
                "Deluge activity unavailable"))
        return DelugeQueueActivity.read(rows)
    }

    override val portTestService = "deluge-torrent.org"

    /** Deluge answers null when its own request to the service failed. */
    override suspend fun testIncomingPort(): ClientPortTest? {
        connect()
        if (!daemonMethods.orEmpty().containsAll(setOf("core.get_listen_port", "core.test_listen_port"))) return null
        suspend fun port() = exactWireInteger(call("core.get_listen_port", JSONArray()))
            ?.takeIf { it in 1..65535 }?.toInt()
        val before = port() ?: return null
        val open = call("core.test_listen_port", JSONArray()) as? Boolean ?: return null
        return if (port() == before) ClientPortTest(open, before) else null
    }

    /** The daemon's session payload counters; they restart with the daemon. */
    override suspend fun trafficTotals(): ClientTrafficTotals? {
        connect()
        if ("core.get_session_status" !in daemonMethods.orEmpty()) return null
        val result = call("core.get_session_status", JSONArray().put(JSONArray(listOf(DELUGE_PAYLOAD_DOWN, DELUGE_PAYLOAD_UP))))
            as? JSONObject ?: return null
        val down = exactWireInteger(result.opt(DELUGE_PAYLOAD_DOWN))?.takeIf { it >= 0 } ?: return null
        val up = exactWireInteger(result.opt(DELUGE_PAYLOAD_UP))?.takeIf { it >= 0 } ?: return null
        return ClientTrafficTotals(down, up, ClientTrafficTotals.Scope.SESSION)
    }

    /** The three active limits from one exact daemon config read (-1 = unlimited). */
    override suspend fun nativeQueue(): NativeQueue? {
        connect()
        if ("core.get_config_values" !in daemonMethods.orEmpty()) return null
        val result = call("core.get_config_values", JSONArray().put(JSONArray(DELUGE_QUEUE_KEYS + DELUGE_SLOW)))
            as? JSONObject ?: return null
        if (result.keys().asSequence().any { it !in DELUGE_QUEUE_KEYS && it != DELUGE_SLOW }) return null
        fun limit(key: String): NativeQueue.Limit? = exactWireInteger(result.opt(key))
            ?.takeIf { it in -1..Int.MAX_VALUE.toLong() }?.let { NativeQueue.Limit(it >= 0, it) }
        return NativeQueue(null, limit(DELUGE_QUEUE_KEYS[0]) ?: return null,
            limit(DELUGE_QUEUE_KEYS[1]) ?: return null, limit(DELUGE_QUEUE_KEYS[2]) ?: return null,
            exemptSlow = result.opt(DELUGE_SLOW) as? Boolean)
    }

    /** One `core.set_config` of one slot count or the slow-transfer exemption. */
    override suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) {
        val key = when (field) {
            QueueField.DOWNLOADS -> DELUGE_QUEUE_KEYS[0]
            QueueField.SEEDS -> DELUGE_QUEUE_KEYS[1]
            QueueField.TOTAL -> DELUGE_QUEUE_KEYS[2]
            QueueField.EXEMPT_SLOW -> DELUGE_SLOW
            QueueField.QUEUEING -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_queueing_switch",
                "Deluge has no queueing switch"))
            QueueField.SLOW_DOWNLOAD, QueueField.SLOW_UPLOAD, QueueField.SLOW_SECONDS -> throw ClientRefusedException(tr("common.qbittorrent_setting_only",
                "qBittorrent setting only"))
            QueueField.STALLED_MINUTES -> throw ClientRefusedException(tr("common.transmission_setting_only", "Transmission setting only"))
            QueueField.CHECKING -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_checking_limit",
                "Deluge has no checking limit"))
        }
        val value: Any = if (field == QueueField.EXEMPT_SLOW) {
            if (reviewed.exemptSlow == null || target !is QueueTarget.Switch)
                throw ClientRefusedException(tr("common.review_the_slow_torrent_setting_first", "Review the slow torrent setting first"))
            target.on
        } else when (target) {
            QueueTarget.Unlimited -> -1L
            is QueueTarget.Slots -> target.count.takeIf { it in 0..Int.MAX_VALUE.toLong() }
                ?: throw ClientRefusedException(tr("rpc.deluge_client.invalid_deluge_active_limit", "Invalid Deluge active limit"))
            is QueueTarget.StoredSlots, is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> throw ClientRefusedException(tr("common.choose_a_number_of_transfers",
                "Choose a number of transfers"))
        }
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_queue_limits",
                "Deluge cannot change its queue limits"))
        call("core.set_config", JSONArray().put(JSONObject().put(key, value)), mutating = true)
    }

    /** One `core.set_config` of exactly one global rate key, in KiB/s (-1 = unlimited). */
    override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
        val key = when (field) {
            BandwidthField.DOWNLOAD -> DELUGE_GLOBAL_RATE_KEYS[0]
            BandwidthField.UPLOAD -> DELUGE_GLOBAL_RATE_KEYS[1]
            else -> throw ClientRefusedException(tr("rpc.deluge_client.deluge_has_no_alternative_limits",
                "Deluge has no alternative limits"))
        }
        val kib = when (target) {
            is BandwidthTarget.Stored -> throw ClientRefusedException(tr("common.no_separate_saved_rate", "No separate saved rate"))
            BandwidthTarget.Unlimited -> -1.0
            is BandwidthTarget.Limit -> target.bytesPerSecond.takeIf { it > 0 && it % 1024L == 0L }
                ?.let { (it / 1024L).toDouble() }
                ?: throw ClientRefusedException(tr("rpc.deluge_client.deluge_limits_are_set_in_whole_kib",
                    "Deluge limits are set in whole KiB/s here"))
        }
        connect()
        if ("core.set_config" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_change_its_global_limits",
                "Deluge cannot change its global limits"))
        call("core.set_config", JSONArray().put(JSONObject().put(key, kib)), mutating = true)
    }

    override suspend fun setUploadCapBytesPerSecond(hash: String, bytesPerSecond: Long) {
        require(bytesPerSecond > 0 && bytesPerSecond % 1024L == 0L)
        connect()
        if ("core.set_torrent_options" !in daemonMethods.orEmpty())
            throw ClientRefusedException(tr("rpc.deluge_client.deluge_cannot_set_a_per_torrent_upload",
                "Deluge cannot set a per-torrent upload limit"))
        call("core.set_torrent_options", JSONArray().put(JSONArray().put(ClientHashes.requireHash(hash)))
            .put(JSONObject().put("max_upload_speed", (bytesPerSecond / 1024L).toDouble())), mutating = true)
    }

    override suspend fun seedingFacts(hash: String): ClientSeedingFacts? {
        val exact = ClientHashes.requireHash(hash)
        connect()
        suspend fun row(keys: List<String>): JSONObject? {
            val result = call("core.get_torrents_status",
                JSONArray().put(JSONObject().put("id", JSONArray().put(exact))).put(JSONArray(keys))) as? JSONObject
                ?: throw IOException(tr("rpc.deluge_client.deluge_seeding_facts_unavailable", "Deluge seeding facts unavailable"))
            return exactProtocolRow(result.keys().asSequence().toList(), exact) { it }?.let(result::getJSONObject)
        }
        val r = row(listOf("total_uploaded", "all_time_download", "seeding_time", "state", "is_finished", "private",
            "num_pieces")) ?: return null
        // Deluge reports private False and zero pieces until it has metadata; every real torrent has a piece.
        val pending = if (r.has("num_pieces")) (exactWireInteger(r.opt("num_pieces")) ?: 0L) <= 0 else null
        val private = if (pending == true) null else r.opt("private") as? Boolean
        val trackers = if (private == false) row(listOf("trackers", "private"))?.let { t ->
            if ((t.opt("private") as? Boolean) != false) null
            else t.optJSONArray("trackers")?.let { a ->
                (0 until a.length()).mapNotNull { (a.optJSONObject(it)?.opt("url") as? String)?.takeIf(String::isNotBlank) }
            }
        } else null
        // A private transfer's tracker hosts only, re-checked as still private after the read.
        val privateHosts = if (private == true) row(listOf("trackers", "private"))?.let { t ->
            if ((t.opt("private") as? Boolean) != true) null
            else t.optJSONArray("trackers")?.let { a ->
                trackerHostsOnly((0 until a.length()).mapNotNull { a.optJSONObject(it)?.opt("url") as? String })
            }
        } else null
        fun count(key: String) = if (r.has(key)) r.optLong(key, -1).takeIf { it >= 0 } else null
        return ClientSeedingFacts(exact, count("total_uploaded"), count("all_time_download"), count("seeding_time"),
            seeding = if (r.has("state")) r.optString("state") == "Seeding" && r.optBoolean("is_finished") else null,
            isPrivate = private, publicTrackerUrls = trackers, metadataPending = pending, privateTrackerHosts = privateHosts)
    }

    private suspend fun status(filter: JSONObject): List<ClientTorrent> {
        connect()
        val keys = JSONArray(listOf("name", "state", "total_wanted", "total_done",
            "download_payload_rate", "upload_payload_rate", "save_path"))
        val result = call("core.get_torrents_status", JSONArray().put(filter).put(keys)) as? JSONObject
            ?: throw IOException(tr("common.deluge_inventory_unavailable", "Deluge inventory unavailable"))
        val names = result.keys().asSequence().toList()
        if (names.size > 50_000) throw IOException(tr("common.deluge_inventory_exceeds_safety_limit",
            "Deluge inventory exceeds safety limit"))
        val seen = HashSet<String>()
        return names.map { raw ->
            val h = raw.lowercase()
            if (h.length != 40 || !seen.add(h)) throw IOException(tr("rpc.deluge_client.ambiguous_deluge_identity",
                "Ambiguous Deluge identity"))
            val row = result.getJSONObject(raw)
            val total = row.optLong("total_wanted", -1).takeIf { it > 0 }
            val done = row.optLong("total_done", -1).takeIf { it >= 0 }
            ClientTorrent(
                hash = h,
                name = row.optString("name").ifBlank { h },
                runState = when (row.optString("state")) {
                    "Paused" -> ClientRunState.STOPPED
                    "Downloading", "Allocating" -> ClientRunState.DOWNLOADING
                    "Seeding" -> ClientRunState.SEEDING
                    "Checking" -> ClientRunState.CHECKING
                    "Queued" -> ClientRunState.QUEUED
                    "Moving" -> ClientRunState.MOVING
                    "Error" -> ClientRunState.ERROR
                    else -> ClientRunState.UNKNOWN
                },
                totalBytes = total,
                completedBytes = done?.takeIf { total != null && it <= total },
                downloadBytesPerSecond = row.optLong("download_payload_rate", -1).takeIf { it >= 0 },
                uploadBytesPerSecond = row.optLong("upload_payload_rate", -1).takeIf { it >= 0 },
                downloadDirectory = row.optString("save_path").takeIf { it.startsWith("/") },
                stoppedByError = row.optString("state") == "Error"
            )
        }
    }

    suspend fun readPieceMap(hash: String, sessionVersion: String): ReportedPieceMap? {
        val exact = ClientHashes.requireHash(hash)
        connect()
        suspend fun exactDaemonIsCurrent(): Boolean {
            val hosts = call("web.get_hosts", JSONArray()) as? JSONArray ?: return false
            val selected = selectedHostStatus()
            return hosts.length() == 1 && hosts.optJSONArray(0)?.opt(0) == daemonHostId &&
                isConnected(selected) && selected.opt(2) == sessionVersion && daemonVersion == sessionVersion
        }
        if (!exactDaemonIsCurrent() || "core.get_magnet_uri" !in daemonMethods.orEmpty()) return null
        val before = DelugePieceStates.read(readFileRow(exact, DelugePieceStates.fields, searchBounded = true), exact)
            ?: return null
        val magnet = call("core.get_magnet_uri", JSONArray().put(exact), searchBounded = true) as? String ?: return null
        if (!ReviewedQueueRoster.hasOnlyReportedV1Topic(exact, magnet)) return null
        val report = readFileRow(exact, DelugePieceStates.fields + listOf("pieces", "total_done"), searchBounded = true)
        if (DelugePieceStates.read(report, exact) != before) return null
        val pieces = before.map(report) ?: return null
        val after = DelugePieceStates.read(readFileRow(exact, DelugePieceStates.fields, searchBounded = true), exact)
        return pieces.takeIf { after == before && exactDaemonIsCurrent() }
    }

    suspend fun queueRoster(
        owner: DelugeClient, authorizedTransition: Pair<ReviewedQueueRoster, ReviewedQueueRoster>? = null
    ): ReviewedQueueRoster {
        requireDedicatedQueueHost(delugeQueueOrderVersions)
        suspend fun readRows(): JSONObject {
            val fields = JSONArray(listOf("state", "queue", "download_location", "total_done", "total_size", "time_added", "is_finished", "is_seed"))
            val rows = call("core.get_torrents_status", JSONArray().put(JSONObject()).put(fields),
                searchBounded = true) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.deluge_queue_unavailable",
                    "Deluge queue unavailable"))
            return rows
        }
        val rows = readRows()
        val roster = ReviewedQueueRoster.deluge(owner to daemonVersion, rows)
        val current = ReviewedQueueRoster.deluge(owner to daemonVersion, readRows())
        // Deluge can apply an acknowledged native move between these reads. Both observations must be exact, and
        // only the one already authorized transition can settle the receipt.
        if (current != roster && authorizedTransition != (roster to current))
            throw IOException(tr("rpc.deluge_client.deluge_queue_changed_during_review", "Deluge queue changed during review"))
        requireDedicatedQueueHost(delugeQueueOrderVersions)
        return current
    }

    /** Deluge's locator can be a shortened v2 digest, so the job to be moved proves its own topic. */
    suspend fun requireV1Topic(hash: String) {
        val magnet = call("core.get_magnet_uri", JSONArray().put(hash), searchBounded = true) as? String
            ?: throw IOException(tr("rpc.deluge_client.deluge_queue_identity_is_unavailable", "Deluge queue identity is unavailable"))
        if (!ReviewedQueueRoster.hasOnlyReportedV1Topic(hash, magnet))
            throw IOException(tr("rpc.deluge_client.only_a_fully_identified_version_1_transfer",
                "Only a fully identified version-1 transfer can move in this queue"))
    }

    suspend fun moveQueue(hash: String, direction: QueueOrderMove, beforeWrite: () -> Unit) {
        requireDedicatedQueueHost(delugeQueueOrderVersions)
        val method = when (direction) {
            QueueOrderMove.FRONT -> "core.queue_top"
            QueueOrderMove.EARLIER -> "core.queue_up"
            QueueOrderMove.LATER -> "core.queue_down"
            QueueOrderMove.BACK -> "core.queue_bottom"
        }
        call(method, JSONArray().put(JSONArray().put(hash)), mutating = true, reauthenticate = false,
            beforeWrite = beforeWrite)
    }

    private var admissionGeneration = Any()

    /** Do not treat an automatic job as a slot when slow jobs can be exempt. */
    suspend fun admissionSnapshot(owner: DelugeClient, hash: String, pressureOnly: Boolean): RemoteAdmission? {
        connect()
        val generation = admissionGeneration
        val limits = nativeQueue() ?: throw IOException(tr("rpc.deluge_client.deluge_limits_unavailable", "Deluge limits unavailable"))
        val fields = listOf("name", "queue", "state", "is_auto_managed", "is_finished", "time_added",
            "is_seed", "total_done", "total_size", "download_location", "download_payload_rate",
            "upload_payload_rate", "ratio", "stop_at_ratio", "remove_at_ratio", "move_completed")
        suspend fun roster() = call("core.get_torrents_status", JSONArray().put(JSONObject()).put(JSONArray(fields)),
            searchBounded = true) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.deluge_roster_unavailable",
                "Deluge roster unavailable"))
        val rows = roster()
        if (pressureOnly && !DelugeQueueActivity.read(rows).pressure(hash, limits)) return null
        requireDedicatedQueueHost(delugeAdmissionVersions)
        val version = requireNotNull(daemonVersion)
        require(daemonMethods.orEmpty().containsAll(setOf("core.pause_torrents", "core.resume_torrents")))
        if (version == DELUGE_REVIEWED_QUEUE_VERSION) require("core.remove_torrent" in daemonMethods.orEmpty())
        // Stopped and waiting bystanders are never written to. Their registrations are compared instead.
        val writable = rows.keys().asSequence().filter { id ->
            require(ClientHashes.requireHash(id) == id)
            id == hash || rows.getJSONObject(id).opt("state") !in setOf("Paused", "Queued")
        }.toList()
        require(writable.size <= MAX_ADMISSION_CHOICES)
        for (id in writable) requireV1Topic(id)
        val exempt = requireNotNull(limits.exemptSlow)
        requireDedicatedQueueHost(delugeAdmissionVersions)
        // Checking every magnet can take long enough for a job to finish or be replaced.
        val initial = RemoteAdmission.deluge(owner, generation, hash, limits, !exempt, rows, version)
        require(limits == nativeQueue())
        val refreshed = RemoteAdmission.deluge(owner, generation, hash, limits, !exempt, roster(), version)
        require(admissionGeneration === generation && initial.matches(refreshed, emptySet()))
        return refreshed
    }

    suspend fun admissionWrite(owner: DelugeClient, review: RemoteAdmission, hash: String, stop: Boolean,
        remove: Boolean, beforeWrite: () -> Unit) {
        requireDedicatedQueueHost(delugeAdmissionVersions)
        require(review.onDelugeBuild(daemonVersion))
        if (remove) require(!review.stopOnly && daemonVersion == DELUGE_REVIEWED_QUEUE_VERSION)
        val method = when {
            remove -> "core.remove_torrent"
            stop -> "core.pause_torrents"
            else -> "core.resume_torrents"
        }
        require(method in daemonMethods.orEmpty())
        val exact = ClientHashes.requireHash(hash)
        val params = if (remove) JSONArray().put(exact).put(false) else JSONArray().put(JSONArray().put(exact))
        val result = call(method, params, mutating = true, reauthenticate = false) {
            require(review.boundTo(owner, admissionGeneration))
            beforeWrite()
        }
        if (remove && result != true) throw IOException(tr("rpc.deluge_client.deluge_did_not_confirm_removal",
            "Deluge did not confirm removal"))
    }

    private suspend fun requireDedicatedQueueHost(versions: Set<String>) {
        connect()
        val status = selectedHostStatus()
        val version = status.opt(2) as? String
        val supported = version == daemonVersion && version in versions
        if (!isConnected(status) || !supported ||
            !daemonMethods.orEmpty().containsAll(setOf("core.get_magnet_uri", "core.queue_top",
                "core.queue_up", "core.queue_down", "core.queue_bottom")))
            throw IOException(tr("rpc.deluge_client.this_deluge_connection_cannot_verify_native_queue",
                "This Deluge connection cannot verify native queue order"))
        val hosts = call("web.get_hosts", JSONArray()) as? JSONArray
            ?: throw DaemonProblem(tr("rpc.deluge_client.deluge_daemon_roster_is_unavailable", "Deluge daemon roster is unavailable"))
        if (hosts.length() != 1 || hosts.optJSONArray(0)?.opt(0) != daemonHostId)
            throw DaemonProblem(tr("rpc.deluge_client.deluge_queue_changes_require_a_webui_dedicated",
                "Deluge queue changes require a WebUI dedicated to the selected daemon"))
    }

    /** Login (once), confirm the exact registered host, and connect only it. */
    private suspend fun connect(): Unit = routing.bracket(daemonHostId) {
        if (daemonMethods != null) {
            // Deluge's Web UI routes all core calls through one shared daemon
            // slot. A global `web.connected` does not identify its active host.
            if (isConnected(selectedHostStatus())) return@bracket
            // The slot is elsewhere. Rebind ONLY when it still sits where Chunks itself last left it, i.e. a
            // sibling Chunks bracket (another profile behind this Web UI) moved it. Anything else is an
            // outside actor and stays refused; local serialization cannot make the shared slot atomic.
            if (routing.mayRebind(daemonHostId) { other -> isConnected(selectedHostStatus(other)) }) {
                admissionGeneration = Any()
                val hosts = call("web.get_hosts", JSONArray()) as? JSONArray
                    ?: throw IOException(tr("common.deluge_did_not_return_a_host_list", "Deluge did not return a host list"))
                if ((0 until hosts.length()).count { (hosts.opt(it) as? JSONArray)?.opt(0) == daemonHostId } != 1)
                    throw ClientRefusedException(tr("common.deluge_daemon_id_is_missing_or_ambiguous",
                        "Deluge daemon ID is missing or ambiguous"))
                if (call("web.connect", JSONArray().put(daemonHostId)) !is JSONArray)
                    throw DaemonProblem(tr("rpc.deluge_client.deluge_daemon_method_list_unavailable",
                        "Deluge daemon method list unavailable"))
                if (!isConnected(selectedHostStatus()))
                    throw DaemonProblem(tr("common.deluge_web_ui_is_not_connected_to",
                        "Deluge Web UI is not connected to the selected daemon"))
                routing.noteBound(daemonHostId)
                return@bracket
            }
            throw ClientRefusedException(tr("rpc.deluge_client.the_selected_deluge_daemon_is_no_longer",
                "The selected Deluge daemon is no longer connected"))
        }
        val hosts = call("web.get_hosts", JSONArray()) as? JSONArray
            ?: throw IOException(tr("common.deluge_did_not_return_a_host_list", "Deluge did not return a host list"))
        val matches = (0 until hosts.length()).count { (hosts.opt(it) as? JSONArray)?.opt(0) == daemonHostId }
        if (matches != 1) throw ClientRefusedException(tr("common.deluge_daemon_id_is_missing_or_ambiguous",
            "Deluge daemon ID is missing or ambiguous"))
        val status = selectedHostStatus()
        val state = (status.opt(1) as? String)?.lowercase()
        daemonVersion = (status.opt(2) as? String)?.takeIf { it.isNotBlank() && it.length <= 128 }
        val methods = when (state) {
            "connected" -> (call("daemon.get_method_list", JSONArray()) as? JSONArray)
            "online" -> (call("web.connect", JSONArray().put(daemonHostId)) as? JSONArray)
            // #2359: name the reported state class (never the server's own text, a host or a credential), so a
            // recurrence shows whether the Web UI saw the daemon as offline, sent no state, or something else.
            else -> throw ClientRefusedException(tr("rpc.deluge_client.selected_deluge_daemon_is_unavailable_reported_state",
                "Selected Deluge daemon is unavailable (reported state: {state})",
                when (state) {
                null -> tr("common.none_2", "none")
                "offline" -> tr("rpc.deluge_client.offline", "offline")
                else -> tr("rpc.deluge_client.unrecognized", "unrecognized")
            }))
        } ?: throw DaemonProblem(tr("rpc.deluge_client.deluge_daemon_method_list_unavailable", "Deluge daemon method list unavailable"))
        if (!isConnected(selectedHostStatus()))
            throw DaemonProblem(tr("common.deluge_web_ui_is_not_connected_to", "Deluge Web UI is not connected to the selected daemon"))
        // Only Chunks' own web.connect counts as "where Chunks left the slot"; merely observing the slot on
        // this daemon (it may have been put there by an outside actor) must not launder that move.
        if (state == "online") routing.noteBound(daemonHostId)
        daemonMethods = (0 until methods.length()).mapNotNull { methods.opt(it) as? String }
            .map { if (it.contains('.')) it else "core.$it" }.toSet()
        if (daemonVersion == null) {
            daemonVersion = (call("daemon.info", JSONArray()) as? String)?.take(128)
        }
    }

    private fun isConnected(status: JSONArray) = (status.opt(1) as? String).equals("connected", ignoreCase = true)

    private suspend fun selectedHostStatus(host: String = daemonHostId): JSONArray {
        val status = call("web.get_host_status", JSONArray().put(host)) as? JSONArray
            ?: throw DaemonProblem(tr("common.deluge_daemon_status_unavailable", "Deluge daemon status unavailable"))
        if (status.opt(0) != host) throw DaemonProblem(tr("rpc.deluge_client.deluge_host_status_belonged_to_another_daemon",
            "Deluge host status belonged to another daemon"))
        return status
    }

    private suspend fun call(
        method: String, params: JSONArray, mutating: Boolean = false, searchBounded: Boolean = false,
        reauthenticate: Boolean = true, beforeWrite: () -> Unit = {}
    ): Any? = routing.bracket(daemonHostId) { callBracketed(method, params, mutating, beforeWrite, searchBounded, reauthenticate) }

    private suspend fun callBracketed(
        method: String, params: JSONArray, mutating: Boolean, beforeWrite: () -> Unit, searchBounded: Boolean,
        reauthenticate: Boolean
    ): Any? =
        withContext(Dispatchers.IO) {
            var relogged = false
            while (true) {
                coroutineContext.ensureActive()
                val session = cookie ?: login().also { cookie = it; admissionGeneration = Any() }
                coroutineContext.ensureActive()
                val id = nextId.getAndIncrement()
                val body = JSONObject().put("method", method).put("params", params).put("id", id)
                    .toString().toByteArray(Charsets.UTF_8)
                if (mutating) RemoteWriteOwnerFence.check()
                beforeWrite()
                routing.step(method, "sent")
                val response = try {
                    wire.exchange(DelugeReadOnlyRpc.Request(endpoint, body, session, searchBounded))
                } catch (e: CancellationException) { throw e } catch (limit: FileSearchLimitReached) {
                    if (searchBounded && !mutating) throw limit
                    if (mutating) throw ClientWriteUncertainException(tr("rpc.deluge_client.deluge_reply_lost", "Deluge reply lost"))
                    throw IOException(tr("rpc.deluge_client.deluge_rpc_transport_failed", "Deluge RPC transport failed"))
                } catch (failure: Exception) {
                    if (mutating) throw ClientWriteUncertainException(tr("rpc.deluge_client.deluge_reply_lost", "Deluge reply lost"))
                    throw TransportFailure.wrap(tr("rpc.deluge_client.deluge_rpc_transport_failed", "Deluge RPC transport failed"), failure)
                }
                routing.step(method, "replied")
                if (response.status != 200) {
                    if (mutating && response.status >= 500) throw ClientWriteUncertainException(tr("rpc.deluge_client.deluge_client_returned_an_http_server_error",
                        "Deluge client returned an HTTP server error"))
                    throw ClientRefusedException(tr("rpc.deluge_client.deluge_http", "Deluge HTTP {status}", response.status))
                }
                if (searchBounded && response.body.toByteArray(Charsets.UTF_8).size > DelugeReadOnlyRpc.MAX_BODY)
                    throw FileSearchLimitReached()
                val fullInventory = method == "core.get_torrents_status" &&
                    params.optJSONObject(0)?.has("id") != true
                val capObservation = !mutating && method == "core.get_torrents_status" &&
                    !fullInventory && params.optJSONArray(1)?.let {
                        it.length() == 1 && it.opt(0) == "max_upload_speed"
                    } == true
                val jobRates = method == "core.get_torrent_status" &&
                    params.optJSONArray(1)?.let { it.opt(5) == "max_download_speed" && it.opt(6) == "max_upload_speed" } == true
                val globalRates = !mutating && method == "core.get_config_values" &&
                    params.length() == 1 && params.optJSONArray(0)?.let { fields ->
                        fields.length() == DELUGE_GLOBAL_RATE_KEYS.size &&
                            DELUGE_GLOBAL_RATE_KEYS.indices.all { fields.opt(it) == DELUGE_GLOBAL_RATE_KEYS[it] }
                    } == true
                val json = try {
                    // Keep the existing inventory capacity. An error envelope still
                    // needs strict parsing before it can authorize an auth retry.
                    if (fullInventory && !searchBounded) JSONObject(response.body).let {
                        if (it.isNull("error")) it else ExactRpcJson.objectBody(response.body)
                    } else ExactRpcJson.objectBody(response.body, preserveDecimals = capObservation || globalRates || jobRates)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (mutating) throw ClientWriteUncertainException(tr("rpc.deluge_client.invalid_deluge_reply", "Invalid Deluge reply"))
                    throw IOException(tr("common.malformed_deluge_json_rpc_reply", "Malformed Deluge JSON-RPC reply"))
                }
                val reply = json.opt("id")
                if (exactWireInteger(reply) != id.toLong()) {
                    if (mutating) throw ClientWriteUncertainException(tr("rpc.deluge_client.mismatched_deluge_reply",
                        "Mismatched Deluge reply"))
                    throw IOException(tr("rpc.deluge_client.mismatched_deluge_reply", "Mismatched Deluge reply"))
                }
                val error = json.opt("error").takeUnless { it === JSONObject.NULL }
                val result = json.opt("result").takeUnless { it === JSONObject.NULL }
                if (!json.has("result") || (error != null && (error !is JSONObject || result != null))) {
                    if (mutating) throw ClientWriteUncertainException(tr("rpc.deluge_client.ambiguous_deluge_reply",
                        "Ambiguous Deluge reply"))
                    throw IOException(tr("rpc.deluge_client.ambiguous_deluge_json_rpc_reply", "Ambiguous Deluge JSON-RPC reply"))
                }
                if (error is JSONObject) {
                    val code = exactWireInteger(error.opt("code"))
                    val message = error.opt("message") as? String
                    val authRejected = code == 1L && message == "Not authenticated"
                    if (authRejected && !relogged && reauthenticate) {
                        // Web session not authenticated: rejected before dispatch.
                        cookie = null
                        if (mutating && !(selectedHostStatus().opt(1) as? String).equals("connected", ignoreCase = true))
                            throw ClientRefusedException(tr("rpc.deluge_client.the_selected_deluge_daemon_is_no_longer",
                                "The selected Deluge daemon is no longer connected"))
                        relogged = true
                        continue
                    }
                    val refusedBeforeDispatch = authRejected || (code == 2L && message == "Unknown method")
                    if (mutating && !refusedBeforeDispatch) {
                        throw ClientWriteUncertainException(tr("rpc.deluge_client.deluge_reported_an_error_after_possible_dispatch",
                            "Deluge reported an error after possible dispatch"))
                    }
                    throw ClientRefusedException(tr("rpc.deluge_client.deluge_refused_this_request", "Deluge refused this request"))
                }
                if (method.startsWith("core.") || method.startsWith("scheduler.")) {
                    // The Web UI routes core.* through one process-global daemon slot and the call carries no
                    // host ID, so the pre-call status proves nothing about where this call ran. Bracket it: if
                    // the selected daemon is not bound afterwards, a read's rows may belong to another daemon
                    // (never usable as presence or absence evidence) and a write's destination is unknown.
                    val stillBound = try {
                        (selectedHostStatus().opt(1) as? String).equals("connected", ignoreCase = true)
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                    if (!stillBound) {
                        if (mutating) throw ClientWriteUncertainException(tr("rpc.deluge_client.the_selected_deluge_daemon_stopped_being_bound",
                            "The selected Deluge daemon stopped being bound during the write"))
                        throw DaemonProblem(tr("rpc.deluge_client.the_selected_deluge_daemon_stopped_being_bound_2",
                            "The selected Deluge daemon stopped being bound during the read"))
                    }
                }
                return@withContext result
            }
            @Suppress("UNREACHABLE_CODE") null
        }

    private suspend fun login(): String {
        if (auth.password.isEmpty()) throw ClientRefusedException(tr("common.deluge_web_password_is_required",
            "Deluge web password is required"))
        val body = JSONObject().put("method", "auth.login").put("params", JSONArray().put(auth.password))
            .put("id", 1).toString().toByteArray(Charsets.UTF_8)
        val response = try { wire.exchange(DelugeReadOnlyRpc.Request(endpoint, body, null)) }
            catch (e: CancellationException) { throw e } catch (failure: Exception) {
                throw TransportFailure.wrap(tr("rpc.deluge_client.deluge_connection_failed", "Deluge connection failed"), failure)
            }
        val ok = response.status == 200 && try {
            val reply = ExactRpcJson.objectBody(response.body)
            exactWireInteger(reply.opt("id")) == 1L && reply.isNull("error") && reply.opt("result") == true
        } catch (_: IOException) { false }
        if (!ok) throw ClientRefusedException(tr("common.deluge_web_ui_login_refused", "Deluge Web UI login refused"))
        val sid = response.header("Set-Cookie").mapNotNull { v ->
            v.substringBefore(';').trim().takeIf { it.startsWith("_session_id=") }?.removePrefix("_session_id=")
        }
        if (sid.size != 1 || !Regex("[A-Za-z0-9._~%-]{8,256}").matches(sid.single()))
            throw ClientRefusedException(tr("common.deluge_web_ui_session_cookie_unavailable", "Deluge Web UI session cookie unavailable"))
        return "_session_id=" + sid.single()
    }
}


/** Deluge's torrent manager publishes these prefixes; the suffix can contain private tracker data. */
internal fun delugeLatestTrackerAnnounce(raw: Any?): LatestTrackerAnnounce? {
    val status = raw as? String ?: return null
    return when {
        status == "Announce OK" -> LatestTrackerAnnounce.ANNOUNCE_OK
        status == "Announce Sent" -> LatestTrackerAnnounce.SENT
        status.startsWith("Warning: ") -> LatestTrackerAnnounce.WARNING
        status.startsWith("Error: ") -> LatestTrackerAnnounce.ERROR
        else -> null
    }
}

private const val DELUGE_PAYLOAD_DOWN = "total_payload_download"
private const val DELUGE_PAYLOAD_UP = "total_payload_upload"

/** Deluge writes each peer as address:port without brackets, so an IPv6 port follows the last colon. */
internal fun delugeConnectedPeers(row: JSONObject): List<io.github.gamesbyian.chunks.model.RemoteConnectedPeer> {
    val peers = row.opt("peers") as? JSONArray ?: throw IOException(tr("rpc.deluge_client.deluge_did_not_report_a_peer_list",
        "Deluge did not report a peer list"))
    if (peers.length() > io.github.gamesbyian.chunks.model.RemoteConnectedPeer.MAX_PEERS) throw IOException(tr("rpc.deluge_client.deluge_reported_too_many_peers",
        "Deluge reported too many peers"))
    return (0 until peers.length()).map { index ->
        val peer = peers.opt(index) as? JSONObject ?: throw IOException(tr("rpc.deluge_client.invalid_deluge_peer_entry",
            "Invalid Deluge peer entry"))
        val endpoint = (peer.opt("ip") as? String).orEmpty()
        fun rate(name: String) = (peer.opt(name) as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        io.github.gamesbyian.chunks.model.RemoteConnectedPeer(
            address = io.github.gamesbyian.chunks.engine.LocalPeerAddress.canonical(
                endpoint.substringBeforeLast(':', "").removeSurrounding("[", "]")),
            port = endpoint.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 },
            client = (peer.opt("client") as? String).orEmpty().take(64),
            downBytesPerSecond = rate("down_speed"), upBytesPerSecond = rate("up_speed"), incoming = null)
    }
}
