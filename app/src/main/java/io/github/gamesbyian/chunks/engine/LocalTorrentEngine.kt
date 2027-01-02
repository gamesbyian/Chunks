package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.storage.PinnedRegularFile
import kotlinx.coroutines.CompletableDeferred
import io.github.gamesbyian.chunks.MagnetDraftCheck
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.File
import java.math.BigInteger
import android.os.Build
import android.system.Os
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.LinkOption
import java.net.InetSocketAddress
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AnnounceEntry
import io.github.gamesbyian.chunks.model.LocalReachability
import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.localRecordIdentity
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import io.github.gamesbyian.chunks.rpc.QueueOrderTarget
import io.github.gamesbyian.chunks.rpc.QueuePositionTarget
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.ReviewedQueueRoster
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Entry
import org.libtorrent4j.Priority
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.alerts.TorrentDeletedAlert
import org.libtorrent4j.alerts.TorrentDeleteFailedAlert
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.swig.entry
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.ip_filter
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.sha256_hash
import org.libtorrent4j.swig.torrent_flags_t
import org.libtorrent4j.swig.session_handle
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read each local native handle independently. A failed JNI getter gives no
 * policy authority for that handle, but cannot hide other known transfers.
 * A null reader result represents a vanished/unready handle, not an empty
 * torrent inventory. Never log raw tracker URLs or private torrent data.
 */
internal fun <T, R : Any> seedingFactsBestEffort(
    entries: List<T>, read: (T) -> R?
): List<R> = entries.mapNotNull { entry ->
    try { read(entry) } catch (_: Exception) { null }
}

/**
 * In-process local BitTorrent engine on Arvid Norberg's libtorrent (via libtorrent4j).
 * This is NOT the rakshasa libTorrent used by rTorrent; nothing here speaks RPC.
 *
 * Deliberately conservative first slice: explicit save directory per Add, Adds
 * start stopped and unmanaged (no queue may auto-start them), exact-infohash
 * targeting for every command, session-only removal that keeps payload bytes.
 * Background lifetime, foreground service and resume data are separate gates.
 */
/** libtorrent4j's built-in disk implementations. This is not an Android SAF or MediaStore adapter. */
enum class LocalDiskIoMode { DEFAULT, POSIX }

data class LocalEngineConfig(
    /** libtorrent listen_interfaces, e.g. "0.0.0.0:6881" or "127.0.0.1:0" for tests. */
    val listenInterfaces: String = "0.0.0.0:0,[::]:0",
    val enableDht: Boolean = false,
    val enableLsd: Boolean = false,
    val enablePortMapping: Boolean = false,
    /** Required for same-host tests where every peer is 127.0.0.1. */
    val allowMultipleConnectionsPerIp: Boolean = false,
    /**
     * libtorrent `min_reconnect_time` in seconds; null uses the reviewed peer policy.
     * A peer that disconnected is not retried for (failcount + 1) times this,
     * and `connect_peer` only re-adds it to that peer list. Same-host tests
     * that stop and resume a peer set this low; the app uses peer tuning.
     */
    val minReconnectSeconds: Int? = null,
    /**
     * App-private directory for per-transfer resume files. When set, transfers
     * survive engine restart and process death; restored transfers come back stopped.
     */
    val stateDirectory: File? = null,
    /**
     * Apply speed limits to local-network and loopback peers too. libtorrent
     * exempts them by default; tests use this to observe throttling over loopback.
     */
    val rateLimitLocalPeers: Boolean = false,
    /**
     * POSIX is the shipping backend (Android 15 FUSE aborts with mmap), so it
     * is also the default: real-byte engine tests exercise what the app ships.
     * DEFAULT (libtorrent's mmap) remains only for explicit comparison; a
     * persistent zero block after CACHE_FLUSHED was reproduced only with it.
     */
    val diskIoMode: LocalDiskIoMode = LocalDiskIoMode.POSIX,
    /**
     * Engine-owned crash checkpoint for transfers whose verified pieces,
     * state, configuration or metadata changed (libtorrent's
     * need_save_resume_data). Independent of any screen or service poll so a
     * background download killed by Android keeps its progress. 0 disables.
     */
    val resumeCheckpointIntervalMs: Long = 60_000L,
    /**
     * F13.01: when set, the session starts with every peer and tracker connection going through this SOCKS5
     * proxy, its listen socket closed and DHT off, so nothing runs directly even for a moment.
     */
    val peerProxy: LocalPeerProxy? = null,
    /** A fixed listening port must never fall back to a nearby or kernel-selected port. */
    val allowListenPortFallback: Boolean = true,
    /** A fresh, safe-to-display reason to hold peer activity, or null when conditions allow Start. */
    val startHold: () -> String? = { null },
    /**
     * Largest resume snapshot written to the resume store; never above the store's own limit.
     * Tests lower it to exercise oversized v2 Merkle-tree resume data (libtorrent#8012).
     */
    val resumeSnapshotLimitBytes: Int = LocalResumeDatabase.MAX_PAYLOAD_BYTES,
    /**
     * O074 / F13.03: when set, the session starts bound to exactly these VPN addresses (or held, with nothing
     * listening and no peer socket able to leave), so it never runs on another network even for a moment.
     */
    val requiredRoute: LocalRequiredRoute? = null,
    /**
     * O224: libtorrent anonymous mode from the first native setting, so no identifying handshake
     * or tracker request is sent before it applies. See [LocalTorrentEngine.setAnonymousMode].
     */
    val anonymousMode: Boolean = false,
    val announcePolicy: LocalAnnouncePolicy = LocalAnnouncePolicy(),
    val transports: LocalPeerTransports = LocalPeerTransports(),
    val blockPeerExchange: Boolean = false,
    val peerTuning: LocalPeerTuning = LocalPeerTuning(),
    val queuePolicy: LocalQueuePolicy = LocalQueuePolicy(),
    val countSlowTransfers: Boolean = false,
    val webSeedLimit: Int = LocalWebSeedLimit.DEFAULT,
    /** Private payload roots in which the platform allows a confined physical rename. */
    val fileRenameRoots: () -> List<File> = { emptyList() },
    /**
     * O223: also listen for SSL torrent peers from the start (each plain listener gains a kernel-chosen
     * SSL port). [LocalTorrentEngine.installSslCertificate] turns it on later when needed.
     */
    val sslListen: Boolean = false,
    /**
     * O223: a stored certificate for this transfer key, given to the native handle when the engine reports
     * that an SSL torrent needs one (after Add or restart). Called on the alert thread; must not block long.
     */
    val sslCredentials: (String) -> LocalSslCredential? = { null }
) {
    init {
        require(resumeSnapshotLimitBytes in 1..LocalResumeDatabase.MAX_PAYLOAD_BYTES) { tr("engine.local_torrent_engine.resume_snapshot_limit",
            "resume snapshot limit") }
        // The first slice does not compose a VPN-required route with a peer proxy: refuse rather than guess.
        require(requiredRoute == null || peerProxy == null) { tr("engine.local_torrent_engine.required_route_with_a_peer_proxy",
            "required route with a peer proxy") }
    }
}

/**
 * F13.01: one proxy for this device's peer and tracker connections. [host] is a literal address or a DNS name
 * (resolved by the engine to reach the proxy itself). Never printed with its password.
 *
 * O073: [kind] is one of the protocols the engine qualifies. SOCKS5 carries TCP and UDP trackers. An HTTP proxy
 * carries TCP only, through `CONNECT`, so UDP trackers are skipped rather than reached directly.
 *
 * O072: [carries] says which of the two kinds of connection use the proxy. The other kind goes direct, by the
 * person's own choice. Web seeds are peer connections to the engine. Nothing else becomes available either way.
 */
class LocalPeerProxy(
    val host: String, val port: Int, val username: String? = null, val password: String? = null,
    val kind: Kind = Kind.SOCKS5, val carries: Carries = Carries.ALL
) {
    enum class Kind { SOCKS5, HTTP }
    enum class Carries(val peers: Boolean, val trackers: Boolean) { ALL(true, true), PEERS(true, false), TRACKERS(false, true) }

    init {
        require(valid(host, port)) { tr("engine.local_torrent_engine.invalid_proxy_address", "invalid proxy address") }
        require((username == null) == (password == null)) { tr("engine.local_torrent_engine.username_and_password_go_together",
            "username and password go together") }
        require(username == null || (username.length in 1..255 && password!!.length in 1..255)) { tr("engine.local_torrent_engine.credential_length",
            "credential length") }
    }
    override fun equals(other: Any?) = other is LocalPeerProxy && other.host == host && other.port == port &&
        other.username == username && other.password == password && other.kind == kind && other.carries == carries
    override fun hashCode() = ((host.hashCode() * 31 + port) * 31 + kind.hashCode()) * 31 + carries.hashCode()
    override fun toString() = "LocalPeerProxy($kind $host:$port $carries${if (username != null) ", with sign-in" else ""})"

    companion object {
        /** An endpoint nothing listens on: a saved proxy that cannot be configured fails closed through it. */
        val UNREACHABLE = LocalPeerProxy("127.0.0.1", 1)
        private val NAME = Regex("^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$")
        fun valid(host: String, port: Int) = port in 1..65_535 &&
            (LocalPeerAddress.canonical(host) != null || NAME.matches(host.lowercase(java.util.Locale.ROOT)))
    }
}

enum class LocalTransferState { CHECKING, DOWNLOADING_METADATA, DOWNLOADING, FINISHED, SEEDING, UNKNOWN }

internal data class LocalPayloadRates(val downloadBytesPerSecond: Long, val uploadBytesPerSecond: Long)

internal data class InitialLocalPeerFilter(
    val blocked: Set<String>, val allowed: Set<String>, val blocklist: LocalPeerBlocklist?
)

internal data class LocalDiagnosticCounts(val states: Map<LocalTransferState, Int>, val stopped: Int, val errors: Int)

/** Optional work requested by the mounted Local inventory views. */
internal data class LocalInventoryDetailDemand(
    val allTrackers: Boolean = false,
    val allAvailability: Boolean = false,
    val trackerRegistrations: Set<Pair<String, String>> = emptySet(),
    val availabilityLocators: Set<String> = emptySet()
) {
    fun merge(other: LocalInventoryDetailDemand) = LocalInventoryDetailDemand(
        allTrackers = allTrackers || other.allTrackers,
        allAvailability = allAvailability || other.allAvailability,
        trackerRegistrations = trackerRegistrations + other.trackerRegistrations,
        availabilityLocators = availabilityLocators + other.availabilityLocators
    )
}

data class LocalTransferStatus(
    /**
     * 40 hex lower-case Local locator: the v1 hash, or for a v2-only torrent libtorrent's
     * best hash, the SHA-256 info hash truncated to 160 bits (BEP 52).
     */
    val infoHash: String,
    val name: String,
    val state: LocalTransferState,
    val stopped: Boolean,
    val progressPpm: Int,
    val wantedBytes: Long,
    val doneBytes: Long,
    val payloadDownloadedBytes: Long,
    val payloadUploadedBytes: Long,
    val peers: Int,
    val savePath: String,
    val error: String?,
    /** False while a magnet is still fetching its metadata. */
    val metadataKnown: Boolean = true,
    /** libtorrent can be running without requesting payload when in upload-only mode. */
    val uploadOnly: Boolean = false,
    /** Counts only: tracker URLs can embed private passkeys and are never exposed. */
    val trackers: LocalTrackerSummary? = null,
    /** F08.11: connected, tracker-reported and known-address counts as distinct evidence. */
    val swarm: io.github.gamesbyian.chunks.model.SwarmHealthFacts? = null,
    /** Current native payload rates, sampled by libtorrent in bytes per second. */
    val downloadPayloadRateBytesPerSecond: Int = 0,
    val uploadPayloadRateBytesPerSecond: Int = 0,
    /** When libtorrent first added this job (kept in resume data); null if unreported. */
    val addedAtEpochMillis: Long? = null,
    /** When libtorrent last completed this job (kept in resume data); null if unreported. */
    val finishedAtEpochMillis: Long? = null,
    /** Ephemeral exact native Add/restore generation; never persisted or reused for a new handle. */
    val nativeReviewToken: String = "",
    /**
     * libtorrent is running only to hash-check the files already on disk and
     * will stop the job by itself when the check ends (stop_when_ready), before
     * any peer download or upload. Not a payload Start.
     */
    val stopsAfterCheck: Boolean = false,
    /**
     * F12.11: [error] is an engine or disk error (libtorrent's own error, or a failed payload write), not one of
     * Chunks' own safety refusals (path admission, collision checks), which a retry must never override.
     */
    val retryableError: Boolean = false,
    /**
     * O216: the person chose upload-only for this transfer. Distinct from [uploadOnly], which is
     * libtorrent's flag and is also set by the engine's own path holds or after a write failure.
     */
    val uploadOnlyChosen: Boolean = false,
    /** Both native digests (or pure v2) agreed with the durable binding at this sample. */
    val verifiedV2Identity: TorrentIdentity? = null,
    val automaticallyManaged: Boolean = false,
    val waitingForSlot: Boolean = false,
    /** No verified metadata, mismatched digests or an unbound BEP 52 locator. */
    val identityUnresolved: Boolean = false,
    /** Selection review survives restart. Queue capacity notices are session-only. */
    val deferredStartNotice: String? = null,
    val selectionHeld: Boolean = false
)

/**
 * O219: how one tracker last answered this transfer. WORKING means an announce was accepted since
 * the transfer last started; NOT_CONTACTED means it is not announced to now (never, or stopped).
 */
enum class LocalTrackerState { WORKING, CONTACTING, FAILING, NOT_CONTACTED }

/**
 * O219: one tracker of one transfer, redacted to its scheme and host: never the path, query,
 * user info or tracker message, which can carry a private passkey. Counts are the tracker's own
 * last scrape or announce reply (null when it has not said).
 */
data class LocalTrackerEntry(
    val tier: Int,
    val scheme: String,
    val host: String,
    val state: LocalTrackerState,
    val failures: Int,
    val seeders: Int?,
    val leechers: Int?,
    val completed: Int?,
    /** A person's announce request is registered and waits for the tracker's minimum interval. */
    val announceRequested: Boolean = false,
    /** Opaque, engine-salted identity of this exact entry (position, tier, address) for a reviewed edit. */
    val token: String = "",
    val tierReview: String? = null,
    val schedule: LocalTrackerSchedule? = null
)

/** O219: one reviewed tracker-list edit. Only APPLIED and APPLIED_NOT_SAVED changed the list. */
/** O217: result of entering or leaving native share mode for one exact stopped transfer. */
enum class LocalShareModeOutcome { ENTERED, EXITED, CLEARED, NOT_FOUND, NOT_STOPPED, CHANGED, NO_RECORD, UNAVAILABLE, UNCERTAIN }

/** O217: [live] native flag; [recorded] original choices on record; [durable] the engine can record them. */
data class LocalShareModeStatus(val live: Boolean, val recorded: Boolean, val durable: Boolean)

/** O108: result of starting or stopping browser (WebTorrent) sharing for one transfer. */
enum class LocalBrowserShareOutcome {
    STARTED, STOPPED, INVALID_ADDRESS, NETWORK_PROTECTED, NOT_FOUND, CHANGED, NOT_RUNNING, PRIVATE, NO_V1,
    NEEDS_ALL_TIERS, UNCONFIRMED, INVALID_STUN, OTHER_STUN
}

/**
 * O108: one transfer's browser signaling, as read back. [host] only, never the path; [message] is
 * the signaling service's last reply; [browserPeers] counts connected WebRTC peers now and
 * [browserConnections] every WebRTC connection this session made for the transfer. [stun] is the address
 * service the person chose for browser connections, if any.
 */
data class LocalBrowserShareStatus(val host: String, val state: LocalTrackerState, val failures: Int,
    val browserPeers: Int, val browserConnections: Int, val message: String?, val requestedHere: Boolean,
    val stun: String? = null)

enum class LocalTrackerEditOutcome { UDP_ORDER, APPLIED, APPLIED_NOT_SAVED, PRIVATE, INVALID, DUPLICATE, LIMIT, CHANGED, UNCONFIRMED, NOT_FOUND }

internal class LocalTrackerEditReview(
    val identity: TorrentIdentity, val registration: String, val place: String,
    val tokens: List<String>, val current: () -> Boolean
)


/**
 * O221: one transfer's native byte counters, read on request. The `since*` counters are libtorrent's
 * per-run totals (they restart when the transfer is stopped and started, or the engine restarts) and
 * count peer traffic only: tracker, DHT and other apps' traffic are not included. Payload is file
 * data; the rest of the received/sent bytes is peer-protocol overhead. Failed bytes were discarded
 * after failing a piece check; redundant bytes were received again after already arriving.
 */
data class LocalTransferCounters(
    val sinceReceived: Long,
    val sincePayloadReceived: Long,
    val sinceSent: Long,
    val sincePayloadSent: Long,
    val failedBytes: Long,
    val redundantBytes: Long,
    val allTimePayloadReceived: Long,
    val allTimePayloadSent: Long,
    val activeSeconds: Long? = null,
    val finishedSeconds: Long? = null,
    val seedingSeconds: Long? = null
) {
    val sinceReceivedOverhead: Long get() = (sinceReceived - sincePayloadReceived).coerceAtLeast(0)
    val sinceSentOverhead: Long get() = (sinceSent - sincePayloadSent).coerceAtLeast(0)
}

/**
 * O220: one transfer's web seeds (BEP 19 url-list), each by scheme and host only, and the traffic now
 * attributed to web-seed connections. Per-connection totals last only while a connection is open
 * (libtorrent closes web seeds once nothing more is wanted), so they are a live view, not a history.
 */
data class LocalWebSeedView(
    val seeds: List<Pair<String, String>>,
    val connected: Int,
    val receivedWhileConnected: Long,
    val downBytesPerSecond: Int,
    /** Per-seed review tokens, parallel to [seeds]; a removal names the exact seed a person reviewed. */
    val tokens: List<String> = emptyList(),
    /** Opaque binding to this stopped registration and its complete list of BEP 19 seeds. */
    val replacementWitness: String? = null,
    /** Session observations only. An empty list or zero count says nothing about reachability. */
    val observedErrors: List<Int> = emptyList(),
    val connectionLimit: Int? = null,
    /** Unavailable for a partial, private or ambiguous native inventory. */
    val editWitness: String? = null
)

/** O220: the outcome of a person's reviewed web-seed change; only APPLIED* means the native list read back. */
enum class LocalWebSeedEditOutcome {
    APPLIED, APPLIED_NOT_SAVED, PRIVATE, INVALID, CREDENTIALS, DUPLICATE, LIMIT, CHANGED, UNCONFIRMED, NOT_FOUND
}

/** O219: a person's request to contact trackers. REQUESTED is not proof any tracker answered. */
enum class LocalTrackerRequestOutcome { REQUESTED, BACKOFF, STOPPED, NO_TRACKERS, TOO_SOON, UNCONFIRMED, NOT_FOUND }

/** Aggregate tracker health for one transfer, without URLs or tracker messages. */
data class LocalTrackerSummary(val total: Int, val working: Int, val updating: Int, val failing: Int)

/** One file inside a local transfer; `wanted = false` means libtorrent will not download it. */
data class LocalTransferFile(
    val index: Int,
    val path: String,
    val sizeBytes: Long,
    val doneBytes: Long,
    val wanted: Boolean,
    /** Native libtorrent file priority from IGNORE (0) to TOP (7). */
    val priority: Int = if (wanted) 4 else 0,
    internal val registration: LocalFolderOwner? = null
) {
    internal val completionPercent: Int
        get() = when {
            sizeBytes <= 0 || doneBytes >= sizeBytes -> 100
            doneBytes <= 0 -> 0
            doneBytes <= Long.MAX_VALUE / 100L -> (doneBytes * 100L / sizeBytes).toInt()
            else -> BigInteger.valueOf(doneBytes).multiply(BigInteger.valueOf(100L))
                .divide(BigInteger.valueOf(sizeBytes)).toInt()
        }
}

/** Priority review compares the ordered native plan. Verified progress may advance between reads. */
internal fun List<LocalTransferFile>.samePriorityRoster(other: List<LocalTransferFile>): Boolean =
    size == other.size && indices.all { index ->
        val row = this[index]
        val compared = other[index]
        row.index == compared.index && row.path == compared.path && row.sizeBytes == compared.sizeBytes &&
            row.wanted == compared.wanted && row.priority == compared.priority && row.registration == compared.registration
    }

/** Exact native observation in file-index order. Each doneBytes value counts only verified pieces. */
internal data class LocalVerifiedFileInventory(
    val status: LocalTransferStatus,
    val files: List<LocalTransferFile>
) {
    fun file(index: Int): LocalTransferFile? =
        files.getOrNull(files.binarySearchBy(index, selector = LocalTransferFile::index))

    fun containsReviewedFiles(reviewed: List<LocalTransferFile>): Boolean =
        reviewed.all { file(it.index) == it }
}

/** F05.09: session-wide peer connections and upload (unchoke) slots, both bounded to sane values. */
data class LocalConnectionLimits(val connections: Int, val unchokeSlots: Int, val rateBased: Boolean = false) {
    init {
        require(connections in 2..2_000) { tr("engine.local_torrent_engine.connections_out_of_range", "connections out of range") }
        require(unchokeSlots in 1..200) { tr("engine.local_torrent_engine.unchoke_slots_out_of_range", "unchoke slots out of range") }
    }
}

/** Bytes per second; 0 is unlimited. */
data class LocalRateLimits(val downloadBytesPerSecond: Int = 0, val uploadBytesPerSecond: Int = 0) {
    init {
        require(downloadBytesPerSecond >= 0 && uploadBytesPerSecond >= 0) { tr("engine.local_torrent_engine.speed_limits_cannot_be_negative",
            "Speed limits cannot be negative") }
    }
}

/** Native lifecycle outcomes: verified state, explicit preflight refusal, uncertain mutation, or absence. */
enum class LocalCommandOutcome { VERIFIED, REFUSED, UNCERTAIN, NOT_FOUND }

/**
 * O215 super-seeding change. APPLIED: fresh readback matches and (when the engine keeps state)
 * the exact-handle resume save committed. APPLIED_NOT_SAVED: readback matches, durability unknown.
 * NOT_VERIFIED_SEED: refused before any write. UNCONFIRMED: the native flag did not read back.
 */
/**
 * O216 result of one upload-only change. [OFF_HELD]: the person's choice is cleared, but the
 * engine keeps the transfer upload-only because of its own hold (a stopped job's paths are
 * checked again at Start; a write error needs a Start retry). Nothing else is changed.
 */
enum class LocalUploadOnlyOutcome { APPLIED, APPLIED_NOT_SAVED, OFF_HELD, NO_METADATA, NOT_SAVED, UNCONFIRMED, NOT_FOUND }

/**
 * O218: what one transfer allows for its own peer discovery, beside what is actually possible.
 * A private torrent never uses DHT or peer exchange whatever its flags say, and DHT for a
 * transfer needs DHT on for the whole engine; this never widens either.
 */
data class LocalTransferDiscovery(
    val dhtAllowed: Boolean, val pexAllowed: Boolean, val privateTorrent: Boolean?, val engineDht: Boolean,
    val fallbackOnly: Boolean? = false,
    val lsdAllowed: Boolean = true, val engineLsd: Boolean? = null,
    val engineBlocksPex: Boolean = false,
    internal val registration: String? = null,
    internal val identity: TorrentIdentity? = null,
    internal val place: String? = null
) {
    val dhtInForce: Boolean get() = dhtAllowed && engineDht && privateTorrent == false
    val pexInForce: Boolean get() = !engineBlocksPex && pexAllowed && privateTorrent == false
}

enum class LocalDiscoveryOutcome { ENGINE_BLOCK, APPLIED, APPLIED_NOT_SAVED, PRIVATE, UNCONFIRMED, NOT_FOUND }

enum class LocalSuperSeedingOutcome { APPLIED, APPLIED_NOT_SAVED, NOT_VERIFIED_SEED, UNCONFIRMED, NOT_FOUND }

/** A folder review is valid only for this native registration at its original Place. */
@ConsistentCopyVisibility
data class LocalFolderOwner internal constructor(
    internal val identity: TorrentIdentity,
    internal val token: String,
    internal val place: String
) {
    internal fun confirmsFileReadback(observed: LocalFolderOwner?, rebinding: Boolean): Boolean =
        !rebinding && this == observed

    override fun toString() = "Local storage registration"
}

/** A complete copy of one stopped job's payload, made for "Move files to another place". */
internal data class LocalRelocationCopy(
    val infoHash: String,
    val original: File,
    val destination: File,
    val originals: List<LocalPayloadCopy.Original>,
    val created: List<LocalPayloadCopy.Created>,
    val bytes: Long,
    val candidate: LocalMovedFolderFinder.Candidate
) {
    /** Match the entire copy receipt in native payload order before using either side. */
    fun pairedFiles(): List<LocalPayloadCopy.Created>? {
        val review = candidate.rebindReview ?: return null
        val files = created.filterNot { it.folder }
        if (infoHash != review.identity.legacyLocator() || original != review.original ||
            destination != candidate.saveFolder || files.isEmpty() || files.size != originals.size ||
            files.size != candidate.total || files.size != candidate.seen.size ||
            files.distinctBy { it.path }.size != files.size) return null
        for ((index, file) in files.withIndex()) {
            val source = originals[index]
            val seen = candidate.seen[index]
            if (file.path != source.path || file.path != seen.path || file.sha256 == null ||
                file.sha256 != source.sha256 || file.identity?.backing?.size != seen.length ||
                source.identity.backing.size != seen.length) return null
        }
        return files
    }
}

/** Outcome of removing the original files after a verified move. */
internal sealed interface LocalOriginalRemoval {
    /** [keptFolders]: folders left because they still hold something else. */
    data class Removed(val files: Int, val bytes: Long, val keptFolders: Int) : LocalOriginalRemoval
    data class Refused(val reason: String) : LocalOriginalRemoval
    /** Some files were removed and then one could not be; [removed] of the total are gone. */
    data class Partial(val removed: Int, val total: Int, val reason: String) : LocalOriginalRemoval
}

/** Outcome of pointing a stopped job at the folder its files were moved to. */
internal sealed interface LocalMovedFolderRebind {
    /** [persisted]: the new folder was written to resume data; [untouched]: found files unchanged. */
    data class Rebound(val saveFolder: File, val persisted: Boolean, val untouched: Boolean) : LocalMovedFolderRebind
    data class Refused(val reason: String) : LocalMovedFolderRebind
    data class Uncertain(val reason: String) : LocalMovedFolderRebind
}

data class LocalCommandResult(
    val outcome: LocalCommandOutcome,
    val status: LocalTransferStatus?,
    val refusalReason: String? = null
)

/** Exact v1 identity-gated, stopped-only repair of a legacy transfer with no trackers. */
enum class LocalTrackerRepairOutcome { VERIFIED, REFUSED, UNCERTAIN, NOT_FOUND }

/** The longest one file check is waited for. */
private const val MAX_CHECK_MS = 24L * 3_600_000L

sealed class LocalAddResult {
    data class AddedStopped(val status: LocalTransferStatus) : LocalAddResult()
    /** A magnet is fetching only its metadata; it stops by itself before any payload download. */
    data class FetchingMetadata(val status: LocalTransferStatus) : LocalAddResult()
    data class Refused(val reason: String, val alreadyHere: Boolean = false) : LocalAddResult()
}

class LocalTorrentEngine(private val config: LocalEngineConfig = LocalEngineConfig()) : AutoCloseable {
    private val session = object : SessionManager(false) {
        fun libraryBootstrap(): String = defaultDhtBootstrapNodes()
    }
    private val peerReview = LocalPeerReview(this)
    private val peerNetwork = LocalPeerNetworkSettings(config)

    internal fun reviewPeerDefinition(
        request: LocalPeerDefinition, cache: File, peers: List<InetSocketAddress> = emptyList(),
        layerSource: List<PieceBytes>? = null, current: () -> Boolean
    ): ByteArray? = peerReview.fetch(request, cache, peers + request.namedPeers, layerSource) {
        current() && started && effectiveStartHold() == null &&
            pendingVerifiedAdds.isEmpty() && unresolvedVerifiedRestores.isEmpty()
    }

    /** Snapshot the actual session policy while holding the engine monitor. The
     * lookup can keep an otherwise redundant seed connection for BEP 52 hashes. */
    internal fun openPeerReviewSession(hasTrackerOrPeer: Boolean, trackerOnly: Boolean = false): org.libtorrent4j.swig.session? {
        if (!started || effectiveStartHold() != null || session.isPaused ||
            !hasTrackerOrPeer && !session.isDhtRunning) return null
        val native = session.swig() ?: return null
        val flags = org.libtorrent4j.swig.session_handle.save_settings
            .or_(org.libtorrent4j.swig.session_handle.save_dht_state)
            .or_(org.libtorrent4j.swig.session_handle.save_ip_filter)
        val params = native.session_state(flags)
        try {
            val pack = SettingsPack(params.getSettings())
            val listen = settings_pack.string_types.listen_interfaces.swigValue()
            val currentListen = pack.getString(listen)
            val unoccupied = currentListen.split(',').joinToString(",") {
                it.replace(Regex(":\\d+(?=[a-z]*$)"), ":0")
            }
            pack.setString(listen, unoccupied)
            if (trackerOnly) {
                pack.setBoolean(settings_pack.bool_types.enable_dht.swigValue(), false)
                pack.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false)
            }
            pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
            pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
            pack.setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), false)
            pack.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), false)
            pack.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
            pack.connectionsLimit(minOf(16, pack.connectionsLimit()))
            params.setSettings(pack.swig())
            params.set_posix_disk_io_constructor()
            val review = org.libtorrent4j.swig.session(params)
            try {
                if (config.rateLimitLocalPeers || config.peerTuning.limitLan) {
                    val peerClasses = native.get_peer_class_filter()
                    try { review.set_peer_class_filter(peerClasses) } finally { peerClasses.delete() }
                }
                return review
            } catch (failure: Throwable) {
                review.delete()
                throw failure
            }
        } finally { params.delete() }
    }

    private val queueSession = Any()
    // Set only once close() has begun stopping the native session (dependency assurance #2662).
    @Volatile private var nativeStopping = false
    private val alertLoopShutdownGuard = LibtorrentAlertLoopShutdownGuard { nativeStopping }
    /** Diagnostic: whether the libtorrent4j alert-loop shutdown guard is attached to this session. */
    internal var alertLoopGuardInstallation: LibtorrentAlertLoopShutdownGuard.Installation? = null
        private set
    /** Diagnostic: alert-loop shutdown races absorbed by this engine. */
    internal val alertLoopShutdownRacesAbsorbed: Int get() = alertLoopShutdownGuard.absorbed.get()
    // Guarded by its own monitor so the alert thread never needs the engine lock.
    private val handles: MutableMap<String, TorrentHandle> = Collections.synchronizedMap(LinkedHashMap())
    private val reviewSessionId = java.util.UUID.randomUUID().toString()
    private var reviewSequence = 0L
    /** What is remembered per registered transfer, and when each part ends. */
    private val registrations = LocalRegistrationStates()
    private val nativeReviewTokens = registrations.map<String>(LocalRegistrationStates.Ends.WITH_HANDLE, fence = true)
    private fun mintReviewToken(): String = "$reviewSessionId:${++reviewSequence}"
    // Keep timed-out requests pending until their real alert arrives: a late
    // alert must not confirm a different save generation.
    private val pendingSaves = LocalResumeSaveRequests<TorrentHandle>()
    @Volatile private var resumeEvents: LocalResumeStore? = null
    private val resumeRecovery = LocalResumeRecovery()
    /** Set while this device's transfer records are not being saved. */
    internal val savingProblem: LocalSavingProblem? get() {
        val needRestart = layouts.indeterminateCount
        return resumeRecovery.problem?.copy(needRestart = needRestart)
            ?: if (needRestart > 0) LocalSavingProblem(null, retrying = false, needRestart) else null
    }

    // Cache flushes need the same handle-bound completion semantics as resume
    // saves. In particular, a late alert for a removed torrent must never
    // confirm the cache of a replacement with the same infohash.
    private val pendingFlushes = LocalCacheFlushGate<TorrentHandle>(this)
    // libtorrent 2.0 hashes a piece from its in-memory store buffer, so a piece
    // can pass (progress 100%, SEEDING) while its disk write FAILED. For
    // ENOSPC/EACCES/EROFS/EFBIG upstream handle_disk_error() only sets upload
    // mode, with no torrent error; the fenced cache flush still succeeds over
    // a hole that reads back as zeros. Any file_error_alert on this exact
    // native handle therefore revokes "complete on disk" for its lifetime.
    private val storageFileErrors = registrations.map<Pair<TorrentHandle, String>>(LocalRegistrationStates.Ends.WITH_HANDLE)
    @Volatile private var started = false
    /** What peers and trackers last reported as this device's own address. */
    @Volatile private var externalV4: String? = null
    @Volatile private var externalV6: String? = null

    /** Resume files that could not be restored on start; they are left untouched. */
    @Volatile var restoreProblems: List<String> = emptyList()
        private set

    /** Magnets still fetching metadata in upload mode (no payload requests). */
    // An invalid peer response does not establish a permanent failure or permit a retry of Add.
    private val rejectedMetadata: MutableSet<String> = registrations.set(LocalRegistrationStates.Ends.WITH_JOB)
    private val awaitingMetadata: MutableSet<String> = registrations.set(LocalRegistrationStates.Ends.WITH_JOB)
    /** Explicit Add-and-start consent while magnet metadata is still unresolved. */
    private val startWhenMetadataArrives: MutableSet<String> = registrations.set(LocalRegistrationStates.Ends.WITH_JOB)
    /** O222: a magnet's BEP 53 `so=` selection, applied exactly when its metadata arrives. */
    private val magnetSelectOnly = registrations.map<java.util.BitSet>(LocalRegistrationStates.Ends.WITH_JOB, fence = true)
    private class StartNotice(val message: String, val selection: Boolean, val requested: java.util.BitSet? = null)
    private val deferredStartNotices = registrations.map<StartNotice>(LocalRegistrationStates.Ends.WITH_JOB)

    private val magnetCollisionProblems = registrations.map<String>(LocalRegistrationStates.Ends.WITH_JOB)
    // A checked .torrent Add is stopped; another writer may plant a foreign
    // payload file before the FIRST Start. Keep that admission pending until
    // native Start is actually submitted. This is session-only and does NOT
    // prove post-Start/Stop or process-restart ownership.
    private data class CheckedFirstStart(val saveDirectory: File, val paths: List<String>)
    private val checkedFirstStarts = registrations.map<CheckedFirstStart>(LocalRegistrationStates.Ends.WITH_JOB)
    // Guarded by the engine monitor. The native session owns these paused
    // registrations, but commands and ordinary checkpoints only see handles.
    private val pendingVerifiedAdds = HashMap<String, CheckedFirstStart>()
    private val unresolvedVerifiedRestores = HashSet<String>()
    /** Paused native jobs of [pendingVerifiedAdds] whose registration was sent to storage but never confirmed. */
    private val unconfirmedVerifiedAdds = HashMap<String, TorrentHandle>()
    // One implicit stopped-payload check per native Add. The async check may
    // finish before the next UI/worker observation, so native PAUSED/CHECKING
    // flags alone cannot distinguish a new request from a duplicate.
    // Explicit recheckStopped remains a separate user-authorized operation.
    private val stoppedVerificationRequests: MutableSet<String> = registrations.set(LocalRegistrationStates.Ends.WITH_JOB)
    private val checkedStartProblems = LocalStartProblems(registrations)
    private val layouts = LocalFileLayouts(registrations, checkedStartProblems)
    private val UNRESOLVED_RENAME = tr("engine.local_torrent_engine.a_file_rename_did_not_finish_its",
        "A file rename did not finish; its file names need review before Start")
    private val renameJournal: LocalRenameJournal?
        get() = config.stateDirectory?.let { LocalRenameJournal(File(it, "file-renames")) }
    /** O216: the person's upload-only choices; never inferred from the native flag. */
    private val uploadOnlyIntents = LocalUploadOnlyIntents(config.stateDirectory?.let { File(it, "upload-only") })
    private class UnopenedMagnet(val digest: ByteArray, val problem: String)
    private val unopenedMagnets = mutableMapOf<String, UnopenedMagnet>()
    private val magnetOrderIds = registrations.map<String>(LocalRegistrationStates.Ends.WITH_JOB)
    private val pendingRequestWitnesses = registrations.map<ByteArray>(LocalRegistrationStates.Ends.WITH_JOB)
    private val pendingMagnets = LocalPendingMagnets(config.stateDirectory?.let { File(it, "pending-magnets") })
    /** Test seam: runs just before the durable save of a promoted layout. */
    @Volatile internal var promotionSaveFault: ((String) -> Unit)? = null
    /** Test seam: runs just before each file of a rename changes its name. */
    @Volatile internal var renameStepFault: ((Int) -> Unit)? = null
    /** Test seam: invoked after a relink's snapshot commit returns, to model commit-then-throw. */
    @Volatile internal var relinkCommitFault: ((String) -> Unit)? = null
    // The engine monitor owns each retired identity and its native handle.
    // Null is a confirmed invalid handle. The path claim still stays until
    // a deliberate same-identity Add or a fully stopped native session.
    private val retiredNativeHandles = HashMap<String, TorrentHandle?>()
    // Asynchronous native confirmation is never inferred from a vanished
    // session row. Each receipt owns the exact pending flag installed before
    // submitting its single delete_files request.
    private data class PendingDelete(val owner: TorrentIdentity, val completion: CompletableDeferred<Boolean?>)
    private val pendingNativeDeletions = ConcurrentHashMap<String, PendingDelete>()

    // Alert dispatch cannot acquire the engine monitor. A prefix only selects a candidate.
    private fun deletionAlert(hashes: org.libtorrent4j.InfoHash, success: Boolean) {
        deleteAlertsObserved.incrementAndGet()
        val owner = try { LocalResumeIdentity.read(hashes) } catch (_: Exception) { null }
        val key = owner?.legacyLocator()
        val pending = key?.let(pendingNativeDeletions::get)
        if (pending == null || pending.owner != owner || !pendingNativeDeletions.remove(key, pending)) {
            deleteAlertsUnmatched.incrementAndGet()
            return
        }
        pending.completion.complete(success)
    }

    private val deleteAlertsObserved = java.util.concurrent.atomic.AtomicInteger()
    private val deleteAlertsUnmatched = java.util.concurrent.atomic.AtomicInteger()
    /** Diagnostic counts only: no hashes, names, paths or credentials. */
    internal fun nativeDeletionAlertCounts(): Pair<Int, Int> =
        deleteAlertsObserved.get() to deleteAlertsUnmatched.get()
    // Restored stopped jobs must reclaim their declared paths before another
    // checked torrent can reserve the same backing files in this process.
    private val restoredNativeJobs: MutableSet<String> = registrations.set(LocalRegistrationStates.Ends.WITH_HANDLE)
    // A different stopped checked job may target the same EMPTY native paths.
    // Reserve declared paths through Start/Stop, not just until the first Start.
    // This in-session exclusion is NOT a durable native ownership boundary.
    private val checkedPayloadReservations = LocalCheckedPayloadReservations()
    // Metadata-ready upload-only magnets are intentionally persisted paused;
    // native UPLOAD_MODE remains their durable don't-write-payload marker.
    // The next explicit Start rechecks paths, including after process restart.

    @Volatile internal var sessionStatistics: LocalSessionStatistics? = null
        private set

    private val listenerReports = LocalListenerReports()

    // SessionManager retains its Java listener list across stop/start. Register
    // once, on the first start after native initialization, under this monitor.
    private var engineListenerAttached = false
    private val engineListener = object : AlertListener {
        override fun types() = intArrayOf(AlertType.SESSION_STATS.swig(), AlertType.SAVE_RESUME_DATA.swig(),
            AlertType.SAVE_RESUME_DATA_FAILED.swig(), AlertType.METADATA_RECEIVED.swig(),
            AlertType.METADATA_FAILED.swig(), AlertType.CACHE_FLUSHED.swig(), AlertType.TORRENT_DELETED.swig(),
            AlertType.TORRENT_DELETE_FAILED.swig(), AlertType.TORRENT_FINISHED.swig(),
            AlertType.FILE_ERROR.swig(), AlertType.TORRENT_CHECKED.swig(), AlertType.URL_SEED.swig(),
            AlertType.PEER_CONNECT.swig(), AlertType.PEER_DISCONNECTED.swig(), AlertType.TORRENT_NEED_CERT.swig(),
            AlertType.EXTERNAL_IP.swig(), AlertType.LISTEN_SUCCEEDED.swig(), AlertType.LISTEN_FAILED.swig(),
            AlertType.PORTMAP.swig(), AlertType.PORTMAP_ERROR.swig())
        override fun alert(alert: Alert<*>) {
            // Removed handles disappear from handles[] before the async alert.
            // Consume exactly the matching v1 infohash without acquiring the
            // engine monitor (close() may be joining the dispatcher).
            if (listenerReports.take(alert)) return
            when (alert) {
                is org.libtorrent4j.alerts.SessionStatsAlert -> {
                    sessionStatistics?.deliver(alert.timestamp(), alert::value)
                    return
                }
                is org.libtorrent4j.alerts.ExternalIpAlert -> {
                    val seen = alert.externalAddress()
                    if (seen.isV4) externalV4 = seen.toString() else if (seen.isV6) externalV6 = seen.toString()
                    return
                }
                is TorrentDeletedAlert -> {
                    deletionAlert(alert.infoHashes, true)
                    return
                }
                is TorrentDeleteFailedAlert -> {
                    deletionAlert(alert.infoHashes, false)
                    return
                }
            }
            val browserPeer = when (alert) {
                is org.libtorrent4j.alerts.PeerConnectAlert ->
                    if (alert.socketType() == org.libtorrent4j.alerts.SocketType.RTC) 1 else return
                is org.libtorrent4j.alerts.PeerDisconnectedAlert ->
                    if (alert.socketType() == org.libtorrent4j.swig.socket_type_t.rtc.swigValue()) -1 else return
                else -> 0
            }
            val handle = (alert as? TorrentAlert<*>)?.handle() ?: return
            if (alert is org.libtorrent4j.alerts.TorrentNeedCertAlert) {
                // The alert can precede this engine's own handle bookkeeping right after Add.
                val key = synchronized(handles) { handles.entries.firstOrNull { it.value == handle }?.key }
                    ?: try { identity(handle.torrentFile() ?: return) } catch (_: Exception) { return }
                // O223: never take the engine monitor here. A stored credential is applied directly.
                val stored = if (sslListening) try { config.sslCredentials(key) } catch (_: Exception) { null } else null
                if (stored != null) {
                    try {
                        if (applySslCredential(key, handle, stored)) return
                    } finally { stored.wipe() }
                }
                sslNeedsCertificate.add(key)
                return
            }
            val key = synchronized(handles) {
                val registered = handles.entries.firstOrNull { it.value == handle } ?: return
                if (browserPeer != 0) {
                    browserSession(registered.key, registered.value).apply {
                        peers = (peers + browserPeer).coerceIn(0, 1_000_000)
                        if (browserPeer > 0) connections = (connections + 1).coerceAtMost(1_000_000)
                    }
                    return
                }
                registered.key
            }
            if (alert is org.libtorrent4j.alerts.UrlSeedAlert) {
                // Never retain or log the URL, redirect, HTTP response or native error message.
                // Do not acquire the engine monitor from the alert thread.
                val generation = synchronized(handles) {
                    nativeReviewTokens[key]?.takeIf { handles[key] == handle }
                } ?: return
                val address = alert.serverUrl()?.takeIf { it.length in 1..4096 } ?: return
                val id = webSeedObservation(generation, address)
                synchronized(webSeedFailures) {
                    val count = webSeedFailures.remove(id) ?: 0
                    webSeedFailures[id] = count.coerceAtMost(Int.MAX_VALUE - 1) + 1
                    if (webSeedFailures.size > 128) webSeedFailures.remove(webSeedFailures.keys.first())
                }
                return
            }
            if (alert.type() == AlertType.TORRENT_CHECKED) {
                // Checking is complete, even if stop_when_ready fired early
                // while the magnet was still transferring its metadata.
                // The still-set UPLOAD_MODE prevents payload download between
                // this alert and the pause. An explicit Start/Stop or Remove
                // revokes this exact-handle intent before the callback.
                synchronized(handles) {
                    // libtorrent also checks existing files on its own when magnet metadata
                    // arrives and posts TORRENT_CHECKED for that check. If that earlier alert
                    // is dispatched after transitionMagnetMetadata() started our forced
                    // stop_when_ready recheck, pausing here would freeze the forced check
                    // mid-way (a paused torrent never progresses its check): the job stayed
                    // "stopped, checking" indefinitely (intermittent JVM/installed stopped-
                    // magnet tests). Still checking now means this alert is stale; keep the
                    // intent for the real completion, which stop_when_ready also stops.
                    if (handles[key] == handle && stopAfterMagnetCheck[key] == handle &&
                        runCatching {
                            val state = handle.status().state()
                            state == TorrentStatus.State.CHECKING_FILES ||
                                state == TorrentStatus.State.CHECKING_RESUME_DATA
                        }.getOrDefault(false)) return
                    if (handles[key] == handle && stopAfterMagnetCheck.remove(key, handle)) {
                        try {
                            handle.pause()
                            handle.unsetFlags(org.libtorrent4j.TorrentFlags.STOP_WHEN_READY)
                        } catch (_: Exception) {
                            // No false stopped claim; the native state remains
                            // observable. Never blind-retry this mutation.
                        }
                    }
                }
                return
            }
            if (alert.type() == AlertType.FILE_ERROR) {
                // Keep the first failure; it is the one that left bytes unwritten.
                storageFileErrors.putIfAbsent(key, handle to
                    tr("engine.local_torrent_engine.storage_error",
                        "Storage error: {getOrNull}",
                        runCatching { alert.message() }.getOrNull() ?: tr("engine.local_torrent_engine.file_operation_failed",
                        "file operation failed")))
                return
            }
            if (alert.type() == AlertType.CACHE_FLUSHED) {
                pendingFlushes.complete(key, handle)
                return
            }
            if (alert.type() == AlertType.METADATA_FAILED) {
                synchronized(handles) {
                    if (handles[key] == handle && key in awaitingMetadata) rejectedMetadata.add(key)
                }
                return
            }
            if (alert.type() == AlertType.METADATA_RECEIVED) {
                // Metadata discovery uses upload-only mode, never payload pieces.
                // A prior reviewed Add-and-start permits downloading AFTER the
                // metadata arrives. Otherwise stop and require manual Start.
                transitionMagnetMetadata(key, handle)
                return
            }
            if (alert.type() == AlertType.TORRENT_FINISHED) {
                // Upstream libtorrent guidance (and qBittorrent / client_test):
                // persist resume data when a torrent finishes. Otherwise the
                // newest durable snapshot can be the zero-piece Add/metadata
                // record, and a process death before the post-Stop checkpoint
                // restores a complete payload as 0% (libtorrent trusts resume
                // pieces and does not recheck). Never await in the dispatcher.
                requestCompletionResumeSave(key, handle)
                return
            }
            when (alert.type()) {
                AlertType.SAVE_RESUME_DATA -> settleResumeAlert(key, handle, alert as? SaveResumeDataAlert)
                AlertType.SAVE_RESUME_DATA_FAILED -> settleResumeAlert(key, handle, null)
                else -> Unit
            }
        }
    }

    /** Native alert data is borrowed only for this callback. */
    private fun settleResumeAlert(key: String, handle: TorrentHandle, alert: SaveResumeDataAlert?) {
        val request = pendingSaves.pendingFor(key, handle) ?: return
        var persisted = false
        try {
            val params = alert?.params() ?: return
            // A magnet still waiting for its metadata has no restorable resume data.
            val info = params.torrentInfo?.takeIf { it.isValid } ?: return
            val native = persistableResume(params)
            if (native == null) {
                oversizedResumeRefusals.incrementAndGet()
                return
            }
            // Remove uses the same handle fence before recording retirement.
            LocalResumeWriteFence.writeIfCurrent(handles, key, handle) {
                if (layouts.isIndeterminate(key) || pendingSaves.pendingFor(key, handle) !== request ||
                    layouts.staged(key) !== request.promotion) return@writeIfCurrent
                val record = request.promotion ?: layouts[key]
                val selection = deferredStartNotices[key]?.takeIf { it.selection }
                val digest = pendingRequestWitnesses[key]
                val bytes = LocalRetainedFileMap.amend(
                    native, record, magnetOrderIds[key], digest,
                    selectionNeedsReview = selection != null, requestedSelection = selection?.requested
                ) ?: return@writeIfCurrent
                if (!currentMagnetRequest(key, handle, params)) return@writeIfCurrent
                writeResume(key, bytes)
                persisted = true
                resumeRecovery.confirmed()
                bindMetadataIdentity(key, bytes, params, info)
                // Only the accepted resume record can retire the pending magnet.
                if (currentMagnetRequest(key, handle) && pendingMagnets.present(key) &&
                    pendingMagnets.clearMatching(key, LocalResumeIdentity.read(info),
                        File(params.savePath), digest)) pendingRequestWitnesses.remove(key)
            }
        } catch (_: Exception) {
            // A failed durable transaction cannot confirm a new resume record.
        } finally {
            if (resumeEvents?.uncertain == false) resumeRecovery.answered(key)
            if (pendingSaves.completeRequest(key, request, persisted) && request.saveAgainAfterCompletion)
                requestCompletionResumeSave(key, handle)
        }
    }

    // A Start-off magnet can already be downloading metadata when the
    // edge-triggered STOP_WHEN_READY flag is set. Native may fire/clear it
    // before the resume() required to check existing files. Preserve the
    // explicit stopped intent for the exact handle through TORRENT_CHECKED.
    private val stopAfterMagnetCheck = registrations.map<TorrentHandle>(LocalRegistrationStates.Ends.WITH_JOB)

    /**
     * Non-blocking, handle-fenced completion checkpoint; safe on the alert
     * dispatcher. [alertHandle] only identifies the job: an alert's handle
     * wraps native memory owned by that alert, which is released with its
     * batch, so the pending request must hold the session's own handle.
     */
    private fun requestCompletionResumeSave(key: String, alertHandle: TorrentHandle) {
        if (config.stateDirectory == null) return
        synchronized(handles) {
            val handle = handles[key] ?: return
            if (!started || handle != alertHandle || !handle.isValid || layouts.isStaged(key) ||
                magnetSelectOnly.containsKey(key)) return
            pendingSaves.pendingFor(key, handle)?.let {
                it.saveAgainAfterCompletion = true
                return
            }
            pendingSaves.acquire(key, handle) {
                handle.saveFlushedResume()
            }
        }
    }

    /**
     * Metadata-ready magnets must verify their prospective native paths stay
     * inside the chosen Place. Existing regular files may be rechecked/replaced
     * as normal torrent payload, including after deferred metadata arrival.
     */
    private fun transitionMagnetMetadata(key: String, handle: TorrentHandle) {
        // The alert dispatcher must never acquire the engine monitor: close()
        // holds it while joining that dispatcher. Share only the handle lock
        // with command submission and handle retirement (engine -> handles).
        synchronized(handles) {
            if (!started || handles[key] != handle || !handle.isValid || !awaitingMetadata.remove(key)) return
            rejectedMetadata.remove(key)
            val autoStart = startWhenMetadataArrives.remove(key)
            val requested = magnetSelectOnly.remove(key)
            val selectionHold = requested?.let { applyMagnetSelectOnly(it, handle) }
            val problem = inspectMagnetCollision(key, handle)
            if (problem != null) magnetCollisionProblems[key] = problem
            else magnetCollisionProblems.remove(key)
            val startHold = selectionHold ?: if (autoStart && problem == null) magnetQueueHold(key) else null
            if (startHold != null) deferredStartNotices[key] = StartNotice(startHold, selectionHold != null, requested)
            if (problem != null || !autoStart || startHold != null || effectiveStartHold() != null) {
                // Don't clear UPLOAD_MODE while the native pause is still
                // asynchronous. A paused magnet can persist and be revived
                // only by a *fresh* path survey on explicit Start.
                if (problem == null && magnetHasReadableExistingPayload(handle)) {
                    // "Stopped after verification" for a Start-off magnet over files already
                    // at its exact paths: libtorrent's own check (peers disconnected while
                    // checking) stops the job itself before any transfer. Never a Start.
                    stopAfterMagnetCheck[key] = handle
                    if (!StoppedCheck.begin(handle.stoppedCheck(), queueCheck = true))
                        stopAfterMagnetCheck.remove(key, handle)
                } else {
                    stopAfterMagnetCheck.remove(key, handle)
                    handle.pause()
                }
            } else {
                // O216: the person's upload-only choice outlives the engine's metadata hold.
                if (!uploadOnlyIntents.present(key)) handle.unsetFlags(org.libtorrent4j.TorrentFlags.UPLOAD_MODE)
                handle.resume()
            }
            keepMetadataPeers()
            requestMetadataResumeSave(key, handle)
        }
    }

    /**
     * A magnet waits for its metadata in upload-only mode. libtorrent would close its connection to a complete
     * peer as "upload to upload" the moment the metadata lands, before that hold is released, and not dial it
     * again for a minute. Its only source may never dial back, so such connections stay open just that long.
     */
    private fun keepMetadataPeers(adding: Boolean = false) = synchronized(awaitingMetadata) {
        session.applySettings(SettingsPack().apply {
            setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), !adding && awaitingMetadata.isEmpty())
        })
    }

    /** Alert thread, under handles only. Never call a synchronized engine method here.
     * The magnet already occupies a metadata connection. Count the other jobs before
     * releasing its payload hold, including manual starts and stalled transfers. */
    private fun magnetQueueHold(key: String): String? {
        val unknown = tr("engine.local_torrent_engine.payload_start_held_because_queue_capacity_could",
            "Payload Start held because queue capacity could not be confirmed. Review Start in Transfers.")
        return try {
            if (session.isPaused) return unknown
            val settings = session.settings() ?: return unknown
            var active = 0
            var downloads = 0
            var checking = 0
            for ((other, job) in handles) {
                if (other == key) continue
                if (!job.isValid) return unknown
                // A recent manual start or pause may still be absent from the wrapper cache.
                val state = job.withBasicNativeStatus {
                    if (it.runFlags().paused) null else transferState(it.state())
                } ?: continue
                active++
                when (state) {
                    LocalTransferState.DOWNLOADING, LocalTransferState.DOWNLOADING_METADATA -> downloads++
                    LocalTransferState.CHECKING -> checking++
                    LocalTransferState.SEEDING, LocalTransferState.FINISHED -> Unit
                    else -> return unknown
                }
            }
            val full = buildList {
                fun checkLimit(label: String, used: Int, limit: Int) {
                    if (limit != -1 && used >= limit) add("$label $used/$limit")
                }
                checkLimit(tr("common.downloads", "Downloads"), downloads, settings.activeDownloads())
                checkLimit(tr("common.overall", "Overall"), active, settings.activeLimit())
                checkLimit(tr("common.checking_2", "Checking"), checking, settings.activeChecking())
            }
            if (session.isPaused) return unknown
            if (full.isEmpty()) null else tr("engine.local_torrent_engine.payload_start_held_at_metadata_arrival_review",
                "Payload Start held at metadata arrival. {full}. Review Start in Transfers.",
                full.joinToString(" · "))
        } catch (_: Exception) { unknown }
    }

    /**
     * O222: libtorrent turns `so=` into a priority list that ends at the highest selected index, so
     * any later file stays wanted. BEP 53 selects only the listed files: once metadata is known, and
     * before any Start, every listed file that exists is wanted and every other file is not. A
     * selection with no match keeps the historical editable default, but never authorizes
     * automatic Start. Partial matches and uncertain native priorities also require review.
     */
    private fun applyMagnetSelectOnly(selected: java.util.BitSet, handle: TorrentHandle): String? {
        val hold = tr("engine.local_torrent_engine.payload_start_held_the_magnets_file_selection",
            "Payload Start held. The magnet’s file selection could not be confirmed. Review files in Details before starting.")
        return try {
            val info = handle.torrentFile()?.takeIf { it.isValid } ?: return hold
            val files = info.files()
            val count = files.numFiles()
            if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count)) return hold
            var matched = 0
            val wanted = BooleanArray(count) { index ->
                val match = selected[index] && !files.padFileAt(index)
                if (match) matched++
                match
            }
            handle.prioritizeFiles(Array(count) {
                if (matched == 0 || wanted[it]) Priority.DEFAULT else Priority.IGNORE
            })
            if (matched != selected.cardinality()) return LocalMagnetSelection.mismatch(selected, wanted)
            // Native disk completion posts back to the session. Give it one more
            // dispatch if the first snapshot predates the change. Never sleep on the alert thread.
            repeat(2) {
                val priorities = handle.filePriorities()
                if (priorities.size == count && wanted.indices.all { i ->
                        files.padFileAt(i) || (priorities[i] != Priority.IGNORE) == wanted[i]
                    }) return null
            }
            hold
        } catch (_: Exception) { hold }
    }

    /** Read-only: readable regular files already exist at this magnet's exact declared paths. */
    private fun magnetHasReadableExistingPayload(handle: TorrentHandle): Boolean = try {
        val paths = handle.torrentFile()?.files()?.nativePayloadPaths()
        if (paths == null) false else {
            val root = File(handle.savePath())
            val survey = LocalPayloadCollisionSurvey.inspect(root, paths)
            survey is LocalPayloadCollisionSurvey.Result.ExistingPaths && unreadableExistingPayload(root, survey) == null
        }
    } catch (_: Exception) { false }

    private fun currentMagnetRequest(key: String, handle: TorrentHandle, saved: AddTorrentParams? = null): Boolean {
        return try {
            // A restored resume has no live request witness. Only startup can reconcile
            // a matching pending record. A conflicting or unreadable record must survive.
            val witness = pendingRequestWitnesses[key] ?: return !pendingMagnets.present(key)
            // The status can still carry the proposed hashes. Require the accepted
            // metadata itself and the exact save alert to agree before promotion.
            handle.withBasicNativeStatus { status ->
                val place = File(handle.savePath())
                val live = if (status.hasMetadata() || saved != null) {
                    val info = handle.torrentFile()?.takeIf { it.isValid } ?: return false
                    LocalResumeIdentity.read(info)
                } else null
                if (saved != null && (File(saved.savePath) != place ||
                    saved.torrentInfo?.takeIf { it.isValid }?.let(LocalResumeIdentity::read) != live)) return false
                pendingMagnets.current(key, witness, place, LocalResumeIdentity.read(status.infoHashes), live,
                    saved?.let { LocalResumeIdentity.read(it.infoHashes) })
            }
        } catch (_: Exception) { false }
    }

    private fun inspectMagnetCollision(key: String, handle: TorrentHandle): String? {
        if (!currentMagnetRequest(key, handle))
            return tr("engine.local_torrent_engine.the_saved_magnet_or_its_original_folder",
                "The saved magnet or its original folder changed. Payload Start is held.")
        val paths = try {
            val info = handle.torrentFile() ?: return tr("engine.local_torrent_engine.metadata_file_layout_is_unavailable",
                "Metadata file layout is unavailable")
            info.files().nativePayloadPaths() ?: return tr("engine.local_torrent_engine.torrent_payload_path_count_is_unsupported",
                "Torrent payload path count is unsupported")
        } catch (_: Exception) { return tr("engine.local_torrent_engine.torrent_file_layout_cannot_be_inspected",
            "Torrent file layout cannot be inspected") }
        if (paths.isEmpty()) return tr("engine.local_torrent_engine.torrent_has_no_inspectable_payload_files",
            "Torrent has no inspectable payload files")
        val root = File(handle.savePath())
        when (val survey = LocalPayloadCollisionSurvey.inspect(root, paths)) {
            is LocalPayloadCollisionSurvey.Result.ClearAtObservation -> Unit
            is LocalPayloadCollisionSurvey.Result.ExistingPaths -> Unit
            is LocalPayloadCollisionSurvey.Result.Unknown ->
                return tr("engine.local_torrent_engine.cannot_verify_magnet_payload_paths",
                    "Cannot verify magnet payload paths: {problem}",
                    survey.problem)
        }
        // Metadata becomes available asynchronously. The first metadata
        // callback or explicit Start MUST reserve prospective writer paths
        // before removing UPLOAD_MODE. Otherwise a checked .torrent can hold
        // the same currently empty names and both native handles may write.
        // Rechecking an already reserved magnet at Start must not block itself.
        return when (val admission = checkedPayloadReservations.reserve(
            key, root, paths, allowExistingOwner = true
        )) {
            LocalCheckedPayloadReservations.Result.Reserved -> null
            is LocalCheckedPayloadReservations.Result.Refused -> admission.problem
        }
    }

    /**
     * Resume records reconstruct native handles, not in-process reservations.
     * Reject unsupported/escaping paths and mutually exclusive torrent writers,
     * while allowing ordinary existing regular files at the selected destination.
     * A returned reservation is only a session-local conflict exclusion, not an
     * atomic filesystem ownership or cross-process race guarantee.
     */
    /**
     * A survey is a point-in-time pathname observation, not an access grant.
     * Recheck the surveyed existing regular-file sample before native Start.
     *
     * O_NOFOLLOW blocks a swapped leaf symlink; O_NONBLOCK prevents a swapped
     * FIFO from hanging the command; fstat validates the *opened descriptor*.
     * Check parents again without following symlinks as best-effort containment.
     * As with the survey, this is not an atomic guarantee against external
     * replacement of a parent or loss of access after the check.
     *
     * Internal visibility permits an installed Android negative regression to
     * exercise the exact production probe against disposable FIFO/link paths.
     */
    internal fun canReadExistingPayload(root: File, relative: String): Boolean {
        if (relative.isBlank() || relative.startsWith('/') || relative.contains('\\')) return false
        val parts = relative.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return false
        return try {
            val base = root.toPath().toAbsolutePath().normalize()
            if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(base)) return false
            var path = base
            parts.forEachIndexed { index, segment ->
                path = path.resolve(segment)
                if (!path.startsWith(base)) return false
                if (index < parts.lastIndex &&
                    (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ||
                     Files.isSymbolicLink(path))) return false
            }
            if (Build.VERSION.SDK_INT == 0) {
                // JVM/libtorrent4j native regression tests execute with Android
                // stubs. They still require a real no-follow read, but cannot
                // call android.system.Os. Shipping minSdk=29 always uses the
                // nonblocking kernel descriptor branch below.
                Files.newByteChannel(
                    path, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                ).use { channel -> channel.read(ByteBuffer.allocate(1)) }
                true
            } else {
                val descriptor = PinnedRegularFile.open(path.toFile())
                try {
                    Os.read(descriptor, ByteArray(1), 0, 1)
                    true
                } finally {
                    Os.close(descriptor)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun unreadableExistingPayload(
        root: File, survey: LocalPayloadCollisionSurvey.Result
    ): String? {
        val observed = (survey as? LocalPayloadCollisionSurvey.Result.ExistingPaths)?.paths
            ?: return null
        for (relative in observed) {
            if (!canReadExistingPayload(root, relative)) {
                return tr("engine.local_torrent_engine.existing_payload_cannot_be_opened_for_reading",
                    "Existing payload cannot be opened for reading. Check access to its download folder before starting again")
            }
        }
        return null
    }

    /**
     * The checked first-Start survey of the exact recorded destination: the
     * observed survey (null if not reached) and a refusal reason, if any.
     */
    private fun firstStartSurvey(
        key: String, pending: CheckedFirstStart, handle: TorrentHandle
    ): Pair<LocalPayloadCollisionSurvey.Result?, String?> {
        if (File(handle.savePath()).absolutePath != pending.saveDirectory.absolutePath)
            return null to tr("engine.local_torrent_engine.download_destination_changed_since_add_start_refused",
                "Download destination changed since Add; Start refused")
        val currentPaths = try {
            val storage = handle.torrentFile()?.files() ?: return null to tr("engine.local_torrent_engine.native_file_layout_unavailable_before_start",
                "Native file layout unavailable before Start")
            storage.nativePayloadPaths() ?: return null to tr("engine.local_torrent_engine.native_file_layout_unsupported_before_start",
                "Native file layout unsupported before Start")
        } catch (_: Exception) {
            return null to tr("engine.local_torrent_engine.native_file_layout_unavailable_before_start",
                "Native file layout unavailable before Start")
        }
        if (currentPaths != pending.paths)
            return null to tr("engine.local_torrent_engine.download_file_layout_changed_since_add_start",
                "Download file layout changed since Add; Start refused")
        val survey = LocalPayloadCollisionSurvey.inspect(pending.saveDirectory, pending.paths)
        if (survey !is LocalPayloadCollisionSurvey.Result.Unknown) {
            // The lexical save path can stay identical while a parent alias
            // changes the real directory. Never reacquire a different claim
            // or create a missing claim at the first-Start boundary.
            if (!checkedPayloadReservations.matches(key, pending.saveDirectory, currentPaths))
                return survey to tr("engine.local_torrent_engine.download_path_reservation_changed_since_add_start",
                    "Download path reservation changed since Add; Start refused")
        }
        return survey to when (survey) {
            is LocalPayloadCollisionSurvey.Result.ClearAtObservation -> null
            is LocalPayloadCollisionSurvey.Result.ExistingPaths ->
                unreadableExistingPayload(pending.saveDirectory, survey)
            is LocalPayloadCollisionSurvey.Result.Unknown ->
                tr("engine.local_torrent_engine.cannot_verify_file_paths_before_start",
                    "Cannot verify file paths before Start: {problem}",
                    survey.problem)
        }
    }

    /**
     * "Stopped after verification" for a checked Add that was never started:
     * when readable existing files sit at its exact torrent paths, queue
     * libtorrent's own check with stop_when_ready and return at once. libtorrent
     * reads every piece and pauses itself as it leaves checking, before any peer
     * download or upload; [LocalTransferStatus.stopsAfterCheck] reports the run.
     * Stop overrides it as usual. False (nothing changed) when there is nothing
     * to verify or the first-Start survey refuses the paths. Never retried.
     */
    fun beginStoppedVerification(infoHash: String, registration: LocalTransferStatus? = null): Boolean = try {
        synchronized(this) {
            synchronized(handles) {
                val key = normal(infoHash)
                val handle = handles[key]?.takeIf { started && it.isValid } ?: return false
                if (registration != null && !registration.matchesRegistration(snapshot(key, handle))) return false
                val pending = checkedFirstStarts[key] ?: return false
                if (stoppedVerificationRequests.contains(key)) return false
                val pendingCheck = handle.withBasicNativeStatus { state ->
                    if (!state.runFlags().stopped || !state.hasMetadata() || awaitingMetadata.contains(key)) return false
                    state.state() == TorrentStatus.State.CHECKING_FILES ||
                        state.state() == TorrentStatus.State.CHECKING_RESUME_DATA
                }
                val (survey, problem) = firstStartSurvey(key, pending, handle)
                if (problem != null || survey !is LocalPayloadCollisionSurvey.Result.ExistingPaths)
                    return false
                // Claim the one-shot request BEFORE any native mutation. Even
                // a partial JNI failure might already have queued a check;
                // never re-arm it through an implicit duplicate call.
                if (!stoppedVerificationRequests.add(key)) return false
                // Same ordered start as recheckStopped (see StoppedCheck).
                StoppedCheck.begin(handle.stoppedCheck(), queueCheck = !pendingCheck)
            }
        }
    } catch (_: Exception) { false }

    private fun reserveRestoredJobPaths(key: String, handle: TorrentHandle): Result<LocalEffectivePayloadRoster> {
        val root = File(handle.savePath())
        val declared = try {
            val info = requireNotNull(handle.torrentFile()) { tr("engine.local_torrent_engine.restored_torrent_metadata_is_unavailable",
                "Restored torrent metadata is unavailable") }
            declaredFiles(info.files())
        } catch (_: Exception) {
            return Result.failure(IllegalStateException(tr("engine.local_torrent_engine.restored_torrent_file_paths_cannot_be_inspected",
                "Restored torrent file paths cannot be inspected")))
        }
        // A pending layout claims both its own paths and those of the snapshot it replaced,
        // before any survey: a missing or changed file must not release either claim.
        val claim = pendingClaim(key, declared)?.let { union ->
            when (val held = checkedPayloadReservations.reserve(key, root, union, allowExistingOwner = true)) {
                LocalCheckedPayloadReservations.Result.Reserved -> union
                is LocalCheckedPayloadReservations.Result.Refused ->
                    return Result.failure(IllegalStateException(held.problem))
            }
        }
        val roster = try {
            val layout = layouts[key]
            val reviewed = layout?.map.orEmpty()
            // Independent native readback of the registered layout, in the pinned export form.
            val observed = if (reviewed.isEmpty()) emptyMap() else {
                val native = handle.swig().get_resume_data().get_renamed_files().entries
                    .associate { (k, v) -> k as Int to v as String }
                require(native == LocalRetainedFileMap.nativeExportForm(requireNotNull(layout).nativeOverrides,
                    LocalRetainedFileMap.torrentFolder(declared))) { tr("engine.local_torrent_engine.native_file_layout_differs_from_the_reviewed",
                        "Native file layout differs from the reviewed record") }
                reviewed
            }
            LocalEffectivePayloadRoster.surveyed(root, declared, reviewed, observed)
        } catch (failure: IllegalArgumentException) {
            return Result.failure(failure)
        } catch (_: Exception) {
            return Result.failure(IllegalStateException(tr("engine.local_torrent_engine.native_file_layout_cannot_be_read_back",
                "Native file layout cannot be read back")))
        }
        unreadableExistingPayload(root, roster.survey)?.let {
            return Result.failure(IllegalStateException(it))
        }
        if (claim != null) return Result.success(roster)
        return when (val reserved = checkedPayloadReservations.reserve(
            key, root, roster.backingPaths, allowExistingOwner = true
        )) {
            LocalCheckedPayloadReservations.Result.Reserved -> Result.success(roster)
            is LocalCheckedPayloadReservations.Result.Refused -> Result.failure(IllegalStateException(reserved.problem))
        }
    }

    /** Non-pad Place-relative backing paths of [declared] under [map]. */
    private fun layoutPaths(declared: List<LocalEffectivePayloadRoster.DeclaredFile>, map: Map<Int, String>) =
        declared.indices.filterNot { declared[it].padding }.map { map[it] ?: declared[it].path }

    /** The prior snapshot's layout of a pending record, or null when none is pending. */
    private fun priorLayout(record: LocalRetainedFileMap.Record?): Map<Int, String>? =
        record?.prior?.let { LocalRetainedFileMap.read(it)?.map.orEmpty() }

    /** Both layouts of a pending record, or null when [key] has no pending layout. */
    private fun pendingClaim(key: String, declared: List<LocalEffectivePayloadRoster.DeclaredFile>): List<String>? {
        val record = layouts[key] ?: return null
        val prior = priorLayout(record) ?: return null
        return (layoutPaths(declared, prior) + layoutPaths(declared, record.map)).distinct()
    }

    /** True when every mapped file of [record] is still the reviewed file. */
    private fun backingMatches(root: File, record: LocalRetainedFileMap.Record): Boolean =
        record.identities.all { (index, identity) ->
            val path = record.map[index] ?: return@all false
            LocalBackingIdentity.of(root.toPath().resolve(path)) == identity
        }

    /**
     * Request a non-blocking resume snapshot as soon as magnet metadata exists.
     * The initial Add/metadata callback ordering is asynchronous; both entry
     * points call this, and pendingSaves coalesces duplicates for this handle.
     * Serialize registration against Remove/Close but NEVER await an alert here.
     */
    private fun requestMetadataResumeSave(key: String, candidate: TorrentHandle) {
        if (config.stateDirectory == null) return
        synchronized(handles) {
            // The metadata callback passes an alert-owned handle wrapper whose
            // native storage is freed with its alert batch. A pending request
            // that kept it could never match its completion later, leaving a
            // permanent "prior" save that makes the post-Stop checkpoint time
            // out (#5). Register only the session's own handle.
            val handle = handles[key] ?: return
            if (!started || handle != candidate || !handle.isValid || layouts.isStaged(key)) return
            pendingSaves.acquire(key, handle) {
                handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            }
        }
    }

    fun start() = startWithPeerFilter(null)

    @Synchronized
    internal fun startWithPeerFilter(filter: InitialLocalPeerFilter?) {
        if (started) return
        // Verify the complete app-private resume inventory before starting JNI.
        // A failed File.listFiles() must never masquerade as zero saved jobs.
        val resumeFiles = config.stateDirectory?.let(LocalResumeDirectoryInventory::prepare)
        shareRecovery.clear()
        val store = if (resumeFiles != null) LocalResumeStore.open(
            requireNotNull(config.stateDirectory), resumeFiles) else null
        resumeEvents = store
        resumeRecovery.clear()
        store?.onUncertain {
            // Under the store's lock, possibly on the alert thread: only schedule.
            val wait = resumeRecovery.interrupted()
            scheduleSavingRecovery(wait)
        }
        sslListening = config.sslListen
        val pack = peerNetwork.initial(listenValue(peerNetwork.listenBase(config.requiredRoute)))
        if (!config.allowListenPortFallback) {
            pack.setInteger(settings_pack.int_types.max_retry_port_bind.swigValue(), 0)
            pack.setBoolean(settings_pack.bool_types.listen_system_port_fallback.swigValue(), false)
        }
        val effectivePeers = config.minReconnectSeconds?.let { config.peerTuning.copy(reconnectSeconds = it) }
            ?: config.peerTuning
        effectivePeers.applyTo(pack)
        config.queuePolicy.applyTo(pack)
        if (config.countSlowTransfers)
            pack.setBoolean(settings_pack.bool_types.dont_count_slow_torrents.swigValue(), false)
        // O108: browser (WebRTC) peers only through an explicit per-transfer opt-in, and never ask a STUN
        // server (upstream default) for this device's public address unless that opt-in names one.
        pack.setWebtorrentStunServer("")
        pack.setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(),
            config.allowMultipleConnectionsPerIp)
        pack.setBoolean(settings_pack.bool_types.anonymous_mode.swigValue(), config.anonymousMode)
        config.announcePolicy.applyAtStart(pack)
        LocalWebSeedLimit.applyTo(pack, config.webSeedLimit)
        val params = SessionParams(pack)
        if (config.diskIoMode == LocalDiskIoMode.POSIX) params.setPosixDiskIO()
        if (!engineListenerAttached) {
            session.addListener(engineListener)
            engineListenerAttached = true
        }
        nativeStopping = false
        listenerReports.clear()
        session.start(params)
        alertLoopGuardInstallation = alertLoopShutdownGuard.install(session)
        val limitLan = config.rateLimitLocalPeers || effectivePeers.limitLan
        if (limitLan) LocalPeerClasses.installGlobal { session.swig().set_peer_class_filter(it) }
        started = true
        sessionStatistics = LocalSessionStatistics()
        config.requiredRoute?.let { wanted ->
            if (wanted.held) session.pause()
            appliedRoute = wanted
            if (!routeReadsBack(wanted, 3_000)) holdRoute()
        }
        config.peerProxy?.let { wanted ->
            appliedPeerProxy = wanted
            if (!proxyReadsBack(wanted)) {
                // A start-time proxy that did not read back is replaced by one nothing answers: never direct.
                holdProxy()
            }
        }
        check(transportStatus()?.verified == true) { tr("engine.local_torrent_engine.peer_transport_policy_could_not_be_verified",
            "Peer transport policy could not be verified") }
        check(peerTuning() == effectivePeers.copy(limitLan = limitLan)) { tr("engine.local_torrent_engine.peer_tuning_could_not_be_verified",
            "Peer tuning could not be verified") }
        check(queuePolicy() == config.queuePolicy) { tr("engine.local_torrent_engine.queue_policy_could_not_be_verified",
            "Queue policy could not be verified") }
        if (filter != null && (filter.blocked.isNotEmpty() || filter.allowed.isNotEmpty() || filter.blocklist != null)) {
            check(applyPeerFilter(filter.blocked, filter.blocklist, filter.allowed)) {
                tr("engine.local_torrent_engine.saved_peer_filtering_could_not_be_verified", "Saved peer filtering could not be verified")
            }
        }
        if (store != null) {
            // Only this newly started native session can complete a stranded
            // fsynced REMOVE_INTENT. The previous native session no longer
            // exists, and restore() never reloads pending removal identities.
            // A same-process transient Remove failure must NOT be treated as
            // success here: this runs only once on a fresh engine start.
            restore(store)
            reconcileColdRemovalIntents(store)
            restorePendingMagnets()
            val interval = config.resumeCheckpointIntervalMs
            if (interval > 0) {
                checkpointTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
                    Thread(task, "chunks-resume-checkpoint").apply { isDaemon = true }
                }.also {
                    it.scheduleWithFixedDelay({
                        try {
                            if (resumeRecovery.due()) recoverSaving()
                            checkpointChangedTransfers()
                        } catch (_: Throwable) { }
                    }, interval, interval, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    @Volatile private var checkpointTimer: java.util.concurrent.ScheduledExecutorService? = null

    /**
     * Request (never await) a resume save for each current handle whose
     * durable state changed since its last save, excluding mere transfer
     * counters. Upstream libtorrent and qBittorrent checkpoint the same way;
     * otherwise the newest record of a background download killed before
     * any Stop or screen save is its zero-piece Add snapshot, which libtorrent
     * trusts without recheck, discarding every downloaded piece.
     * The handle-fenced write path is shared with completion saves, so a
     * removed or replaced handle can never be persisted by this request.
     */
    internal fun checkpointChangedTransfers(): Int {
        if (config.stateDirectory == null) return 0
        var requested = 0
        synchronized(handles) {
            if (!started) return 0
            // While storage refuses every save, asking would only discard what libtorrent counts as unsaved.
            if (resumeEvents?.uncertain == true) return 0
            val owed = resumeRecovery.owed(handles.keys)
            for ((key, handle) in handles.entries.toList()) {
                val due = try {
                    handle.isValid && (key in owed || handle.swig().need_save_resume_data(CHECKPOINT_CHANGES))
                } catch (_: Exception) { false }
                if (!due || magnetSelectOnly.containsKey(key) || layouts.isStaged(key) ||
                    pendingSaves.pendingFor(key, handle) != null) continue
                pendingSaves.acquire(key, handle) { handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT) }
                requested++
            }
        }
        return requested
    }

    private fun scheduleSavingRecovery(waitMs: Long) {
        try {
            checkpointTimer?.schedule({ try { if (resumeRecovery.due()) recoverSaving() } catch (_: Throwable) { } },
                waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // The engine is stopping; its next start reads the records again.
        }
    }

    /**
     * Reopen interrupted resume storage without restarting the engine or touching a running transfer. Storage is read
     * outside the engine's locks. Nothing is written until every record is accounted for; then unfinished Removes and
     * unconfirmed registrations are settled from what storage really holds, under the same locks as Remove and every
     * save, and each live transfer is asked for a new checkpoint. A refused snapshot is never replayed.
     * Blocking: never call it on the main thread. False while saving still does not work.
     */
    internal fun recoverSaving(): Boolean {
        val store = resumeEvents ?: return false
        if (store.uncertain && !store.recover()) {
            if (resumeEvents === store) scheduleSavingRecovery(resumeRecovery.failed())
            return false
        }
        if (resumeRecovery.problem?.retrying != true) return true
        synchronized(this) {
            if (!started || resumeEvents !== store) return false
            try {
                finishInterruptedRemovals(store)
                settleUnconfirmedRegistrations(store)
            } catch (_: Exception) {
                // Storage failed again: its listener has already planned the next attempt.
                if (store.uncertain) return false
            }
            resumeRecovery.reopened(synchronized(handles) { handles.toList() }.mapNotNull { (key, handle) ->
                key.takeIf { !layouts.isUnsettled(key) && !magnetSelectOnly.containsKey(key) &&
                    runCatching { handle.status(TorrentHandle.QUERY_NAME).hasMetadata() }.getOrDefault(false) }
            })
        }
        // Another save can have been interrupted meanwhile; its retry must not be lost to this attempt's success.
        if (store.uncertain) {
            scheduleSavingRecovery(resumeRecovery.failed())
            return false
        }
        checkpointChangedTransfers()
        return true
    }

    /**
     * An intent whose transfer is still live was never sent to libtorrent, and its Remove was reported as refused: the
     * transfer stays, and its next checkpoint replaces the intent. Any other intent was sent, so only its record is due.
     */
    private fun finishInterruptedRemovals(store: LocalResumeStore) {
        for (hash in store.pendingRemovals()) {
            if (handles.containsKey(hash) || hash in pendingVerifiedAdds) continue
            store.removeCommit(hash)
            restoreProblems = restoreProblems.filterNot { it == pendingRemovalProblem(hash) }
        }
    }

    /**
     * Until its registration is known, a reviewed v2 Add holds back every other Add. If storage has it, the paused job
     * is published as it would have been; if not, the job leaves the session and keeps its path claim until an Add of
     * the same torrent. It has never started, so no downloaded bytes are involved.
     */
    private fun settleUnconfirmedRegistrations(store: LocalResumeStore) {
        for ((key, handle) in unconfirmedVerifiedAdds.toList()) {
            val saved = store.current(key)
            if (saved != null) {
                val identity = store.boundIdentity(key) ?: continue
                val place = pendingVerifiedAdds[key]?.saveDirectory ?: continue
                publishVerifiedAdd(key, handle, identity, place.absolutePath)
            } else if (store.canRegister(key)) {
                session.remove(handle)
                retiredNativeHandles[key] = handle
                pendingVerifiedAdds.remove(key)
                unconfirmedVerifiedAdds.remove(key)
                registrations.retireJob(key)
            }
        }
    }

    private fun pendingRemovalProblem(hash: String): String =
        tr("engine.local_torrent_engine.pending_remove_completion_requires_storage_recovery",
            "Pending Remove completion requires storage recovery: {hash}", hash)

    /**
     * Finalize owner-authorized Remove intents only after the previous native
     * session is gone and a fresh session has been established. This does not
     * delete any payload and never retries the original native mutation.
     * Other restored jobs remain untouched. If fsynced completion fails,
     * registration stays blocked and the failure remains visible.
     */
    private fun reconcileColdRemovalIntents(store: LocalResumeStore) {
        val problems = restoreProblems.toMutableList()
        val pending = try { store.pendingRemovals() } catch (_: Exception) {
            restoreProblems = problems + tr("engine.local_torrent_engine.pending_remove_state_could_not_be_inspected",
                "Pending Remove state could not be inspected")
            return
        }
        for (hash in pending) {
            if (handles.containsKey(hash) || retiredNativeHandles.containsKey(hash)) {
                problems += tr("engine.local_torrent_engine.pending_remove_still_has_a_native_session",
                    "Pending Remove still has a native session identity: {hash}",
                    hash)
                continue
            }
            try { store.removeCommit(hash) } catch (_: Exception) {
                problems += pendingRemovalProblem(hash)
                // SQLite marks uncertain commits unhealthy until reopened.
                // Never reinterpret or repeatedly write such a transaction.
                break
            }
        }
        restoreProblems = problems
    }

    // Guarded by the engine monitor. A new DHT command, proxy change or retirement ends the old readback.
    private var dhtReadbackGeneration = 0L

    /**
     * Opt-in DHT (and local peer discovery stays off): lets trackerless magnets
     * find peers, at the cost of announcing this device's address to the DHT.
     * Returns the state observed on this command's running session.
     */
    fun setDhtEnabled(enabled: Boolean, readbackTimeoutMs: Long = 5_000): Boolean {
        val generation = synchronized(this) {
            check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
            // F13.01: DHT is never sent through the peer proxy.
            if (enabled && appliedPeerProxy != null) return session.isDhtRunning
            val ticket = ++dhtReadbackGeneration
            peerReview.invalidate()
            session.applySettings(SettingsPack().apply { setEnableDht(enabled) })
            ticket
        }
        val deadline = System.nanoTime() + readbackTimeoutMs * 1_000_000
        while (true) {
            synchronized(this) {
                check(started && generation == dhtReadbackGeneration) { tr("engine.local_torrent_engine.dht_readback_was_superseded",
                    "DHT readback was superseded") }
                val running = session.isDhtRunning
                if (running == enabled || System.nanoTime() >= deadline) return running
            }
            Thread.sleep(25)
        }
    }

    fun isDhtEnabled(): Boolean = started && session.isDhtRunning

    /**
     * Session-wide speed limits in bytes per second; 0 means unlimited. Returns
     * the limits libtorrent reads back. libtorrent's default peer classes leave
     * local-network peers unthrottled unless [LocalEngineConfig.rateLimitLocalPeers].
     */
    @Synchronized
    fun setRateLimits(limits: LocalRateLimits): LocalRateLimits {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        if (rateLimits() != limits) peerReview.invalidate()
        val pack = SettingsPack()
        pack.downloadRateLimit(limits.downloadBytesPerSecond)
        pack.uploadRateLimit(limits.uploadBytesPerSecond)
        session.applySettings(pack)
        return rateLimits()
    }

    fun rateLimits(): LocalRateLimits {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        val current = session.settings()
        return LocalRateLimits(current.downloadRateLimit(), current.uploadRateLimit())
    }

    /**
     * F05.09: the session's peer connection and upload slot limits, as libtorrent reports them now.
     */
    fun connectionLimits(): LocalConnectionLimits {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        val current = session.settings()
        return LocalConnectionLimits(current.connectionsLimit(),
            current.getInteger(settings_pack.int_types.unchoke_slots_limit.swigValue()),
            LocalPeerTuning.rateBased(current))
    }

    /** F05.09: apply both limits and return the read-back values; the caller compares them with what it asked. */
    @Synchronized
    fun setConnectionLimits(limits: LocalConnectionLimits): LocalConnectionLimits {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        if (connectionLimits() != limits) peerReview.invalidate()
        val pack = SettingsPack()
        pack.connectionsLimit(limits.connections)
        pack.setInteger(settings_pack.int_types.unchoke_slots_limit.swigValue(), limits.unchokeSlots)
        session.applySettings(pack)
        return connectionLimits()
    }

    /** F13.01: the proxy every peer and tracker connection uses now, as read back; null for direct. */
    @Volatile private var appliedPeerProxy: LocalPeerProxy? = null

    fun peerProxy(): LocalPeerProxy? = appliedPeerProxy

    /** O224: the running session's anonymous-mode setting, read from native settings; null when unreadable. */
    fun anonymousMode(): Boolean? = try {
        if (!started) null
        else session.settings()?.getBoolean(settings_pack.bool_types.anonymous_mode.swigValue())
    } catch (_: Exception) { null }

    /**
     * O224: turn libtorrent anonymous mode on or off for the running session. True only when a
     * fresh native settings read shows the requested value. It affects connections and tracker
     * requests made afterwards; peers already connected keep what they were told.
     */
    fun setAnonymousMode(on: Boolean): Boolean =
        // O108: browser signaling would identify this device; end it before anonymous mode.
        setBrowserSensitivePolicy(retireBrowser = on) {
            session.applySettings(SettingsPack().apply {
                setBoolean(settings_pack.bool_types.anonymous_mode.swigValue(), on)
            })
            anonymousMode() == on
        }

    @Synchronized
    internal fun webSeedLimit(): Int? = if (started) session.settings()?.let(LocalWebSeedLimit::read) else null

    @Synchronized
    internal fun setWebSeedLimit(target: Int): Boolean {
        if (!started || target !in LocalWebSeedLimit.range) return false
        session.applySettings(SettingsPack().also { LocalWebSeedLimit.applyTo(it, target) })
        return webSeedLimit() == target
    }

    @Synchronized
    internal fun announcePolicy(): LocalAnnouncePolicy? = try {
        if (started) session.settings()?.let { pack ->
            val expected = config.announcePolicy.bootstrap
            if (pack.dhtBootstrapNodes != expected.ifEmpty { session.libraryBootstrap() }) null
            else LocalAnnouncePolicy.read(pack).copy(bootstrap = expected)
        } else null
    } catch (_: Exception) { null }

    internal fun setAnnouncePolicy(policy: LocalAnnouncePolicy): Boolean {
        if (policy.bootstrap != config.announcePolicy.bootstrap) return false
        // O108: browser signaling sits in its own tier and is reached only while every tier is announced.
        return setBrowserSensitivePolicy(retireBrowser = !policy.allTiers) {
            session.applySettings(SettingsPack().also { policy.applyTo(it) })
            announcePolicy() == policy
        }
    }

    /** The engine may serve reads and Stop while the exact Browser Peer retirements settle. */
    private fun setBrowserSensitivePolicy(retireBrowser: Boolean, applyAndRead: () -> Boolean): Boolean {
        val ticket = PeerNetworkReadback(tr("engine.local_torrent_engine.waiting_for_chunks_to_verify_peer_privacy",
            "Waiting for Chunks to verify peer privacy settings."))
        try {
            val pending = synchronized(this) {
                if (!started || pendingPeerNetworkReadback != null) return false
                if (!retireBrowser) {
                    peerReview.invalidate()
                    return applyAndRead()
                }
                pendingPeerNetworkReadback = ticket
                beginBrowserRetirement() ?: return false
            }
            if (!awaitBrowserRetirement(pending) { pendingPeerNetworkReadback === ticket }) return false
            return synchronized(this) {
                if (pendingPeerNetworkReadback !== ticket) return false
                peerReview.invalidate()
                applyAndRead()
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (_: Exception) {
            return false
        } finally {
            synchronized(this) {
                if (pendingPeerNetworkReadback === ticket) pendingPeerNetworkReadback = null
            }
        }
    }

    @Synchronized
    internal fun transportStatus(): LocalTransportStatus? {
        if (!started) return null
        val settings = session.settings() ?: return null
        val proxied = settings.getInteger(settings_pack.int_types.proxy_type.swigValue()) !=
            settings_pack.proxy_type_t.none.swigValue()
        if (proxied != (appliedPeerProxy != null)) return null
        return LocalTransportStatus(config.transports, proxied, LocalPeerTransports.read(settings))
    }

    private fun proxyReadsBack(proxy: LocalPeerProxy): Boolean =
        awaitNativeReadback(3_000) { matchesRunningProxy(proxy) }

    private fun matchesRunningProxy(proxy: LocalPeerProxy): Boolean =
        peerNetwork.matchesProxy(session.settings(), proxy) &&
            !session.isDhtRunning &&
            // With direct peers libtorrent keeps its listen socket but cannot accept incoming peers.
            (!proxy.carries.peers || listenPort() == 0 && sslListenPort() == 0)

    private fun holdProxy() {
        proxyReadbackHeld = true
        appliedPeerProxy = LocalPeerProxy.UNREACHABLE
        session.pause()
        session.applySettings(peerNetwork.proxy(LocalPeerProxy.UNREACHABLE))
    }

    private fun releaseProxyHold() {
        if (!proxyReadbackHeld) return
        session.resume()
        proxyReadbackHeld = false
    }

    /** F13.01: take the native admission and readback in one command. A direct connection
     * that is already open cannot be redirected by applying a new proxy. */
    internal fun setPeerProxy(proxy: LocalPeerProxy?): LocalPeerProxyChange {
        val ticket = PeerNetworkReadback(tr("engine.local_torrent_engine.waiting_for_chunks_to_verify_the_peer",
            "Waiting for Chunks to verify the peer proxy."))
        var dispatched = false
        var verified = false
        try {
            val browserPending = synchronized(this) {
                check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
                if (pendingPeerNetworkReadback != null) return LocalPeerProxyChange.REFUSED
                if (appliedRoute != null) return if (proxy == null) LocalPeerProxyChange.VERIFIED else LocalPeerProxyChange.REFUSED
                if (proxy == null) {
                    pendingPeerNetworkReadback = ticket
                    dispatched = appliedPeerProxy != null || proxyReadbackHeld
                    peerReview.invalidate()
                    dhtReadbackGeneration++
                    session.applySettings(peerNetwork.proxy(null))
                    val settings = session.settings()
                    if (!peerNetwork.isDirect(settings) || !peerNetwork.matchesProxy(settings, null))
                        return LocalPeerProxyChange.UNCONFIRMED
                    releaseProxyHold()
                    appliedPeerProxy = null
                    verified = true
                    return LocalPeerProxyChange.VERIFIED
                }
                if (hasRunningOrQueuedTransfers()) return LocalPeerProxyChange.ACTIVE_TRANSFERS
                // WebRTC does not use the proxy. Block new peers and sharing while retiring it.
                pendingPeerNetworkReadback = ticket
                beginBrowserRetirement() ?: return LocalPeerProxyChange.REFUSED
            }
            if (!awaitBrowserRetirement(browserPending) { pendingPeerNetworkReadback === ticket })
                return LocalPeerProxyChange.REFUSED
            val wanted = checkNotNull(proxy)
            synchronized(this) {
                if (pendingPeerNetworkReadback !== ticket) return LocalPeerProxyChange.UNCONFIRMED
                if (hasRunningOrQueuedTransfers()) return LocalPeerProxyChange.ACTIVE_TRANSFERS
                dispatched = true
                appliedPeerProxy = wanted
                peerReview.invalidate()
                dhtReadbackGeneration++
                session.applySettings(peerNetwork.proxy(wanted))
            }
            verified = awaitNativeReadback(3_000) {
                synchronized(this) {
                    if (pendingPeerNetworkReadback !== ticket) return LocalPeerProxyChange.UNCONFIRMED
                    if (!matchesRunningProxy(wanted)) return@synchronized false
                    releaseProxyHold()
                    true
                }
            }
            return if (verified) LocalPeerProxyChange.VERIFIED else LocalPeerProxyChange.UNCONFIRMED
        } finally {
            synchronized(this) {
                if (pendingPeerNetworkReadback === ticket) {
                    try {
                        if (dispatched && !verified) holdProxy()
                    } finally {
                        pendingPeerNetworkReadback = null
                    }
                }
            }
        }
    }

    /** O074: the VPN-required route the session is bound to now, as read back; null when none is required. */
    @Volatile private var appliedRoute: LocalRequiredRoute? = null

    // The current native command owns the readback until it settles or the session retires.
    private class PeerNetworkReadback(val hold: String, val vpn: Boolean = false)

    @Volatile private var pendingPeerNetworkReadback: PeerNetworkReadback? = null
    @Volatile private var proxyReadbackHeld = false

    fun requiredRoute(): LocalRequiredRoute? =
        if (pendingPeerNetworkReadback?.vpn == true) LocalRequiredRoute.HELD else appliedRoute

    private fun effectiveStartHold(): String? = config.startHold() ?: pendingPeerNetworkReadback?.hold ?: when {
        proxyReadbackHeld -> tr("engine.local_torrent_engine.waiting_for_a_verified_peer_proxy_setting",
            "Waiting for a verified peer proxy setting.")
        appliedRoute?.held == true -> tr("engine.local_torrent_engine.waiting_for_a_vpn_vpn_required_is",
            "Waiting for a VPN. VPN required is on, and Android does not report a VPN as Chunks' network.")
        else -> null
    }

    private fun routeReadsBack(route: LocalRequiredRoute, timeoutMs: Long): Boolean =
        awaitNativeReadback(timeoutMs) {
            matchesBoundRoute(route, listenValue(peerNetwork.listenBase(route)))
        }

    private fun matchesBoundRoute(route: LocalRequiredRoute, listen: String): Boolean =
        peerNetwork.matchesRoute(session.settings(), route, listen) &&
            session.isPaused == route.held &&
            (if (route.held) listenPort() == 0 && sslListenPort() == 0 else listenPort() > 0)

    /** Some setters only publish native state asynchronously and provide no settlement alert. */
    private inline fun awaitNativeReadback(timeoutMs: Long, matches: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (matches()) return true
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return false
            java.util.concurrent.TimeUnit.NANOSECONDS.sleep(minOf(25_000_000L, remaining))
        }
    }

    /** Fail closed: pause first, then leave no listening socket and no address an outgoing socket can use. */
    private fun holdRoute() {
        appliedRoute = LocalRequiredRoute.HELD
        session.pause()
        session.applySettings(peerNetwork.route(LocalRequiredRoute.HELD,
            listenValue(peerNetwork.listenBase(LocalRequiredRoute.HELD))))
    }

    /**
     * O074 / F13.03: require this route (bind to its VPN addresses, or hold when it has none), or clear the
     * requirement with null. The session is paused before any change, so connections made from a previous
     * address end. A proposed bound route is resumed for a native listener check. Until it settles, new
     * connection admission stays closed while reads and Stop remain available. Failure leaves the session held.
     */
    fun setRequiredRoute(route: LocalRequiredRoute?, readbackTimeoutMs: Long = 5_000): Boolean {
        val ticket = PeerNetworkReadback(tr("engine.local_torrent_engine.waiting_for_chunks_to_verify_the_vpn",
            "Waiting for Chunks to verify the VPN route."), vpn = true)
        var verified = false
        try {
            val browserPending = synchronized(this) {
                check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
                if (appliedPeerProxy != null || pendingPeerNetworkReadback != null) return false
                pendingPeerNetworkReadback = ticket
                session.pause()
                // WebRTC is not bound to the VPN.
                if (route == null) null else beginBrowserRetirement() ?: return false
            }
            if (browserPending != null &&
                !awaitBrowserRetirement(browserPending) { pendingPeerNetworkReadback === ticket }) return false
            val listen = synchronized(this) {
                if (pendingPeerNetworkReadback !== ticket) return false
                peerReview.invalidate()
                val wanted = listenValue(peerNetwork.listenBase(route))
                session.applySettings(peerNetwork.route(route, wanted))
                if (route == null) {
                    if (!peerNetwork.matchesRoute(session.settings(), null, wanted)) return false
                    session.resume()
                    appliedRoute = null
                    verified = true
                    return true
                }
                if (!route.held) {
                    if (!peerNetwork.matchesRoute(session.settings(), route, wanted)) return false
                    session.resume()
                }
                wanted
            }
            val bound = checkNotNull(route)
            return awaitNativeReadback(readbackTimeoutMs) {
                synchronized(this) {
                    if (pendingPeerNetworkReadback !== ticket) return false
                    if (!matchesBoundRoute(bound, listen)) return@synchronized false
                    appliedRoute = bound
                    verified = true
                    true
                }
            }
        } finally {
            synchronized(this) {
                if (pendingPeerNetworkReadback === ticket) {
                    try {
                        if (!verified) holdRoute()
                    } finally {
                        pendingPeerNetworkReadback = null
                    }
                }
            }
        }
    }

    /** The bound TCP listen port, or 0 if the session is not listening. */
    fun listenPort(): Int = session.swig()?.listen_port() ?: 0

    @Synchronized
    internal fun listenPortIfBound(): Int? {
        if (!started) return null
        return session.swig()?.takeIf { it.is_listening() }?.listen_port()?.takeIf { it in 1..65535 }
    }

    /** O223: the bound SSL listen port, or 0 when no SSL peer can connect in. */
    fun sslListenPort(): Int = session.swig()?.ssl_listen_port() ?: 0

    // O223: SSL listeners stay for the rest of this session once on. Only the
    // plain listen value is route- or config-owned; the SSL entries follow it.
    @Volatile private var sslListening = false
    private val sslNeedsCertificate: MutableSet<String> = registrations.set(LocalRegistrationStates.Ends.WITH_JOB)
    // Native handle ids: alert handles must not be retained past their callback.
    private val sslInstalled = registrations.map<Long>(LocalRegistrationStates.Ends.WITH_JOB)

    private fun forgetSsl(key: String) {
        sslInstalled.remove(key)
        sslNeedsCertificate.remove(key)
    }

    private fun listenValue(base: String) = if (sslListening) LocalSslTorrents.withSslListeners(base) else base

    private val sslInstallCommands = Any()

    /** Called under the engine monitor, using the current VPN binding in the requested value. */
    private fun enableSslListening() {
        if (sslListening) return
        session.applySettings(SettingsPack().also {
            it.setString(settings_pack.string_types.listen_interfaces.swigValue(),
                LocalSslTorrents.withSslListeners(peerNetwork.listenBase(appliedRoute)))
        })
        sslListening = true
    }

    private fun sslListenerVerified(): Boolean =
        session.settings().getString(settings_pack.string_types.listen_interfaces.swigValue()) ==
            listenValue(peerNetwork.listenBase(appliedRoute)) &&
            (appliedPeerProxy != null || appliedRoute?.held == true || session.isPaused || sslListenPort() > 0)

    private fun applySslCredential(key: String, handle: TorrentHandle, credential: LocalSslCredential): Boolean = try {
        LocalSslTorrents.giveCredential(handle, credential)
        sslInstalled[key] = handle.swig().id()
        sslNeedsCertificate.remove(key)
        true
    } catch (_: Exception) {
        false
    }

    /** O223: the transfer's SSL root and certificate state, or null for an ordinary torrent. */
    fun sslStatus(infoHash: String): LocalSslStatus? {
        val key = normal(infoHash)
        val handle = handles[key] ?: return null
        val root = LocalSslTorrents.rootCertificate(handle.torrentFile()) ?: return null
        // Retry a stored certificate the engine asked for when none could be applied then.
        if (sslListening && sslInstalled[key] != handle.swig().id() && key in sslNeedsCertificate) {
            val stored = try { config.sslCredentials(key) } catch (_: Exception) { null }
            if (stored != null) try {
                if (handles[key] == handle) applySslCredential(key, handle, stored)
            } finally { stored.wipe() }
        }
        val port = sslListenPort()
        return LocalSslStatus(root, key in sslNeedsCertificate, sslInstalled[key] == handle.swig().id(),
            sslListening && port > 0, port)
    }

    /**
     * O223: give one reviewed SSL transfer the person's certificate and key, in memory only. The
     * caller has checked that the certificate chains to [expectedRoot]; this checks the live root
     * and registration again. libtorrent cannot read a certificate back, so INSTALLED means given.
     */
    fun installSslCertificate(
        row: LocalTransferStatus, expectedRoot: String, credential: LocalSslCredential
    ): LocalSslOutcome = synchronized(sslInstallCommands) {
        val key = normal(row.infoHash)
        val handle = synchronized(this) {
            if (!started) return LocalSslOutcome.UNAVAILABLE
            if (pendingPeerNetworkReadback != null) return LocalSslOutcome.NOT_LISTENING
            val current = handles[key] ?: return LocalSslOutcome.NOT_FOUND
            val live = status(key) ?: return LocalSslOutcome.NOT_FOUND
            if (live.nativeReviewToken != row.nativeReviewToken || live.savePath != row.savePath)
                return LocalSslOutcome.CHANGED
            val root = LocalSslTorrents.rootCertificate(current.torrentFile()) ?: return LocalSslOutcome.NOT_SSL
            if (root != expectedRoot) return LocalSslOutcome.CHANGED
            enableSslListening()
            current
        }
        val deadline = System.nanoTime() + 3_000_000_000L
        do {
            synchronized(this) {
                if (!started || handles[key] !== handle || !handle.isValid) return LocalSslOutcome.UNAVAILABLE
                if (nativeReviewTokens[key] != row.nativeReviewToken || handle.savePath() != row.savePath)
                    return LocalSslOutcome.CHANGED
                if (pendingPeerNetworkReadback == null && sslListenerVerified()) {
                    return if (applySslCredential(key, handle, credential)) LocalSslOutcome.INSTALLED
                        else LocalSslOutcome.UNAVAILABLE
                }
            }
            if (System.nanoTime() >= deadline) break
            Thread.sleep(25)
        } while (true)
        LocalSslOutcome.NOT_LISTENING
    }

    /** F04.11: the exact addresses the session's IP filter blocks, as last applied and read back. */
    @Volatile private var appliedPeerBlocks: Set<String> = emptySet()

    fun blockedPeerAddresses(): Set<String> = appliedPeerBlocks

    /** F04.12: the person's chosen blocklist, as last read back from the engine's filter. */
    @Volatile private var appliedBlocklist: LocalPeerBlocklist? = null

    internal fun peerBlocklist(): LocalPeerBlocklist? = appliedBlocklist

    /**
     * F04.11: replace the exact single-address rules (never a range), keeping the applied blocklist, then read every
     * entry back through libtorrent. The filter is owned by these methods alone (the local-peer rate rule is the
     * separate peer-class filter). libtorrent disconnects already-connected peers the new filter blocks. Each
     * address must be a literal accepted by [LocalPeerAddress.canonical]. True only when every blocked address
     * reads back blocked and every previously blocked, now-removed address reads back as the new filter says.
     */
    @Synchronized
    fun setBlockedPeerAddresses(addresses: Set<String>): Boolean {
        val canonical = addresses.map { LocalPeerAddress.canonical(it) ?: return false }.toSet()
        return applyPeerFilter(canonical, appliedBlocklist, appliedPeerAllows)
    }

    /** F13.09: exact addresses the person allows even though the chosen blocklist covers them, as read back. */
    @Volatile private var appliedPeerAllows: Set<String> = emptySet()

    fun allowedPeerAddresses(): Set<String> = appliedPeerAllows

    /**
     * F13.09: replace the exact allow overrides. An override lifts the chosen blocklist for one literal address and
     * never an exact block, which always wins. Read back like the blocks.
     */
    @Synchronized
    fun setAllowedPeerAddresses(addresses: Set<String>): Boolean {
        val canonical = addresses.map { LocalPeerAddress.canonical(it) ?: return false }.toSet()
        return applyPeerFilter(appliedPeerBlocks, appliedBlocklist, canonical)
    }

    /**
     * F13.09 read-only: whether the session's live IP filter refuses one literal address now (true), allows it
     * (false), or null when the engine is not running or the text is not an exact address.
     */
    @Synchronized
    fun peerFilterBlocks(address: String): Boolean? {
        if (!started) return null
        val exact = LocalPeerAddress.canonical(address) ?: return null
        val swig = session.swig() ?: return null
        val readback = swig.get_ip_filter()
        return try {
            withNativePeerAddress(exact) { readback.access(it) == 1L }
        } finally { readback.delete() }
    }

    /**
     * F04.12: replace the blocklist ranges (null removes them), keeping the exact single-address blocks, with
     * readback of each range's first and last address (sampled evenly for very long lists) and of the ranges that
     * were removed.
     */
    @Synchronized
    internal fun setPeerBlocklist(list: LocalPeerBlocklist?): Boolean = applyPeerFilter(appliedPeerBlocks, list, appliedPeerAllows)

    private fun applyPeerFilter(canonical: Set<String>, list: LocalPeerBlocklist?, allows: Set<String>): Boolean {
        if (!started) return false
        val swig = session.swig() ?: return false
        val filter = ip_filter()
        fun v6Text(bytes: ByteArray) = java.net.InetAddress.getByAddress(bytes).hostAddress ?: ""
        fun addRange(first: String, last: String, action: Long): Boolean =
            withNativePeerAddress(first) { begin ->
                if (first == last) filter.add_rule(begin, begin, action)
                else withNativePeerAddress(last) { end -> filter.add_rule(begin, end, action) }
            } != null
        val v4 = list?.v4 ?: LongArray(0)
        try {
            for (i in 0 until v4.size / 2) {
                if (!addRange(LocalPeerBlocklist.v4Text(v4[2 * i]), LocalPeerBlocklist.v4Text(v4[2 * i + 1]), 1))
                    return false
            }
            list?.v6?.forEach { (start, end) -> if (!addRange(v6Text(start), v6Text(end), 1)) return false }
            // Later rules replace covered intervals, so an exact block wins over an override and a list.
            for (address in allows) if (!addRange(address, address, 0)) return false
            for (address in canonical) if (!addRange(address, address, 1)) return false
            // Every registered job consults the filter, whichever path or earlier version added it.
            handles.values.forEach { h -> if (h.isValid) h.setFlags(org.libtorrent4j.TorrentFlags.APPLY_IP_FILTER) }
            peerReview.invalidate()
            swig.set_ip_filter(filter)
        } finally { filter.delete() }
        val readback = swig.get_ip_filter()
        try {
            fun blocked(text: String) = withNativePeerAddress(text) { readback.access(it) == 1L }
            fun listed(text: String) = list?.covers(text) == true
            val samples = ArrayList<String>()
            val ranges = v4.size / 2
            val step = maxOf(1, ranges / READBACK_SAMPLES)
            for (i in 0 until ranges step step) { samples += LocalPeerBlocklist.v4Text(v4[2 * i]); samples += LocalPeerBlocklist.v4Text(v4[2 * i + 1]) }
            if (ranges > 0) samples += LocalPeerBlocklist.v4Text(v4[v4.size - 1])
            list?.v6?.take(READBACK_SAMPLES)?.forEach { (start, end) -> samples += v6Text(start); samples += v6Text(end) }
            /** What the new filter must say for one address: exact blocks win, then overrides, then the list. */
            fun expected(text: String): Boolean {
                val exact = LocalPeerAddress.canonical(text) ?: text
                return exact in canonical || (exact !in allows && listed(text))
            }
            val nowBlocked = canonical.all { blocked(it) == true } && samples.all { blocked(it) == expected(it) } &&
                allows.all { blocked(it) == expected(it) }
            val previous = ArrayList<String>(appliedPeerBlocks - canonical)
            previous += appliedPeerAllows - allows
            appliedBlocklist?.takeIf { it !== list }?.let { old ->
                val oldRanges = old.v4.size / 2
                val oldStep = maxOf(1, oldRanges / READBACK_SAMPLES)
                for (i in 0 until oldRanges step oldStep) previous += LocalPeerBlocklist.v4Text(old.v4[2 * i])
                old.v6.take(READBACK_SAMPLES).forEach { (s, _) -> previous += v6Text(s) }
            }
            val released = previous.all { text -> blocked(text) == expected(text) }
            val verified = nowBlocked && released
            if (verified) { appliedPeerBlocks = canonical; appliedBlocklist = list; appliedPeerAllows = allows }
            return verified
        } finally { readback.delete() }
    }

    /**
     * F04.11 read-only: this exact transfer's connected peers, on request. Null when the engine is not running or
     * the transfer is not registered here. Sends nothing.
     */
    @Synchronized
    fun connectedPeers(infoHash: String): List<LocalConnectedPeer>? {
        if (!started) return null
        val handle = handles[normal(infoHash)]?.takeIf { it.isValid } ?: return null
        val outgoing = org.libtorrent4j.swig.peer_info.outgoing_connection.to_int()
        return handle.peerInfo().mapNotNull { peer ->
            val (host, port) = LocalPeerAddress.split(peer.ip().orEmpty()) ?: return@mapNotNull null
            val flags = peer.flags()
            val socket = LocalPeerSocket.observe(peer, flags)
            if (socket == LocalPeerSocket.PENDING) return@mapNotNull null
            LocalConnectedPeer(host, port, peer.client().orEmpty().take(64), peer.downSpeed(), peer.upSpeed(),
                outgoing = flags and outgoing != 0, socket = socket, protection = LocalPeerProtection.observe(socket, flags))
        }.sortedWith(compareByDescending<LocalConnectedPeer> { it.downBytesPerSecond.toLong() + it.upBytesPerSecond }
            .thenBy { it.address })
    }

    @Synchronized
    internal fun reviewedPeers(owner: LocalFolderOwner): List<LocalConnectedPeer>? {
        if (owner.token.isBlank() || owner.place.isBlank()) return null
        val key = owner.identity.legacyLocator()
        if (readVerifiedInfohashes(key) != LocalVerifiedInfohashes(owner.identity, owner.token)) return null
        val row = status(key) ?: return null
        if (row.identityUnresolved || !row.metadataKnown || row.verifiedV2Identity != owner.identity.takeIf { it.v2 != null } ||
            row.nativeReviewToken != owner.token || row.savePath != owner.place) return null
        return connectedPeers(key)
    }

    /**
     * F04.11: ask libtorrent to connect this exact reviewed transfer to one peer, through its normal proxy, encryption
     * and block rules. Null when the transfer changed; false when it is private, whose peers come only from its tracker.
     */
    @Synchronized
    internal fun addReviewedPeer(owner: LocalFolderOwner, address: String, port: Int): Boolean? =
        // The engine only takes the address; whether that peer ever connects is not known here.
        recorded(owner.identity.legacyLocator(), TransferActionKind.PEERS, { sent: Boolean? ->
            if (sent == true) TransferActionResult.ACCEPTED else TransferActionResult.REFUSED
        }) { addReviewedPeerNow(owner, address, port) }

    private fun addReviewedPeerNow(owner: LocalFolderOwner, address: String, port: Int): Boolean? {
        require(port in 1..65535 && LocalPeerAddress.canonical(address) == address)
        if (pendingPeerNetworkReadback != null || proxyReadbackHeld) return null
        if (reviewedPeers(owner) == null) return null
        val key = owner.identity.legacyLocator()
        if (handles[normal(key)]?.torrentFile()?.takeIf { it.isValid }?.isPrivate != false) return false
        return handles[normal(key)]?.let { it.swig().connect_peer(TcpEndpoint(address, port).swig()); true }
    }

    /**
     * F08.07: one read-only, user-requested reachability read for an exact registered transfer: its connected
     * peers' direction (libtorrent's outgoing_connection flag) and address kind, and has_incoming. No command, no
     * external test. Null when the engine is not running or the transfer is not registered here.
     */
    @Synchronized
    fun reachability(infoHash: String): io.github.gamesbyian.chunks.model.LocalReachability? {
        if (!started) return null
        val handle = handles[normal(infoHash)]?.takeIf { it.isValid } ?: return null
        // status() can return a copy cached for up to 500 ms; force a fresh read so has_incoming and the peer
        // list describe the same moment.
        val status = handle.status(true)
        val settings = session.settings() ?: return null
        val transports = LocalPeerTransports.read(settings)
        val peers = LocalReachabilityPeers(handle.peerInfo())
        val boundPort = listenPortIfBound()
        val mapping = settings.getBoolean(settings_pack.bool_types.enable_upnp.swigValue()) ||
            settings.getBoolean(settings_pack.bool_types.enable_natpmp.swigValue())
        return io.github.gamesbyian.chunks.model.LocalReachability(
            listenPort = boundPort,
            listeners = listenerReports.listeners(boundPort),
            mappings = if (mapping) listenerReports.mappings() else emptyList(),
            incomingAllowed = transports.acceptTcp || transports.acceptUtp,
            portMappingEnabled = mapping,
            connectedPeers = peers.connected,
            traffic = peers.traffic(),
            externalAddresses = listOfNotNull(externalV4, externalV6),
            incomingFromPublic = peers.incomingFrom(LocalReachability.AddressKind.PUBLIC),
            incomingFromPrivate = peers.incomingFrom(LocalReachability.AddressKind.PRIVATE),
            incomingUnclassified = peers.incomingFrom(LocalReachability.AddressKind.UNKNOWN),
            acceptedIncomingBefore = status.hasIncoming())
    }

    /**
     * Production Add: validate torrent-relative payload paths before registering
     * a job. Existing regular files inside the selected directory are permitted
     * as ordinary libtorrent recheck/reuse/replacement candidates.
     * A clean survey is point-in-time only, not a race-free containment guarantee.
     */
    @Synchronized
    fun addStoppedChecked(
        torrentBytes: ByteArray,
        saveDirectory: File,
        peers: List<InetSocketAddress> = emptyList()
    ): LocalAddResult = addStoppedChecked(torrentBytes, saveDirectory, peers, null)

    /** Checked registration for a reviewed full BEP 52 identity. */
    @Synchronized
    internal fun addStoppedChecked(
        torrentBytes: ByteArray,
        saveDirectory: File,
        reviewedIdentity: TorrentIdentity,
        peers: List<InetSocketAddress> = emptyList()
    ): LocalAddResult = addStoppedChecked(torrentBytes, saveDirectory, peers, reviewedIdentity)

    private fun addStoppedChecked(
        torrentBytes: ByteArray,
        saveDirectory: File,
        peers: List<InetSocketAddress>,
        reviewedIdentity: TorrentIdentity?
    ): LocalAddResult = recordedAdd({ reviewedIdentity ?: definitionIdentity(torrentBytes) }) {
        addStoppedCheckedNow(torrentBytes, saveDirectory, peers, reviewedIdentity)
    }

    private fun definitionIdentity(torrentBytes: ByteArray): TorrentIdentity? =
        withDecodedNativeDefinition(torrentBytes) { info ->
            if (info.isValid) TorrentIdentity(identity(info), null) else null
        }

    /** F13.14: an Add under the shared Add lifecycle already has its record; every other registration gets one here. */
    private fun recordedAdd(identity: () -> TorrentIdentity?, command: () -> LocalAddResult): LocalAddResult =
        TransferActionLog.blocking(EnvironmentSnapshots.LOCAL.value, TransferActionKind.ADD, {
            identity()?.let { UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, it).storedIdentity() }
        }, LocalAddResult::recorded, command)

    private fun addStoppedCheckedNow(
        torrentBytes: ByteArray,
        saveDirectory: File,
        peers: List<InetSocketAddress>,
        reviewedIdentity: TorrentIdentity?
    ): LocalAddResult {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        if (!saveDirectory.isAbsolute || !saveDirectory.isDirectory)
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.choose_an_existing_folder_for_this_download",
                "Choose an existing folder for this download"))
        val bytes = if (reviewedIdentity == null) torrentBytes else {
            if (reviewedIdentity.v2 == null || torrentBytes.size !in 1..TorrentMetainfoReader.MAX_BYTES)
                return LocalAddResult.Refused(tr("engine.local_torrent_engine.a_reviewed_v2_or_hybrid_torrent_definition",
                    "A reviewed v2 or hybrid torrent definition is required"))
            if (reviewedIdentity.legacyLocator() in pendingVerifiedAdds)
                throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
            if (resumeEvents !is LocalResumeDatabase)
                return LocalAddResult.Refused(tr("engine.local_torrent_engine.verified_resume_storage_is_unavailable",
                    "Verified resume storage is unavailable"))
            torrentBytes.copyOf()
        }
        val info = try { TorrentInfo.bdecode(bytes) } catch (_: Exception) { null }
        if (info?.isValid != true)
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.torrent_metadata_is_invalid", "Torrent metadata is invalid"))
        if (reviewedIdentity != null && LocalResumeIdentity.verifyV2Definition(bytes, info)?.identity != reviewedIdentity)
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.the_torrent_definition_differs_from_the_reviewed",
                "The torrent definition differs from the reviewed identity or files"))
        val paths = try {
            val files = info.files()
            val count = files.numFiles()
            if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count))
                return LocalAddResult.Refused(tr("engine.local_torrent_engine.torrent_payload_path_count_is_unsupported_nothing",
                    "Torrent payload path count is unsupported. Nothing added."))
            (0 until count).asSequence()
                .filterNot { files.padFileAt(it) }
                .map { files.filePath(it) }.toList()
        } catch (_: Exception) {
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.torrent_file_paths_could_not_be_inspected",
                "Torrent file paths could not be inspected. Nothing added."))
        }
        if (paths.isEmpty()) return LocalAddResult.Refused(tr("engine.local_torrent_engine.torrent_has_no_inspectable_payload",
            "Torrent has no inspectable payload"))
        when (val survey = LocalPayloadCollisionSurvey.inspect(saveDirectory, paths)) {
            is LocalPayloadCollisionSurvey.Result.ClearAtObservation -> Unit
            is LocalPayloadCollisionSurvey.Result.ExistingPaths -> Unit
            is LocalPayloadCollisionSurvey.Result.Unknown ->
                return LocalAddResult.Refused(tr("engine.local_torrent_engine.cannot_verify_download_file_paths_nothing_added",
                    "Cannot verify download file paths: {problem}. Nothing added.",
                    survey.problem))
        }
        val key = identity(info)
        if (key in pendingVerifiedAdds) throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
        // A refused cold definition cannot prove its backing is disjoint from
        // a new hash. The native inventory has no handle for that durable row.
        if (unresolvedVerifiedRestores.isNotEmpty()) return LocalAddResult.Refused(UNRESOLVED_VERIFIED_BACKING)
        if (handles.containsKey(key) || session.find(info.infoHash())?.isValid == true)
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.this_torrent_is_already_in_the_local",
                "This torrent is already in the local engine"), alreadyHere = true)
        if (reviewedIdentity != null || pendingVerifiedAdds.isNotEmpty()) {
            val selected = when (val backing = LocalPayloadCollisionSurvey.ownership(saveDirectory, paths,
                requireSingleLinks = reviewedIdentity != null)) {
                is LocalPayloadCollisionSurvey.Ownership.Known -> backing.keys
                is LocalPayloadCollisionSurvey.Ownership.Unknown -> return LocalAddResult.Refused(backing.problem)
            }
            val problem = if (reviewedIdentity != null) competingBackingProblem(key, selected)
                else pendingVerifiedBackingProblem(key, selected)
            if (problem != null) return LocalAddResult.Refused(problem)
        }
        // Production .torrent Add reserves file paths BEFORE calling
        // addStopped(). Drain the exact old native tombstone here or its
        // surviving checked reservation would always reject same-hash re-Add,
        // even after libtorrent invalidates the old handle.
        releaseDrainedNativeRetirement(key)
        // Register BEFORE native Add. A failed resume-file fsync may throw after
        // libtorrent registered a stopped handle: the UI can still discover it.
        // That partially admitted handle must never evade the first-Start fence.
        when (val reservation = checkedPayloadReservations.reserve(key, saveDirectory, paths)) {
            LocalCheckedPayloadReservations.Result.Reserved -> Unit
            is LocalCheckedPayloadReservations.Result.Refused ->
                return LocalAddResult.Refused(tr("engine.local_torrent_engine.nothing_added",
                    "{problem}. Nothing added.",
                    reservation.problem))
        }
        val admission = CheckedFirstStart(saveDirectory, paths)
        checkedFirstStarts[key] = admission
        try {
            val added = addStopped(info, bytes, saveDirectory, peers, reviewedIdentity)
            if (added !is LocalAddResult.AddedStopped && !handles.containsKey(key)) {
                checkedFirstStarts.remove(key, admission)
                checkedPayloadReservations.release(key)
            }
            return added
        } catch (failure: Exception) {
            if (key in pendingVerifiedAdds) throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
            // A failed resume write can leave a real native handle registered.
            // Retain BOTH fences unless the native job is definitely absent.
            if (!handles.containsKey(key)) {
                checkedFirstStarts.remove(key, admission)
                checkedPayloadReservations.release(key)
            }
            throw failure
        }
    }

    /**
     * Add a v1/v2 `.torrent` stopped. The save directory must be an existing,
     * explicitly chosen directory. A duplicate identity is refused, never merged.
     */
    @Synchronized
    fun addStopped(torrentBytes: ByteArray, saveDirectory: File, peers: List<InetSocketAddress> = emptyList()): LocalAddResult =
        recordedAdd({ definitionIdentity(torrentBytes) }) { addStoppedNow(torrentBytes, saveDirectory, peers) }

    private fun addStoppedNow(torrentBytes: ByteArray, saveDirectory: File, peers: List<InetSocketAddress>): LocalAddResult {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        if (!saveDirectory.isAbsolute || !saveDirectory.isDirectory)
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.choose_an_existing_folder_for_this_download",
                "Choose an existing folder for this download"))
        val info = try { TorrentInfo.bdecode(torrentBytes) } catch (_: IllegalArgumentException) {
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.torrent_metadata_is_invalid", "Torrent metadata is invalid"))
        }
        if (!info.isValid) return LocalAddResult.Refused(tr("engine.local_torrent_engine.torrent_metadata_is_invalid",
            "Torrent metadata is invalid"))
        // The unchecked seed-copy entry point does not survey competing Place
        // claims. It cannot run while a verified registration is unresolved.
        if (pendingVerifiedAdds.isNotEmpty()) return LocalAddResult.Refused(VERIFIED_ADD_UNCERTAIN)
        if (unresolvedVerifiedRestores.isNotEmpty()) return LocalAddResult.Refused(UNRESOLVED_VERIFIED_BACKING)
        return addStopped(info, torrentBytes, saveDirectory, peers, null)
    }

    private fun addStopped(
        info: TorrentInfo, torrentBytes: ByteArray, saveDirectory: File, peers: List<InetSocketAddress>,
        reviewedIdentity: TorrentIdentity?
    ): LocalAddResult {
        val hash = identity(info)
        if (pendingMagnets.present(hash) && !handles.containsKey(hash))
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.a_saved_magnet_still_reserves_this_transfer",
                "A saved magnet still reserves this transfer ID. Review recovery before adding."))
        if (handles.containsKey(hash) || session.find(info.infoHash())?.isValid == true)
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.this_torrent_is_already_in_the_local",
                "This torrent is already in the local engine"), alreadyHere = true)
        // A prior removed handle is safe to reuse only after libtorrent has
        // retired all old native tasks. Never clear this guard by elapsed time.
        releaseDrainedNativeRetirement(hash)
        if (hash in retiredNativeHandles)
            return LocalAddResult.Refused(
                tr("engine.local_torrent_engine.the_previous_remove_is_still_finishing_native",
                    "The previous Remove is still finishing native file I/O. Try Add again when it settles; a full local-engine " +
                    "restart also drains old work. Downloaded files were kept."))
        savingHold()?.let { return LocalAddResult.Refused(it) }
        if (resumeEvents?.canRegister(hash) == false)
            return LocalAddResult.Refused(
                tr("engine.local_torrent_engine.the_previous_saved_or_removed_state_of",
                    "The previous saved or removed state of this torrent is not ready for safe reuse. Stop local transfers and " +
                    "restart the app's engine before re-adding. No files were deleted."))
        val verifiedStore = reviewedIdentity?.let { checkNotNull(resumeEvents as? LocalResumeDatabase) }

        val params = AddTorrentParams()
        params.setTorrentInfo(info)
        if (reviewedIdentity != null && !LocalResumeIdentity.installPieceLayers(params, torrentBytes, reviewedIdentity))
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.the_verified_torrent_piece_layers_could_not",
                "The verified torrent piece layers could not be loaded. Nothing was added."))
        params.setSavePath(saveDirectory.absolutePath)
        // Stopped and unmanaged: the auto-manager must not start it behind the user.
        params.setFlags(torrent_flags_t().or_(org.libtorrent4j.TorrentFlags.PAUSED)
            .or_(org.libtorrent4j.TorrentFlags.DUPLICATE_IS_ERROR)
            // F04.11: consult the session IP filter (empty unless the person blocked an exact address).
            .or_(org.libtorrent4j.TorrentFlags.APPLY_IP_FILTER))
        constrainPeerExchange(params)
        // libtorrent does not adopt a bdecoded torrent's BEP 19 url-list on its own;
        // Internet Archive torrents rely on these HTTP(S) sources.
        val seeds = webSeeds(torrentBytes)
        if (seeds.isNotEmpty()) params.setUrlSeeds(seeds)
        // Likewise libtorrent 2.1's torrent_info no longer carries announce /
        // announce-list: without this the torrent never contacts its trackers
        // and can only reach peers found by DHT or injected directly.
        val (trackers, tiers) = trackerTiers(torrentBytes)
        if (trackers.isNotEmpty()) {
            params.setTrackers(trackers)
            params.setTrackerTiers(tiers)
        }
        if (peers.isNotEmpty())
            params.peers(peers.map { TcpEndpoint(requireNotNull(it.address?.hostAddress), it.port) })
        val error = error_code()
        if (verifiedStore != null) pendingVerifiedAdds[hash] = checkNotNull(checkedFirstStarts[hash])
        val raw = session.swig().add_torrent(params.swig(), error)
        val nativeError = error.value() != 0
        if (nativeError || !raw.is_valid) {
            if (verifiedStore != null) {
                if (!nativeError || raw.is_valid) throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
                pendingVerifiedAdds.remove(hash)
            }
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.the_local_engine_refused_this_torrent",
                "The local engine refused this torrent: {errorMessage}",
                error.message()))
        }
        val handle = TorrentHandle(raw)
        if (reviewedIdentity != null && verifiedStore != null) {
            return persistVerifiedAdd(hash, handle, reviewedIdentity, torrentBytes, verifiedStore)
        }
        nativeReviewTokens[hash] = mintReviewToken()
        handles[hash] = handle
        // The asynchronous SAVE_RESUME_DATA callback writes immutable resume
        // events. Serialize initial Add, late saves and Remove using the
        // established native-handle fence; never overwrite a prior entry.
        if (config.stateDirectory != null) {
            val resumeBytes = requireNotNull(params.nativeResumeBytes())
            check(LocalResumeWriteFence.writeIfCurrent(handles, hash, handle) {
                writeResume(hash, resumeBytes)
            }) { tr("engine.local_torrent_engine.initial_resume_write_lost_its_native_handle",
                "Initial resume write lost its native handle") }
        }
        val status = snapshot(hash, handle)
            ?: return LocalAddResult.Refused(tr("engine.local_torrent_engine.added_torrent_could_not_be_read_back",
                "Added torrent could not be read back"))
        if (!status.stopped) {
            handle.pause()
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.engine_did_not_keep_the_new_torrent",
                "Engine did not keep the new torrent stopped; it was paused"))
        }
        return LocalAddResult.AddedStopped(status)
    }

    /** Nothing may be added that could not be remembered. */
    private fun savingHold(): String? = if (resumeEvents?.uncertain != true) null
        else tr("engine.local_torrent_engine.nothing_was_added_because_this_device_is",
            "Nothing was added, because this device is not saving transfer records right now. Chunks keeps trying. Free some " +
            "storage if it is low, then add it again.")

    private fun persistVerifiedAdd(
        key: String, handle: TorrentHandle, reviewed: TorrentIdentity, original: ByteArray, store: LocalResumeDatabase
    ): LocalAddResult.AddedStopped {
        val admission = checkNotNull(pendingVerifiedAdds[key])
        val status = checkNotNull(snapshot(key, handle))
        if (!status.stopped) handle.pause()
        check(status.stopped && status.metadataKnown && status.savePath == admission.saveDirectory.absolutePath)
        requireReviewedNativeIdentity(handle, reviewed)
        check(checkedPayloadReservations.matches(key, admission.saveDirectory, admission.paths))
        check(LocalPayloadCollisionSurvey.ownership(admission.saveDirectory, admission.paths,
            requireSingleLinks = true) is LocalPayloadCollisionSurvey.Ownership.Known)

        val params = handle.swig().get_resume_data(TorrentHandle.SAVE_INFO_DICT)
        val resume = try {
            val buffer = libtorrent.write_resume_data_buf_ex(params)
            try {
                check(buffer.size in 1..LocalResumeDatabase.MAX_PAYLOAD_BYTES)
                Vectors.byte_vector2bytes(buffer)
            } finally { buffer.delete() }
        } finally { params.delete() }
        unconfirmedVerifiedAdds[key] = handle
        check(store.registerVerifiedV2(key, resume, original, admission.saveDirectory))
        return LocalAddResult.AddedStopped(publishVerifiedAdd(key, handle, reviewed, status.savePath))
    }

    /**
     * The snapshot from before the commit necessarily lacked a durable v2 owner. Publish
     * only a fresh observation of the committed registration and its choices.
     */
    private fun publishVerifiedAdd(
        key: String, handle: TorrentHandle, reviewed: TorrentIdentity, savePath: String
    ): LocalTransferStatus {
        val committed = checkNotNull(snapshot(key, handle))
        check(!committed.identityUnresolved && committed.verifiedV2Identity == reviewed &&
            committed.metadataKnown && committed.stopped && committed.savePath == savePath)
        val token = mintReviewToken()
        nativeReviewTokens[key] = token
        handles[key] = handle
        pendingVerifiedAdds.remove(key)
        unconfirmedVerifiedAdds.remove(key)
        return committed.copy(nativeReviewToken = token)
    }

    /**
     * Add a v1 magnet link. libtorrent cannot fetch metadata while paused (and
     * stop_when_ready pauses a magnet at once), so the transfer runs in upload
     * mode, which requests no payload pieces, until metadata arrives; it is then
     * paused and waits for Start.
     * DHT is used only if the engine was configured with it.
     */
    @Synchronized
    fun addMagnet(
        magnet: String, saveDirectory: File,
        peers: List<InetSocketAddress> = emptyList(),
        autoStartAfterMetadata: Boolean = false,
        orderId: String? = null
    ): LocalAddResult = recordedAdd({ (MagnetDraftCheck.inspect(magnet) as? MagnetDraftCheck.Valid)?.let { TorrentIdentity(it.infoHash, null) } }) {
        admitMagnet(magnet, saveDirectory, peers, autoStartAfterMetadata, restoring = false, orderId = orderId)
    }

    internal class OrderCheckpoint(val orderId: String?, verified: Boolean) {
        val confirmedId = orderId.takeIf { verified }
    }

    /** The current promoted registration and its durable order proof, from one resume read. */
    @Synchronized
    internal fun orderCheckpoint(row: LocalTransferStatus): OrderCheckpoint? {
        val key = row.infoHash
        if (!registrationCurrent(row) || row.selectionHeld || !row.metadataKnown ||
            pendingMagnets.present(key) || magnetSelectOnly.containsKey(key)) return null
        val saved = try { resumeEvents?.current(key) } catch (_: Exception) { null } ?: return null
        val orderId = magnetOrderIds[key]
        return OrderCheckpoint(orderId, orderId != null && LocalRetainedFileMap.Fields(saved).orderId() == orderId)
    }

    /**
     * One admission path for a person's magnet Add and for re-admitting, at engine start, a magnet
     * that was still fetching metadata ([LocalPendingMagnets]). A restored one comes back stopped,
     * like every restored job: no transfer-condition hold is bypassed and nothing is fetched until
     * Start, which then means "start once metadata arrives" exactly as for any stopped magnet.
     */
    private fun admitMagnet(
        magnet: String, saveDirectory: File, peers: List<InetSocketAddress>,
        autoStartAfterMetadata: Boolean, restoring: Boolean, reviewedDigest: ByteArray? = null, orderId: String? = null
    ): LocalAddResult {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        if (!saveDirectory.isAbsolute || !saveDirectory.isDirectory)
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.choose_an_existing_folder_for_this_download",
                "Choose an existing folder for this download"))
        val hash = magnetIdentity(magnet) ?: return LocalAddResult.Refused(tr("engine.local_torrent_engine.use_a_magnet_link_with_exactly_one",
            "Use a magnet link with exactly one v1 info hash"))
        if (hash in pendingVerifiedAdds) throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
        if (pendingVerifiedAdds.isNotEmpty()) return LocalAddResult.Refused(VERIFIED_ADD_UNCERTAIN)
        if (unresolvedVerifiedRestores.isNotEmpty()) return LocalAddResult.Refused(UNRESOLVED_VERIFIED_BACKING)
        if (handles.containsKey(hash)) return LocalAddResult.Refused(tr("engine.local_torrent_engine.this_torrent_is_already_in_the_local",
            "This torrent is already in the local engine"), alreadyHere = true)
        // A prior removed handle is safe to reuse only after libtorrent has
        // retired all old native tasks. Never clear this guard by elapsed time.
        releaseDrainedNativeRetirement(hash)
        if (hash in retiredNativeHandles)
            return LocalAddResult.Refused(
                tr("engine.local_torrent_engine.the_previous_remove_is_still_finishing_native",
                    "The previous Remove is still finishing native file I/O. Try Add again when it settles; a full local-engine " +
                    "restart also drains old work. Downloaded files were kept."))
        savingHold()?.let { return LocalAddResult.Refused(it) }
        if (resumeEvents?.canRegister(hash) == false)
            return LocalAddResult.Refused(
                tr("engine.local_torrent_engine.the_previous_saved_or_removed_state_of",
                    "The previous saved or removed state of this torrent is not ready for safe reuse. Stop local transfers and " +
                    "restart the app's engine before re-adding. No files were deleted."))
        // The previous handle may have been removed from the visible list
        // while native disk I/O still holds it. Its path claims are tombstoned
        // until session shutdown; do not resurrect the same hash via a magnet.
        if (checkedPayloadReservations.hasReservation(hash))
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.a_previous_download_still_reserves_this_destination",
                "A previous download still reserves this destination until the engine restarts"))
        // A malformed selection must never leave an untracked native handle or
        // silently turn a reviewed subset into a full download after restart.
        val selection = LocalMagnetSelection.parse(magnet)
            ?: return LocalAddResult.Refused(LocalMagnetSelection.PROBLEM)
        val params = try { AddTorrentParams.parseMagnetUri(magnet) } catch (_: RuntimeException) {
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.this_magnet_link_could_not_be_read",
                "This magnet link could not be read"))
        }
        // Compare the native parser with the reviewed topics before recording a
        // pending magnet or entering libtorrent. This does not prove their association.
        val agreed = try {
            val topics = TorrentMagnetTopics.parse(magnet)
            val parsed = LocalResumeIdentity.read(params.infoHashes)
            parsed.v1 == hash && topics.btih == hash && topics.btmh == parsed.v2
        } catch (_: RuntimeException) { false }
        if (!agreed) return LocalAddResult.Refused(tr("engine.local_torrent_engine.the_magnets_exact_topics_could_not_be",
            "The magnet's exact topics could not be confirmed"))
        admitNativeTrackersOnly(params)
        params.setSavePath(saveDirectory.absolutePath)
        params.setFlags(torrent_flags_t().or_(org.libtorrent4j.TorrentFlags.UPLOAD_MODE)
            .or_(org.libtorrent4j.TorrentFlags.DUPLICATE_IS_ERROR)
            .or_(org.libtorrent4j.TorrentFlags.APPLY_IP_FILTER))
        if (peers.isNotEmpty())
            params.peers(peers.map { TcpEndpoint(requireNotNull(it.address?.hostAddress), it.port) })
        constrainPeerExchange(params)
        if (restoring) params.setFlags(params.flags.or_(org.libtorrent4j.TorrentFlags.PAUSED))
        else effectiveStartHold()?.let { return LocalAddResult.Refused(it) }
        val request = LocalPendingMagnets.Entry(magnet, saveDirectory, orderId)
        val witness = if (pendingMagnets.durable) pendingMagnets.witness(request)
            ?: return LocalAddResult.Refused(tr("engine.local_torrent_engine.the_magnet_folder_could_not_be_verified",
                "The magnet folder could not be verified.")) else null
        // Durable before the native Add: a restart before metadata must not silently drop this job.
        if (!restoring && !pendingMagnets.record(hash, magnet, saveDirectory, orderId))
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.chunks_could_not_save_this_magnet_so",
                "Chunks could not save this magnet so that it survives a restart. Nothing was added."))
        if (reviewedDigest != null && (witness == null || !reviewedDigest.contentEquals(witness) ||
            pendingMagnets.unopenedDigest(hash)?.contentEquals(reviewedDigest) != true))
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.the_saved_magnet_changed_before_registration",
                "The saved magnet changed before registration"))
        if (witness != null && (pendingMagnets.saved(hash) != request ||
                pendingMagnets.witness(request)?.contentEquals(witness) != true))
            throw java.io.IOException(tr("engine.local_torrent_engine.the_saved_magnet_or_its_folder_changed",
                "The saved magnet or its folder changed. Check after reopening."))
        val error = error_code()
        keepMetadataPeers(adding = true)
        val raw = session.swig().add_torrent(params.swig(), error)
        if (error.value() != 0 || !raw.is_valid) {
            keepMetadataPeers()
            if (error.value() == 0 || raw.is_valid ||
                !restoring && !pendingMagnets.clearRejected(hash, magnet, saveDirectory, orderId))
                throw java.io.IOException(tr("engine.local_torrent_engine.magnet_registration_is_unconfirmed_check_after_reopening",
                    "Magnet registration is unconfirmed. Check after reopening."))
            return LocalAddResult.Refused(tr("engine.local_torrent_engine.the_local_engine_refused_this_magnet",
                "The local engine refused this magnet: {errorMessage}",
                error.message()))
        }
        if (orderId == null) magnetOrderIds.remove(hash) else magnetOrderIds[hash] = orderId
        if (witness != null) pendingRequestWitnesses[hash] = witness
        if (autoStartAfterMetadata && !restoring) startWhenMetadataArrives += hash
        if (selection.isEmpty) magnetSelectOnly.remove(hash) else magnetSelectOnly[hash] = selection
        awaitingMetadata += hash
        keepMetadataPeers()
        val handle = TorrentHandle(raw)
        nativeReviewTokens[hash] = mintReviewToken()
        handles[hash] = handle
        // Metadata may already have arrived before we registered interest.
        // In that case an early callback may not have found the registered
        // handle, so persist through the same native coalesced request path.
        if (handle.status().hasMetadata()) transitionMagnetMetadata(hash, handle)
        // Registration has already crossed the native write boundary. Never tell
        // batch callers that missing readback is a refusal and safe to continue.
        val status = snapshot(hash, handle)?.takeIf {
            it.savePath == saveDirectory.absolutePath && registrationCurrent(it)
        } ?: throw java.io.IOException(tr("engine.local_torrent_engine.magnet_registration_is_unconfirmed_check_after_reopening",
            "Magnet registration is unconfirmed. Check after reopening."))
        return LocalAddResult.FetchingMetadata(status)
    }

    /** A saved request, never a verified torrent identity or authority for a command. */
    @Synchronized
    internal fun pendingRequest(key: String, token: String, place: String): LocalPendingRequest? {
        if (!started || token.isBlank() || nativeReviewTokens[key] != token || key !in awaitingMetadata) return null
        val handle = handles[key] ?: return null
        if (!currentMagnetRequest(key, handle)) return null
        val saved = pendingMagnets.saved(key) ?: return null
        if (saved.saveDirectory.path != place || magnetIdentity(saved.magnet) != key) return null
        val topics = TorrentMagnetTopics.parse(saved.magnet)
        val selection = LocalMagnetSelection.parse(saved.magnet) ?: return null
        synchronized(handles) {
            if (key !in awaitingMetadata || handles[key] != handle || !handle.isValid ||
                handle.savePath() != place || nativeReviewTokens[key] != token ||
                selection != (magnetSelectOnly[key] ?: java.util.BitSet())) return null
            val status = handle.status(TorrentHandle.QUERY_NAME)
            if (status.hasMetadata()) return null
            val native = LocalResumeIdentity.read(status.infoHashes)
            if (native.v1 != key || native.v2 != topics.btmh) return null
            return LocalPendingRequest(key, topics.btmh, LocalMagnetSelection.describe(selection),
                key in startWhenMetadataArrives)
        }
    }

    @Synchronized
    internal fun stoppedRequestDigest(key: String, token: String, place: String): ByteArray? {
        if (pendingRequest(key, token, place)?.startRequested != false ||
            resumeEvents?.canRegister(key) != true || pendingVerifiedAdds.isNotEmpty() ||
            layouts.isIndeterminate(key) || pendingNativeDeletions.containsKey(key) ||
            checkedPayloadReservations.hasReservation(key)) return null
        val row = status(key) ?: return null
        if (row.metadataKnown || !row.stopped || row.automaticallyManaged || row.stopsAfterCheck ||
            row.payloadDownloadedBytes != 0L || row.nativeReviewToken != token || row.savePath != place) return null
        return pendingRequestWitnesses[key]?.copyOf()
    }

    @Synchronized
    internal fun pendingSnapshot(review: LocalPendingDefinition): LocalPendingDefinition.Snapshot? {
        val key = review.key
        if (review.engine !== this || review.identity.v2 != null && resumeEvents !is LocalResumeDatabase) return null
        val digest = stoppedRequestDigest(key, review.token, review.place) ?: return null
        val place = File(review.place)
        if (!review.matches(digest) || !pendingMagnets.current(key, digest, place, review.identity)) return null
        val entry = pendingMagnets.saved(key) ?: return null
        val snapshot = review.snapshot(entry) ?: return null
        if (LocalPayloadCollisionSurvey.inspect(place, snapshot.paths) is LocalPayloadCollisionSurvey.Result.Unknown)
            return null
        val selected = LocalPayloadCollisionSurvey.ownership(place, snapshot.paths, requireSingleLinks = true)
            as? LocalPayloadCollisionSurvey.Ownership.Known ?: return null
        if (competingBackingProblem(key, selected.keys) != null ||
            checkedPayloadReservations.claimedByOthers(key, selected.keys)) return null
        return snapshot
    }

    /** A stopped magnet has no durable native payload state. Keep its witnessed intent
     * through native drain, the snapshot commit and fresh paused registration. A crash
     * restores either that original request or the matching witnessed snapshot. */
    @Synchronized
    internal fun supplyPendingDocument(review: LocalPendingDefinition, current: () -> Boolean): LocalCommandOutcome {
        val refused = LocalCommandOutcome.REFUSED
        val unknown = LocalCommandOutcome.UNCERTAIN
        val store = resumeEvents ?: return refused
        val key = review.key
        val place = File(review.place)
        var retired = false
        try {
            if (!current()) return refused
            val replacement = pendingSnapshot(review) ?: return refused
            val digest = stoppedRequestDigest(key, review.token, review.place) ?: return refused
            val prior = synchronized(handles) {
                val old = handles[key] ?: return refused
                if (!current() || !review.matches(digest) ||
                    stoppedRequestDigest(key, review.token, review.place)?.contentEquals(digest) != true ||
                    !pendingMagnets.current(key, digest, place, review.identity)) return refused
                if (checkedPayloadReservations.reserve(key, place, replacement.paths) !is
                    LocalCheckedPayloadReservations.Result.Reserved) return refused
                retired = true
                pendingSaves.cancel(key, old)
                pendingFlushes.cancel(key, old)
                handles.remove(key)
                registrations.retireHandle(key)
                if (awaitingMetadata.remove(key)) keepMetadataPeers()
                magnetSelectOnly.remove(key)
                rejectedMetadata.remove(key)
                pendingRequestWitnesses.remove(key)
                old
            }
            if (!removeAndAwaitNativeRetirement(key, prior, 5_000L)) return unknown
            val saved = replacement.resume
            if (!pendingMagnets.current(key, digest, place, review.identity) || !store.canRegister(key)) return unknown
            if (review.identity.v2 != null) {
                if (!(store as LocalResumeDatabase).registerVerifiedV2(key, saved, review.bytes(), place)) return unknown
            } else store.save(key, saved)
            if (store.current(key)?.contentEquals(saved) != true ||
                !pendingMagnets.current(key, digest, place, review.identity) ||
                admitStoredRecord(store, key, saved) != null) return unknown
            val row = status(key) ?: return unknown
            val proof = readVerifiedInfohashes(key) ?: return unknown
            if (!row.stopped || row.nativeReviewToken == review.token || row.savePath != review.place ||
                row.payloadDownloadedBytes != 0L || proof.nativeRegistration != row.nativeReviewToken ||
                proof.identity != review.identity || checkedStartProblems.containsKey(key) ||
                handles[key]?.let { readNativeFiles(key, it, LocalPayloadCollisionSurvey.MAX_NATIVE_PATHS) }
                    ?.files?.filter { it.wanted }?.map { it.index }?.toSet() != replacement.wanted ||
                handles[key]?.let(replacement::confirms) != true ||
                !pendingMagnets.clearMatching(key, review.identity, place, digest)) return unknown
            return LocalCommandOutcome.VERIFIED
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return unknown
        } catch (_: Exception) {
            return if (retired) unknown else refused
        }
    }

    /** Withdraw only the current automatic Start request. The metadata alert consumes
     * the same flag under handles. A late withdrawal must never pause a payload job. */
    @Synchronized
    internal fun cancelPendingStart(key: String, token: String, place: String): Boolean = synchronized(handles) {
        if (pendingRequest(key, token, place)?.startRequested != true) return@synchronized false
        startWhenMetadataArrives.remove(key)
    }

    // The pending record keeps the original URI. Admission separately requires
    // libtorrent to parse exactly the same digest(s) before native registration.
    private fun magnetIdentity(magnet: String): String? = try {
        TorrentMagnetTopics.parse(magnet).btih
    } catch (_: IllegalArgumentException) { null }

    /** Survey, consent and native Start share the metadata callback's handle fence. */
    fun resume(infoHash: String, readbackTimeoutMs: Long = 5_000): LocalCommandResult =
        resumeWithReview(infoHash, readbackTimeoutMs)

    internal fun resumeFromCapacityReview(hash: String, authorize: () -> Boolean): LocalCommandResult =
        resumeWithReview(hash, 5_000, authorize = authorize)

    internal fun capacityStartAllowed() = effectiveStartHold() == null

    /** Null records a proven policy deferral before the first native Start operation. */
    internal fun resumeAfterWatchdogError(
        review: LocalTransferStatus, readbackTimeoutMs: Long, conditionsPermit: () -> Boolean
    ): LocalCommandResult? {
        if (review.nativeReviewToken.isBlank() || !review.retryableError || review.identityUnresolved || !review.metadataKnown)
            return LocalCommandResult(LocalCommandOutcome.REFUSED, null)
        var deferred = false
        var admitted = false
        val result = resumeWithReview(review.infoHash, readbackTimeoutMs, review, startHold = {
            effectiveStartHold()?.also { deferred = true }
        }, authorize = {
            conditionsPermit().also { admitted = it; deferred = !it }
        })
        if (deferred) return null
        val observed = result.status
        return if (admitted && (!review.matchesRegistration(observed) || observed?.identityUnresolved != false))
            LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null) else result
    }

    /** Automatic enrollment can start writing as soon as a slot opens. Run the
     * same Place, backing and reservation checks as an immediate Start. */
    private fun admittedStartState(key: String, handle: TorrentHandle): TorrentStatus? {
        if (layouts.isIndeterminate(key)) {
            layouts.saveFailed(key)
            return null
        }
        if (checkedPayloadReservations.isRebinding(key)) return null
        // A reviewed layout starts only once a check confirmed it (no retained prior), and only
        // on the exact files it is bound to.
        layouts[key]?.let { record ->
            if (record.folderCheck || layouts.isUnresolved(key) ||
                !mappedFilesIntact(File(handle.savePath()), record)) {
                layouts.unresolve(key)
                return null
            }
            if (record.prior != null) {
                layouts.holdForCheck(key)
                return null
            }
        }
        if (renameJournal?.present(key) == true) {
            checkedStartProblems[key] = UNRESOLVED_RENAME
            return null
        }
        // status() caches metadata for 500 ms. Query the same fresh native
        // flags as snapshot(), including persisted upload-only on restart.
        val state = handle.status(TorrentHandle.QUERY_NAME)
        if (state.runFlags().shareMode) {
            val record = currentShareRecord(key, state.addedTime())
            val owner = sourceRegistration(key, handle)?.native
            if (record == null || owner == null || record.identity != owner.identity || record.place != owner.place ||
                record.priorities.size != handle.torrentFile()?.files()?.numFiles())
                throw StartHeld(tr("engine.local_torrent_engine.share_mode_has_no_matching_saved_file",
                    "Share mode has no matching saved file choices. Review Share mode before starting."))
        } else if (shareRecoveryPending(key, state)) {
            throw StartHeld(tr("engine.local_torrent_engine.restore_the_saved_share_mode_file_choices",
                "Restore the saved Share mode file choices before starting."))
        }
        // A stopped restored job does not inherit in-process Add claims.
        // Recheck and reacquire on every Start, including after permissions
        // or the selected destination changed since the previous session.
        if (restoredNativeJobs.contains(key)) {
            val problem = reserveRestoredJobPaths(key, handle).exceptionOrNull()
            if (problem != null) {
                checkedStartProblems.refuseRestoredPath(key, tr("engine.local_torrent_engine.restored_path_admission",
                    "Restored path admission: {problemMessage}",
                    problem.message))
                return null
            }
            checkedStartProblems.restoredPathReserved(key)
        }
        checkedFirstStarts[key]?.let { pending ->
            // Add's earlier ClearAtObservation is not permission to write
            // during a later Start. Re-survey the exact recorded native
            // destination while the handle's Start and metadata callback
            // share this monitor. Unknown also refuses.
            val problem = firstStartSurvey(key, pending, handle).second
            if (problem != null) {
                checkedStartProblems[key] = problem
                return null
            }
            checkedStartProblems.remove(key)
        }
        if (state.hasMetadata() && checkedFirstStarts[key] == null &&
            checkedPayloadReservations.hasReservation(key)) {
            val problem = inspectCheckedRestartCollision(key, handle)
            if (problem != null) {
                checkedStartProblems[key] = problem
                return null
            }
            checkedStartProblems.remove(key)
        }
        return state
    }

    /** Both markers belong to checked Add. After dispatch the missing first-start
     * record prevents a second implicit check. Keeping the one-shot marker would
     * permanently block later stopped rename, reattachment and layout recovery. */
    private fun retireFirstStart(key: String) {
        checkedFirstStarts.remove(key)
        stoppedVerificationRequests.remove(key)
    }

    private fun resumeWithReview(
        infoHash: String, readbackTimeoutMs: Long, review: LocalTransferStatus? = null,
        startHold: () -> String? = ::effectiveStartHold, authorize: () -> Boolean = { true },
        reviewedStart: LocalTransferStatus? = null
    ): LocalCommandResult =
        command(infoHash, wantStopped = false, readbackTimeoutMs, startHold = startHold) { handle ->
            val key = normal(infoHash)
            // Do not survey or reserve a replacement job's paths for a stale Start.
            if (reviewedStart != null && !reviewedStart.canToggle(snapshot(key, handle))) return@command false
            if (unresolvedVerifiedRestores.isNotEmpty()) {
                checkedStartProblems[key] = UNRESOLVED_VERIFIED_BACKING
                return@command false
            }
            if (review != null) {
                val current = snapshot(key, handle) ?: return@command false
                if (current.selectionHeld || !review.matchesRegistration(current) || current.identityUnresolved || !registrationCurrent(current) ||
                    !current.retryableError || current.stopped != review.stopped || current.uploadOnly != review.uploadOnly)
                    return@command false
            }
            val state = admittedStartState(key, handle) ?: return@command false
            // Native metadata can precede the Java alert. Only that transition
            // resolves so=, including out-of-range indices and trailing defaults.
            if (state.hasMetadata() && magnetSelectOnly.containsKey(key))
                throw StartHeld(tr("engine.local_torrent_engine.the_magnets_file_selection_is_still_being",
                    "The magnet’s file selection is still being checked. Review files before starting."))
            val releaseUploadMode = state.hasMetadata() &&
                (state.flags().hasNativeFlag(org.libtorrent4j.TorrentFlags.UPLOAD_MODE) ||
                    magnetCollisionProblems.containsKey(key))
            if (releaseUploadMode) {
                val problem = inspectMagnetCollision(key, handle)
                if (problem != null) {
                    magnetCollisionProblems[key] = problem
                    return@command false
                }
                magnetCollisionProblems.remove(key)
            }
            val shortPayload = state.hasMetadata() && runCatching {
                handle.withOwnedPieceStatus { _, bits -> restoredPayloadIsShort(handle, bits, key = key) }
            }.getOrDefault(false)
            // A storage inspection may have taken long enough for conditions to change.
            // Recheck before clearing metadata-only flags or submitting native Start.
            startHold()?.let { throw StartHeld(it) }
            if (!authorize() || !currentMagnetRequest(key, handle) ||
                reviewedStart != null && !reviewedStart.canToggle(snapshot(key, handle)))
                return@command false
            deferredStartNotices.remove(key)
            if (releaseUploadMode) {
                // Consume admission before native writes begin. A queued
                // metadata alert must not resurvey our authorized payload.
                awaitingMetadata.remove(key)
                rejectedMetadata.remove(key)
                startWhenMetadataArrives.remove(key)
                // O216: Start ends the engine's path hold, never the person's upload-only choice.
                if (!uploadOnlyIntents.present(key)) handle.unsetFlags(org.libtorrent4j.TorrentFlags.UPLOAD_MODE)
                keepMetadataPeers()
                requestMetadataResumeSave(key, handle)
            }
            if (awaitingMetadata.contains(key)) startWhenMetadataArrives.add(key)
            // An explicit Start is the retry after the person freed space or
            // fixed access; a new failed write records a fresh error.
            storageFileErrors.remove(key)
            // An explicit Start supersedes the Start-off magnet's deferred
            // checked-alert pause as well as the native auto-stop flag.
            stopAfterMagnetCheck.remove(key, handle)
            handle.unsetFlags(org.libtorrent4j.TorrentFlags.STOP_WHEN_READY)
            // Files shortened or removed while stopped would otherwise be
            // served as complete: libtorrent re-hashes before any transfer,
            // then downloads only what is really missing.
            if (shortPayload) {
                // #2114: a seed peer remembered from when this job was complete
                // is not a connect candidate while the torrent counts as
                // finished, and libtorrent does not re-evaluate it when the
                // recheck turns the job back into a download (the entry stays
                // listed with no candidate, so neither tracker/DHT/manual
                // re-adds nor connect_peer revive it). Drop the stale entries;
                // peers are re-added fresh by the next announce or explicit add.
                handle.swig().clear_peers()
                handle.forceRecheck()
                startPayloadRechecks += key
            }
            handle.resume()
            // Only after native Start submission: an exception keeps the gate.
            // Future Stop/Start and process restoration remain separate P0.
            retireFirstStart(key)
            true
        }

    /**
     * Point-in-time checked-job restart guard: retain path containment and
     * native layout checks, but allow existing regular files at authorized
     * torrent paths. Native piece verification decides usable data. This
     * survey cannot defeat path replacement after inspection.
     */
    private fun inspectCheckedRestartCollision(key: String, handle: TorrentHandle): String? {
        val root = File(handle.savePath())
        val paths: List<String>
        val progress: List<Long>
        try {
            val info = handle.torrentFile() ?: return tr("engine.local_torrent_engine.native_metadata_unavailable_before_start",
                "Native metadata unavailable before Start")
            val files = info.files()
            val count = files.numFiles()
            if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count))
                return tr("engine.local_torrent_engine.torrent_file_layout_unsupported_before_start",
                    "Torrent file layout unsupported before Start")
            val nativeProgress = handle.fileProgress()
            if (nativeProgress.size != count)
                return tr("engine.local_torrent_engine.native_per_file_verification_status_unavailable_before",
                    "Native per-file verification status unavailable before Start")
            val selectedPaths = ArrayList<String>(count)
            val selectedProgress = ArrayList<Long>(count)
            for (index in 0 until count) {
                if (files.padFileAt(index)) continue
                selectedPaths += backingPath(key, files, index)
                selectedProgress += nativeProgress[index]
            }
            paths = selectedPaths
            progress = selectedProgress
        } catch (_: Exception) {
            return tr("engine.local_torrent_engine.native_file_paths_or_verification_status_unavailable",
                "Native file paths or verification status unavailable before Start")
        }
        if (paths.isEmpty()) return tr("engine.local_torrent_engine.torrent_has_no_inspectable_backing_paths",
            "Torrent has no inspectable backing paths")
        when (val reservation = checkedPayloadReservations.reserve(
            key, root, paths, allowExistingOwner = true
        )) {
            LocalCheckedPayloadReservations.Result.Reserved -> Unit
            is LocalCheckedPayloadReservations.Result.Refused ->
                return reservation.problem
        }
        return when (val check = LocalCheckedRestartGuard.inspect(root, paths, progress)) {
            LocalCheckedRestartGuard.Result.ClearAtObservation -> null
            is LocalCheckedRestartGuard.Result.Refused -> check.reason
        }
    }

    /**
     * After a completed stopped check of [handle], record a reviewed layout as verified when
     * every mapped file is wholly hash-verified at piece granularity. Persisted by the next
     * save; until then a restart keeps the record unverified and Start refused.
     */
    /**
     * Promote a pending layout only once its confirmation is durable. The prior layout's claim
     * and the Start fence are kept until (1) the promoted record, still carrying its prior, has
     * been saved for this exact handle and read back, (2) the exact reviewed files are found
     * again, and (3) the confirmed record has itself been saved and read back. A save that does
     * not confirm leaves the registration indeterminate, with both claims, until reopened.
     */
    private fun promoteCheckedMap(key: String, handle: TorrentHandle): Boolean {
        val candidate = synchronized(this) {
            synchronized(handles) {
                val record = layouts[key] ?: return false
                if (record.verified && record.prior == null) return true
                if (handles[key] != handle || layouts.isStaged(key)) return false
                val complete = try {
                    val files = handle.torrentFile()?.files() ?: return false
                    val verified = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
                    verified.size == files.numFiles() &&
                        record.map.keys.all { verified[it] == files.fileSize(it) }
                } catch (_: Exception) { false }
                if (!complete || layouts.isUnresolved(key) || layouts.isIndeterminate(key)) return false
                // The check read whatever held the names; it confirms the review only if those are
                // still the reviewed files. Otherwise nothing is promoted and the layout is unresolved.
                val root = try { File(handle.savePath()) } catch (_: Exception) { return false }
                if (!backingMatches(root, record)) {
                    layouts.unresolve(key)
                    return false
                }
                // Ordinary snapshots are fenced while the two reviewed writes are outstanding.
                layouts.stage(key, record.promoted())
            }
        }
        if (!durablyRecorded(key, handle, candidate)) return settleIndeterminate(key, candidate)
        // The durable record keeps its prior and both claims. It is confirmed only if the exact
        // reviewed files still hold the names now that the promotion is durable.
        val confirmed = synchronized(this) {
            synchronized(handles) {
                if (layouts.staged(key) != candidate) return false
                if (handles[key] != handle) return settleIndeterminate(key, candidate)
                val root = try { File(handle.savePath()) } catch (_: Exception) { null }
                if (root == null || !backingMatches(root, candidate)) {
                    layouts.commitUnresolved(key, candidate)
                    return false
                }
                layouts.stage(key, candidate.confirmed())
            }
        }
        // The confirmed form must itself be durable before the prior layout's claim is released:
        // a reopen must never find the promoted form, which claims both layouts, after another
        // transfer was allowed to take the prior name.
        if (!durablyRecorded(key, handle, confirmed)) return settleIndeterminate(key, confirmed)
        return synchronized(this) {
            synchronized(handles) {
                if (layouts.staged(key) != confirmed) return false
                if (handles[key] != handle) return settleIndeterminate(key, confirmed)
                val root = try { File(handle.savePath()) } catch (_: Exception) { null }
                val declared = try { declaredFiles(handle.torrentFile()!!.files()) } catch (_: Exception) { null }
                if (root == null || !backingMatches(root, confirmed)) {
                    // Replaced after the confirmed record was saved: it does not start, live or cold.
                    layouts.commitUnresolved(key, confirmed)
                    return false
                }
                // Only now is the prior layout's claim released.
                if (declared == null ||
                    !checkedPayloadReservations.narrowTo(key, root, layoutPaths(declared, confirmed.map)))
                    return settleIndeterminate(key, confirmed)
                layouts.commit(key, confirmed)
                layouts.checked(key)
                true
            }
        }
    }

    /** Save a snapshot of [handle] carrying [record] and read the durable record back. Unlocked. */
    private fun durablyRecorded(key: String, handle: TorrentHandle, record: LocalRetainedFileMap.Record): Boolean {
        val saved = config.stateDirectory != null && try {
            promotionSaveFault?.invoke(key)
            saveResumeDataFor(key, 10_000L, expectedHandle = handle, promotion = record)
        } catch (_: Exception) { false }
        // Independent readback of the durable record, not the bytes this process handed over.
        return saved && runCatching { resumeEvents?.current(key)?.let(LocalRetainedFileMap::read) }
            .getOrNull() == record
    }

    /**
     * Some snapshot may hold [staged], or none may: both claims stay and nothing starts until a
     * restart reopens whichever record the store holds.
     */
    private fun settleIndeterminate(key: String, staged: LocalRetainedFileMap.Record): Boolean = synchronized(this) {
        synchronized(handles) {
            layouts.saveFailed(key, staged)
        }
    }

    /** Place-relative backing path of a native file: the retained reviewed map entry, else declared. */
    private fun backingPath(key: String, files: org.libtorrent4j.FileStorage, index: Int): String =
        layouts[key]?.map?.get(index) ?: files.filePath(index)

    /** Declared non-pad payload paths of a stopped job with metadata, with its save folder. */
    private fun stoppedJobLayout(key: String): Pair<File, List<String>>? {
        val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
        // Foreign partial adoption maps declared names; a reviewed per-file layout is excluded.
        if (layouts[key] != null) return null
        val status = handle.status(TorrentHandle.QUERY_NAME)
        if (!status.runFlags().stopped || !status.hasMetadata()) return null
        val info = handle.torrentFile() ?: return null
        val paths = info.files().nativePayloadPaths() ?: return null
        return File(handle.savePath()) to paths
    }

    private fun partialOwner(key: String): LocalFolderOwner? {
        val handle = handles[key] ?: return null
        val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
        val identity = LocalResumeIdentity.read(info)
        if (identity.legacyLocator() != key) return null
        val generation = nativeReviewTokens[key]?.takeIf { it.isNotBlank() } ?: return null
        return LocalFolderOwner(identity, generation, handle.savePath())
    }

    /** Check both sides of every rename, including filenames such as movie.part owned by other jobs. */
    private fun partialPlaceProblem(folder: File, offer: ForeignPartialAddPlan.Offer, owner: String): String? {
        fileRenamePlaceProblem(folder.path)?.let { return it }
        if (offer.reusable.isEmpty()) return null
        val paths = offer.reusable.flatMap { listOf(it.relativeCandidatePath, it.declaredPath) }
        val observed = LocalPayloadCollisionSurvey.ownership(folder, paths, requireSingleLinks = true)
            as? LocalPayloadCollisionSurvey.Ownership.Known ?: return tr("engine.local_torrent_engine.partial_file_ownership_could_not_be_confirmed",
                "Partial file ownership could not be confirmed")
        if (observed.keys.size != paths.size || checkedPayloadReservations.claimedByOthers(owner, observed.keys))
            return tr("engine.local_torrent_engine.the_partial_files_overlap_another_download",
                "The partial files overlap another download")
        return competingBackingProblem(owner, observed.keys)
    }

    @Synchronized
    internal fun adoptPartialsBeforeAdd(bytes: ByteArray, folder: File, review: ForeignPartialAddPlan.Offer?):
        ForeignPartialAddPlan.Adoption {
        if (review == null || review.reusable.isEmpty()) return ForeignPartialAddPlan.Adoption.NotRequested
        if (!started || review.registration != null) return ForeignPartialAddPlan.Adoption.Refused(tr("engine.local_torrent_engine.review_add_again",
            "Review Add again"))
        partialPlaceProblem(folder, review, "")?.let { return ForeignPartialAddPlan.Adoption.Refused(it) }
        return ForeignPartialAddPlan.adoptReviewed(bytes, folder, review)
    }

    /** Read-only offer for the exact stopped registration, including a magnet after metadata. */
    internal fun foreignPartialOffer(infoHash: String, suffix: String? = null): ForeignPartialAddPlan.Offer? = try {
        val key = normal(infoHash)
        val (layout, owner) = synchronized(this) {
            (stoppedJobLayout(key) ?: return null) to (partialOwner(key) ?: return null)
        }
        val (folder, paths) = layout
        ForeignPartialAddPlan.offerForPaths(paths, folder, suffix)?.let { offer ->
            synchronized(this) {
                if (partialOwner(key) != owner || stoppedJobLayout(key) != layout) null
                else offer.copy(registration = owner, restriction = partialPlaceProblem(folder, offer, key))
            }
        }
    } catch (_: Exception) { null }

    /**
     * Explicit approval: rename exactly the reviewed, unchanged candidates (never replacing),
     * then queue libtorrent's full recheck. libtorrent4j keeps a paused job in CHECKING_FILES
     * without reading until Start, so the job stays stopped and the next ordinary Start
     * verifies every piece before any download. If the recheck cannot be queued the original
     * names are restored.
     */
    internal fun adoptForeignPartialsForStart(
        infoHash: String, reviewed: ForeignPartialAddPlan.Offer, cancelled: () -> Boolean = { false }
    ): ForeignPartialAddPlan.Adoption = synchronized(this) {
        synchronized(handles) {
            val key = normal(infoHash)
            if (checkedPayloadReservations.isRebinding(key))
                return ForeignPartialAddPlan.Adoption.Refused(tr("engine.local_torrent_engine.the_transfer_has_an_unconfirmed_folder_change",
                    "The transfer has an unconfirmed folder change"))
            val layout = try { stoppedJobLayout(key) } catch (_: Exception) { null }
                ?: return ForeignPartialAddPlan.Adoption.Refused(tr("engine.local_torrent_engine.the_transfer_is_not_stopped_with_known",
                    "The transfer is not stopped with known files"))
            val (folder, paths) = layout
            if (unresolvedVerifiedRestores.isNotEmpty())
                return ForeignPartialAddPlan.Adoption.Refused(UNRESOLVED_VERIFIED_BACKING)
            if (reviewed.registration == null || reviewed.registration != partialOwner(key))
                return ForeignPartialAddPlan.Adoption.Refused(tr("engine.local_torrent_engine.the_stopped_registration_changed",
                    "The stopped registration changed"))
            partialPlaceProblem(folder, reviewed, key)?.let { return ForeignPartialAddPlan.Adoption.Refused(it) }
            val adoption = ForeignPartialAddPlan.adoptReviewedPaths(paths, folder, reviewed, cancelled)
            if (adoption is ForeignPartialAddPlan.Adoption.Renamed) {
                val queued = try { handles[key]?.forceRecheck(); handles[key] != null } catch (_: Exception) { false }
                if (!queued) {
                    val restored = ForeignPartialAddPlan.undo(folder, adoption)
                    return ForeignPartialAddPlan.Adoption.Refused(tr("engine.local_torrent_engine.the_piece_check_could_not_be_queued",
                        "The piece check could not be queued{restored, select, yes {; original names restored} other {; some names " +
                        "could not be restored}}",
                        restored))
                }
            }
            adoption
        }
    }

    private data class MovedFolderLayout(
        val saveFolder: File, val entries: List<LocalMovedFolderFinder.Entry>, val nativeReviewToken: String,
        val identity: TorrentIdentity? = null,
        /** When it was added and finished, and files it is known to have used: clues for where to look first. */
        val dates: List<Long> = emptyList(), val known: List<LocalBackingIdentity> = emptyList()
    ) {
        fun matches(expected: LocalFolderOwner) = identity == expected.identity &&
            nativeReviewToken == expected.token && saveFolder.path == expected.place
    }

    /** Effective non-pad files with their lengths, and the save folder, of a STOPPED job with metadata. */
    private fun movedFolderLayout(key: String): MovedFolderLayout? {
        val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
        val token = nativeReviewTokens[key]?.takeIf { it.isNotEmpty() } ?: return null
        val status = handle.status(TorrentHandle.QUERY_NAME)
        if (!status.runFlags().stopped || !status.hasMetadata()) return null
        val info = handle.torrentFile() ?: return null
        val files = info.files()
        val entries = files.mapNativePayload { LocalMovedFolderFinder.Entry(backingPath(key, files, it), files.fileSize(it)) }
            ?: return null
        val proof = readVerifiedInfohashes(key)?.takeIf { it.nativeRegistration == token } ?: return null
        return MovedFolderLayout(File(handle.savePath()), entries, token, proof.identity,
            listOf(status.addedTime(), status.completedTime()).filter { it > 0 }, layouts[key]?.identities?.values?.toList().orEmpty())
    }

    /**
     * Read-only (TRANSFER-FILE-RECOVERY "Find"): where a STOPPED job's whole folder may have been
     * moved to, inside [searchRoots]. Null when the job is not stopped with known files.
     */
    internal fun findMovedFolder(
        infoHash: String, searchRoots: List<File>, cancelled: () -> Boolean = { false }
    ): LocalMovedFolderFinder.Result? = findFolder(infoHash, searchRoots, cancelled, null)

    internal fun findFolder(
        infoHash: String, searchRoots: List<File>, cancelled: () -> Boolean, owner: LocalFolderOwner?,
        hints: RecoveryHints = RecoveryHints()
    ): LocalMovedFolderFinder.Result? {
        val key = normal(infoHash)
        val layout = try {
            synchronized(this) { synchronized(handles) { movedFolderLayout(key) } }
        } catch (_: Exception) { null } ?: return null
        if (owner != null && !layout.matches(owner)) return null
        val originalResolved = runCatching { layout.saveFolder.canonicalFile }.getOrNull()
            ?: return LocalMovedFolderFinder.Result.Unknown(tr("engine.local_torrent_engine.the_original_folder_could_not_be_resolved",
                "The original folder could not be resolved"))
        val found = LocalMovedFolderFinder.find(layout.saveFolder, layout.entries, searchRoots, hints.copy(
            names = hints.names + layout.entries.first().path.substringBefore('/'), dates = layout.dates), layout.known, cancelled)
        if (found !is LocalMovedFolderFinder.Result.Found) return found
        if (cancelled()) return LocalMovedFolderFinder.Result.Unknown(tr("common.search_stopped", "Search stopped"))
        val candidates = found.candidates.mapNotNull { candidate ->
            val target = runCatching { candidate.saveFolder.canonicalFile }.getOrNull() ?: return@mapNotNull null
            candidate.copy(rebindReview = LocalMovedFolderFinder.RebindReview(
                layout.nativeReviewToken, layout.saveFolder, originalResolved, target, requireNotNull(layout.identity)))
        }
        val stillCurrent = runCatching {
            synchronized(this) {
                synchronized(handles) {
                    movedFolderLayout(key) == layout && layout.saveFolder.canonicalFile == originalResolved
                }
            }
        }.getOrDefault(false)
        if (cancelled()) return LocalMovedFolderFinder.Result.Unknown(tr("common.search_stopped", "Search stopped"))
        if (!stillCurrent || candidates.isEmpty())
            return LocalMovedFolderFinder.Result.Unknown(tr("engine.local_torrent_engine.the_transfer_or_folder_changed_during_the",
                "The transfer or folder changed during the search"))
        return found.copy(candidates = candidates)
    }

    /**
     * Explicit approval (TRANSFER-FILE-RECOVERY "Apply"): point a STOPPED job at the folder its
     * files were moved to. libtorrent's `reset_save_path` changes only the save folder; it moves,
     * renames, creates and deletes no file. The reviewed scan is revalidated first: if any file
     * reappeared in the original folder or changed in the found one, nothing happens. The job
     * stays stopped; the caller's recheck is what verifies pieces. Never retried automatically.
     */
    internal fun rebindMovedFolder(
        infoHash: String, reviewed: LocalMovedFolderFinder.Candidate, readbackTimeoutMs: Long = 5_000
    ): LocalMovedFolderRebind = rebindStoppedFolder(infoHash, reviewed, readbackTimeoutMs, originalMayRemain = false)

    /** A second owner of this pathname can write without increasing the link count. */
    @Synchronized
    internal fun independentStoppedBacking(row: LocalTransferStatus, donor: Boolean = false): Boolean =
        row.stopped && registrationStillStopped(row) && independentBacking(row, donor)

    /** Read-only source only. A finished subset with skipped files is not a complete seed. */
    @Synchronized
    internal fun independentSeedingSource(row: LocalTransferStatus): Boolean {
        val live = status(row.infoHash) ?: return false
        return row.matchesRegistration(live) && !row.stopped && !live.stopped &&
            live.state == LocalTransferState.SEEDING && live.error == null &&
            !live.automaticallyManaged && !live.waitingForSlot && !live.stopsAfterCheck &&
            live.wantedBytes in 1L..StoppedPieceComparison.SEARCH_LIMIT &&
            live.doneBytes == live.wantedBytes && live.progressPpm == 1_000_000 &&
            // A running seed can contribute one complete independently verifiable
            // member. Keep every sibling in the collision and hard-link survey.
            independentBacking(live, donor = true)
    }

    /** Read-only layer capture. The one stopped metadata-free job has no
     * file roster, so exclude its entire folder from this source review. */
    @Synchronized
    internal fun independentLayerSource(row: LocalTransferStatus, target: LocalPendingDefinition.Target): Boolean {
        if (row.infoHash == target.key || !row.stopped || !registrationStillStopped(row) ||
            stoppedRequestDigest(target.key, target.token, target.place) == null) return false
        val roots = try {
            listOf(row.savePath, target.place).map { path ->
                val root = File(path).toPath().toRealPath()
                val folder = LocalExclusiveRename.folder(root) ?: return false
                LocalPayloadCollisionSurvey.aliasKey(root.toString()).trimEnd('/') + "/" to folder
            }
        } catch (_: Exception) { return false }
        if (roots[0].second == roots[1].second || roots[0].first.startsWith(roots[1].first) ||
            roots[1].first.startsWith(roots[0].first)) return false
        return independentBacking(row, donor = true, layerTarget = target)
    }

    private fun independentBacking(row: LocalTransferStatus, donor: Boolean,
                                   layerTarget: LocalPendingDefinition.Target? = null): Boolean {
        val key = row.infoHash
        if (checkedPayloadReservations.isRebinding(key) ||
            layouts.isUnsettled(key) || layouts.isUnresolved(key)) return false
        val limit = if (donor) StoppedPieceComparison.MAX_MEMBERS else 1
        val files = readVerifiedFileInventory(key, limit)?.files?.takeIf { it.isNotEmpty() } ?: return false
        val selected = LocalPayloadCollisionSurvey.ownership(File(row.savePath), files.map { it.path },
            requireSingleLinks = true) as? LocalPayloadCollisionSurvey.Ownership.Known ?: return false
        return !checkedPayloadReservations.claimedByOthers(key, selected.keys) &&
            competingBackingProblem(key, selected.keys, layerTarget) == null
    }

    /** Added stopped and never started since. Reattaching a file is refused until then. */
    internal fun firstStartPending(infoHash: String): Boolean = checkedFirstStarts.containsKey(normal(infoHash))

    /** No registration, including the reviewed one, may already claim this new name. */
    @Synchronized
    internal fun availableMemberCopy(root: File, path: String): Boolean {
        if (fileRenamePlaceProblem(root.path) != null || !LocalExclusiveRename.absent(File(root, path).toPath()))
            return false
        val keys = LocalPayloadCollisionSurvey.ownershipKeys(root, listOf(path)) ?: return false
        return !checkedPayloadReservations.claimedByOthers("", keys) && competingBackingProblem("", keys) == null
    }

    /** Only an independent, full-length copy with the reviewed piece map can become backing. Neither original is a deletion candidate. */
    internal fun switchToReconstruction(
        source: LocalTransferStatus, target: LocalTransferStatus, folder: File, name: String,
        staged: LocalExclusiveRename.Observed, current: () -> Boolean
    ): LocalMovedFolderRebind {
        val refused = LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_verified_copy_or_its_stopped_owners",
            "The verified copy or its stopped owners changed"))
        if (config.stateDirectory == null || source.infoHash == target.infoHash || source.identityUnresolved || target.identityUnresolved ||
            name.isEmpty() || name == "." || name == ".." ||
            name.any { it == '/' || it.code == 92 } || staged.links != 1 || folder.canonicalFile != folder ||
            staged.identity.backing.size != target.wantedBytes) return refused
        val entries = listOf(LocalMovedFolderFinder.Entry(name, target.wantedBytes))
        val found = LocalMovedFolderFinder.evaluate(folder, entries)?.takeIf { it.complete == 1 } ?: return refused
        val original = File(target.savePath)
        val candidate = found.copy(rebindReview = LocalMovedFolderFinder.RebindReview(
            target.nativeReviewToken, original, original.canonicalFile, folder,
            target.verifiedV2Identity ?: TorrentIdentity(target.infoHash, null)))
        return rebindStoppedFolder(target.infoHash, candidate, 5_000, originalMayRemain = true) {
            current() && listOf(source, target).all { reviewed ->
                val row = status(reviewed.infoHash)
                reviewed.matchesRegistration(row) && row != null && row.stopped == reviewed.stopped && !row.automaticallyManaged &&
                    !row.stopsAfterCheck && row.error == null && row.doneBytes == reviewed.doneBytes &&
                    row.wantedBytes == reviewed.wantedBytes && row.state == reviewed.state &&
                    (row.state == LocalTransferState.DOWNLOADING ||
                        reviewed === source && row.doneBytes == row.wantedBytes && row.progressPpm == 1_000_000 &&
                        row.state in setOf(LocalTransferState.SEEDING, LocalTransferState.FINISHED)) &&
                    (if (reviewed === source && !reviewed.stopped) independentSeedingSource(row)
                     else independentStoppedBacking(row, donor = reviewed === source)) &&
                    readVerifiedInfohashes(reviewed.infoHash)?.let { proof ->
                        proof.nativeRegistration == reviewed.nativeReviewToken &&
                            proof.identity == (reviewed.verifiedV2Identity ?: TorrentIdentity(reviewed.infoHash, null))
                    } == true
            } && LocalExclusiveRename.observe(File(folder, name).toPath()) == staged
        }
    }

    private fun mappedFolderMatches(key: String, handle: TorrentHandle, target: File): Boolean {
        val record = layouts[key] ?: return handle.swig().get_resume_data().get_renamed_files().isEmpty()
        if (!record.verified || record.prior != null || !mappedFilesIntact(target, record)) return false
        val declared = declaredFiles(requireNotNull(handle.torrentFile()).files())
        val native = handle.swig().get_resume_data().get_renamed_files().entries
            .associate { (k, v) -> k as Int to v as String }
        return native == LocalRetainedFileMap.nativeExportForm(record.nativeOverrides,
            LocalRetainedFileMap.torrentFolder(declared))
    }

    /**
     * The shared rebind. [originalMayRemain] is true only for a copy this engine just made
     * ([switchToCopy] or [switchToReconstruction]), whose originals intentionally stay where they are.
     */
    private fun rebindStoppedFolder(
        infoHash: String, reviewed: LocalMovedFolderFinder.Candidate, readbackTimeoutMs: Long,
        originalMayRemain: Boolean, approved: () -> Boolean = { true }
    ): LocalMovedFolderRebind =
        recorded(infoHash, TransferActionKind.LOCATION, LocalMovedFolderRebind::recorded) {
            rebindStoppedFolderNow(infoHash, reviewed, readbackTimeoutMs, originalMayRemain, approved)
        }

    private fun rebindStoppedFolderNow(
        infoHash: String, reviewed: LocalMovedFolderFinder.Candidate, readbackTimeoutMs: Long,
        originalMayRemain: Boolean, approved: () -> Boolean
    ): LocalMovedFolderRebind {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val target = try { reviewed.saveFolder.canonicalFile } catch (_: Exception) {
            return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_found_folder_can_no_longer_be",
                "The found folder can no longer be read"))
        }
        val review = reviewed.rebindReview
            ?: return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.scan_again_to_review_this_transfer_and",
                "Scan again to review this transfer and folder"))
        val unconfirmed = tr("engine.local_torrent_engine.folder_change_unconfirmed_restart_the_local_engine",
            "Folder change unconfirmed. Restart the Local engine before starting this transfer")
        val (handle, expectedEntries) = synchronized(this) {
            synchronized(handles) {
                if (checkedPayloadReservations.isRebinding(key))
                    return LocalMovedFolderRebind.Refused(unconfirmed)
                handles[key]?.takeIf { it.isValid && shareModeHeld(key, it) }?.let {
                    return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.leave_share_mode_before_changing_this_transfers",
                        "Leave share mode before changing this transfer's folder"))
                }
                val layout = try { movedFolderLayout(key) } catch (_: Exception) { null }
                    ?: return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_transfer_is_not_stopped_with_known",
                        "The transfer is not stopped with known files"))
                val (original, entries, token) = layout
                val originalResolved = runCatching { original.canonicalFile }.getOrNull()
                if (review.identity != layout.identity || review.nativeReviewToken != token || review.original != original ||
                    review.originalResolved != originalResolved || review.destinationResolved != target)
                    return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_transfer_or_folder_changed_since_the",
                        "The transfer or folder changed since the scan"))
                val exact = handles[key] ?: return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_transfer_is_no_longer_listed",
                    "The transfer is no longer listed"))
                val paths = entries.map { it.path }
                val mapped = layouts[key]
                if (mapped != null && (originalMayRemain || layouts.isUnsettled(key) ||
                        renameJournal?.present(key) == true || stoppedVerificationRequests.contains(key) ||
                        checkedStartProblems[key]?.let { it != layouts.filesChanged } == true))
                    return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.finish_checking_or_restoring_the_reviewed_files",
                        "Finish checking or restoring the reviewed files first"))
                val safeLayout = runCatching {
                    exact.hasPlainRelocationBacking() && mappedFolderMatches(key, exact, target)
                }.getOrDefault(false)
                if (!safeLayout || awaitingMetadata.contains(key) || startWhenMetadataArrives.contains(key))
                    return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_stopped_transfers_backing_layout_cannot_be",
                        "The stopped transfer's backing layout cannot be confirmed"))
                checkedFirstStarts[key]?.let { pending ->
                    if (pending.paths != paths || pending.saveDirectory.absoluteFile != original.absoluteFile)
                        return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_transfers_original_download_paths_changed",
                            "The transfer's original download paths changed"))
                }
                if (!originalMayRemain &&
                    entries.any { !Files.notExists(File(original, it.path).toPath(), LinkOption.NOFOLLOW_LINKS) })
                    return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.files_are_back_in_the_original_folder",
                        "Files are back in the original folder; scan again"))
                val fresh = LocalMovedFolderFinder.evaluate(target, entries)
                if (fresh == null || fresh.seen != reviewed.seen)
                    return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_found_files_changed_since_the_scan",
                        "The found files changed since the scan; scan again"))
                val selected = LocalPayloadCollisionSurvey.ownershipKeys(reviewed.saveFolder, paths)
                    ?: return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_found_folders_backing_paths_cannot_be",
                        "The found folder's backing paths cannot be confirmed"))
                competingBackingProblem(key, selected)?.let { return LocalMovedFolderRebind.Refused(it) }
                if (!approved()) return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_reviewed_transfer_or_copy_changed",
                    "The reviewed transfer or copy changed"))
                val hadOriginal = checkedPayloadReservations.hasReservation(key)
                if (hadOriginal) {
                    if (!checkedPayloadReservations.matchesRebindSource(key, original, paths))
                        return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_transfers_original_download_paths_changed",
                            "The transfer's original download paths changed"))
                } else {
                    val originalKeys = LocalPayloadCollisionSurvey.ownershipKeys(original, paths)
                        ?: return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_original_folders_backing_paths_cannot_be",
                            "The original folder's backing paths cannot be confirmed"))
                    competingBackingProblem(key, originalKeys)?.let { return LocalMovedFolderRebind.Refused(it) }
                    when (val reserved = checkedPayloadReservations.reserve(key, original, paths)) {
                        LocalCheckedPayloadReservations.Result.Reserved -> Unit
                        is LocalCheckedPayloadReservations.Result.Refused ->
                            return LocalMovedFolderRebind.Refused(reserved.problem)
                    }
                }
                when (val reserved = checkedPayloadReservations.reserveRebindTarget(key, target, paths)) {
                    LocalCheckedPayloadReservations.Result.Reserved -> Unit
                    is LocalCheckedPayloadReservations.Result.Refused -> {
                        if (!hadOriginal) checkedPayloadReservations.release(key)
                        return LocalMovedFolderRebind.Refused(reserved.problem)
                    }
                }
                // Every snapshot from this point (including a delayed alert for the
                // old folder) must keep Start held across restart until a fresh check.
                if (mapped != null) {
                    layouts.moving(key, mapped)
                }
                checkedStartProblems[key] = unconfirmed
                try {
                    exact.moveStorage(target.path, org.libtorrent4j.MoveFlags.RESET_SAVE_PATH)
                } catch (_: Exception) {
                    return LocalMovedFolderRebind.Uncertain(unconfirmed)
                }
                exact to entries
            }
        }
        val deadline = System.nanoTime() + readbackTimeoutMs * 1_000_000
        var confirmed = false
        while (!confirmed && System.nanoTime() < deadline) {
            confirmed = synchronized(this) {
                synchronized(handles) readback@{
                    if (handles[key] != handle) return LocalMovedFolderRebind.Uncertain(unconfirmed)
                    val observed = runCatching { movedFolderLayout(key) }.getOrNull()
                    if (observed?.saveFolder != target) return@readback false
                    val paths = expectedEntries.map { it.path }
                    if (observed.identity != review.identity || observed.nativeReviewToken != review.nativeReviewToken ||
                        observed.entries != expectedEntries ||
                        !runCatching { mappedFolderMatches(key, handle, target) }.getOrDefault(false) ||
                        LocalPayloadCollisionSurvey.ownershipKeys(target, paths) == null ||
                        !checkedPayloadReservations.confirmRebind(key, target, paths))
                        return LocalMovedFolderRebind.Uncertain(unconfirmed)
                    checkedFirstStarts[key]?.let { checkedFirstStarts[key] = it.copy(saveDirectory = target) }
                    if (layouts[key] != null) checkedStartProblems[key] = layouts.filesChanged
                    else checkedStartProblems.remove(key, unconfirmed)
                    true
                }
            }
            if (!confirmed) try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return LocalMovedFolderRebind.Uncertain(unconfirmed)
            }
        }
        if (!confirmed) return LocalMovedFolderRebind.Uncertain(unconfirmed)
        val persisted = saveResumeDataFor(key, 3_000L, expectedHandle = handle)
        // Independent proof that the change touched no file in the found folder.
        val untouched = try {
            reviewed.seen.all { seen -> File(target, seen.path).let { it.length() == seen.length && it.lastModified() == seen.modified } }
        } catch (_: Exception) { false }
        return LocalMovedFolderRebind.Rebound(target, persisted, untouched)
    }

    /** Repointing and relocation agree on the native backing state before applying their own file proof. */
    private fun TorrentHandle.hasPlainRelocationBacking(): Boolean {
        val flags = withBasicNativeStatus { it.runFlags() }
        if (flags.automaticallyManaged || flags.stopWhenReady) return false
        val resume = swig().get_resume_data()
        return try { resume.getPart_file_dir().isEmpty() } finally { resume.delete() }
    }

    /** Read-only: whether a stopped job's whole payload can be copied, and its total size. */
    private fun relocationLayout(key: String, independentCopy: Boolean): Pair<MovedFolderLayout, String?> {
        val layout = movedFolderLayout(key) ?: return MovedFolderLayout(File(""), emptyList(), "") to
            tr("engine.local_torrent_engine.the_transfer_must_be_stopped_with_known", "The transfer must be stopped with known files")
        val handle = handles[key] ?: return layout to tr("engine.local_torrent_engine.the_transfer_is_no_longer_listed",
            "The transfer is no longer listed")
        if (checkedPayloadReservations.isRebinding(key) || checkedStartProblems.containsKey(key) ||
            awaitingMetadata.contains(key) || startWhenMetadataArrives.contains(key) ||
            layouts.isUnresolved(key) || layouts.isUnsettled(key) ||
            renameJournal?.present(key) == true)
            return layout to tr("engine.local_torrent_engine.finish_checking_or_restoring_this_transfer_first",
                "Finish checking or restoring this transfer first")
        val plain = runCatching {
            handle.hasPlainRelocationBacking() && (independentCopy || layouts[key] == null) &&
                mappedFolderMatches(key, handle, layout.saveFolder)
        }.getOrDefault(false)
        if (!plain) return layout to tr("engine.local_torrent_engine.transfers_with_renamed_or_reattached_files_cannot",
            "Transfers with renamed or reattached files cannot be moved yet")
        val complete = runCatching {
            val info = handle.torrentFile()!!.files()
            val progress = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
            (0 until info.numFiles()).all { info.padFileAt(it) || progress[it] == info.fileSize(it) }
        }.getOrDefault(false)
        if (!complete) return layout to tr("engine.local_torrent_engine.only_a_complete_transfer_can_be_moved",
            "Only a complete transfer can be moved")
        return layout to null
    }

    /**
     * Explicit approval (TRANSFER-FILE-RECOVERY, Local relocation): copy one STOPPED, complete
     * job's payload into [destination] by [LocalPayloadCopy]. The job and its files are not
     * changed; [switchToCopy] then points the job at the copy. Long-running; [cancelled] stops it
     * and removes only what it created.
     */
    internal fun copyStoppedPayload(
        infoHash: String, destination: File, cancelled: () -> Boolean = { false }, progress: (Long) -> Unit = {}
    ): Pair<LocalRelocationCopy?, LocalPayloadCopy.Result> =
        copyReviewedPayload(infoHash, destination, cancelled, progress, null)

    internal fun copyReviewedPayload(
        infoHash: String, destination: File, cancelled: () -> Boolean,
        progress: (Long) -> Unit, owner: LocalFolderOwner?,
        // Source relative path -> copy's relative path. A renamed copy is
        // never offered as this job's moved folder.
        renamed: Map<String, String>? = null,
        // The same bytes cut into other files. Never offered as a moved folder either.
        recut: LocalPayloadCopy.Recut? = null
    ): Pair<LocalRelocationCopy?, LocalPayloadCopy.Result> {
        require(renamed == null || recut == null)
        val key = normal(infoHash)
        var targets: List<String> = emptyList()
        var pins: Map<String, LocalBackingIdentity> = emptyMap()
        val layout = synchronized(this) {
            synchronized(handles) {
                val (layout, problem) = try { relocationLayout(key, (renamed != null || recut != null) && owner != null) } catch (_: Exception) {
                    MovedFolderLayout(File(""), emptyList(), "") to tr("engine.local_torrent_engine.the_transfer_must_be_stopped_with_known",
                        "The transfer must be stopped with known files")
                }
                if (problem != null) return null to LocalPayloadCopy.Result.Refused(problem)
                if (owner != null && !layout.matches(owner))
                    return null to LocalPayloadCopy.Result.Refused(tr("engine.local_torrent_engine.the_reviewed_transfer_or_place_changed",
                        "The reviewed transfer or Place changed"))
                val paths = layout.entries.map { it.path }
                layouts[key]?.let { record ->
                    pins = record.identities.entries.associate { (index, id) -> record.map.getValue(index) to id }
                }
                if (recut != null && recut.sources.sorted() != paths.sorted())
                    return null to LocalPayloadCopy.Result.Refused(tr("engine.local_torrent_engine.the_reviewed_files_changed",
                        "The reviewed files changed"))
                targets = if (recut != null) recut.files.map { it.first } else if (renamed == null) paths else paths.map {
                    renamed[it] ?: return null to LocalPayloadCopy.Result.Refused(tr("engine.local_torrent_engine.the_reviewed_files_changed",
                        "The reviewed files changed"))
                }
                if (renamed != null && renamed.size != paths.size)
                    return null to LocalPayloadCopy.Result.Refused(tr("engine.local_torrent_engine.the_reviewed_files_changed",
                        "The reviewed files changed"))
                val keys = LocalPayloadCollisionSurvey.ownershipKeys(destination, targets)
                    ?: return null to LocalPayloadCopy.Result.Refused(tr("engine.local_torrent_engine.the_destination_folder_cannot_be_confirmed",
                        "The destination folder cannot be confirmed"))
                competingBackingProblem(key, keys)?.let { return null to LocalPayloadCopy.Result.Refused(it) }
                if (checkedPayloadReservations.claimedByAnyone(keys))
                    return null to LocalPayloadCopy.Result.Refused(tr("engine.local_torrent_engine.another_transfer_uses_that_folder_for_these",
                        "Another transfer uses that folder for these files"))
                layout
            }
        }
        // A recut reads the same originals, in the order the review laid them end to end.
        val entries = if (recut == null) layout.entries else layout.entries.associateBy { it.path }.let { named ->
            recut.sources.map(named::getValue) }
        val paths = entries.map { it.path }
        fun rollback(root: java.nio.file.Path, created: List<LocalPayloadCopy.Created>): Boolean {
            val verified = created.filter { LocalPayloadCopy.intact(root, it) }.toSet()
            synchronized(this) {
                synchronized(handles) {
                    if (!started) return false
                    val keys = LocalPayloadCollisionSurvey.ownershipKeys(root.toFile(), targets) ?: return false
                    // Include the original job too. It may have moved or been replaced during IO.
                    if (competingBackingProblem("", keys) != null || checkedPayloadReservations.claimedByAnyone(keys))
                        return false
                    return LocalPayloadCopy.removeVerified(root, created, verified)
                }
            }
        }
        val result = LocalPayloadCopy.copy(layout.saveFolder, destination, paths, entries.map { it.length },
            targets = targets, targetLengths = recut?.files?.map { it.second }, cancelled = cancelled,
            progress = progress, rollback = ::rollback, reviewedBacking = pins)
        if (result !is LocalPayloadCopy.Result.Copied) return null to result
        if (renamed != null || recut != null) return null to result
        val target = result.destination
        val found = LocalMovedFolderFinder.evaluate(target, layout.entries)
        val originalResolved = runCatching { layout.saveFolder.canonicalFile }.getOrNull()
        if (found == null || found.complete != found.total || originalResolved == null) {
            return null to LocalPayloadCopy.Result.Stopped(tr("engine.local_torrent_engine.the_copy_could_not_be_confirmed",
                "The copy could not be confirmed"),
                rollback(target.toPath(), result.created))
        }
        val candidate = found.copy(rebindReview = LocalMovedFolderFinder.RebindReview(
            layout.nativeReviewToken, layout.saveFolder, originalResolved, target.canonicalFile,
            requireNotNull(layout.identity)))
        return LocalRelocationCopy(key, layout.saveFolder, target, result.originals, result.created, result.bytes,
            candidate) to result
    }

    /**
     * Point the STOPPED job at [copy] through the same rebind as a found moved folder: reviewed
     * token and Place, competing claims, `reset_save_path` and readback. The originals stay. On
     * a refusal keep the completed copy. Another job may now own its paths.
     */
    internal fun switchToCopy(copy: LocalRelocationCopy, readbackTimeoutMs: Long = 5_000): LocalMovedFolderRebind {
        val files = copy.pairedFiles()
        if (files == null || copy.originals.any { !LocalPayloadCopy.originalIntact(copy.original.toPath(), it) } ||
            copy.created.any { !LocalPayloadCopy.intact(copy.destination.toPath(), it) })
            return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_originals_or_copy_changed_before_the",
                "The originals or copy changed before the transfer could use them"))
        val result = rebindStoppedFolder(copy.infoHash, copy.candidate, readbackTimeoutMs, originalMayRemain = true) {
            files.all { LocalPayloadCopy.copiedFileCurrent(copy.destination.toPath(), it) } &&
                copy.originals.all { LocalPayloadCopy.originalCurrent(copy.original.toPath(), it) }
        }
        if (result is LocalMovedFolderRebind.Refused) {
            return LocalMovedFolderRebind.Refused(tr("engine.local_torrent_engine.the_copy_was_left_in_place_for",
                "{reason}; the copy was left in place for review",
                result.reason))
        }
        return result
    }

    /** The registration may have changed while a folder command was waiting for readback. */
    @Synchronized
    private fun reboundRegistration(candidate: LocalMovedFolderFinder.Candidate): LocalTransferStatus? {
        val review = candidate.rebindReview ?: return null
        val key = review.identity.legacyLocator()
        val row = status(key) ?: return null
        if (row.nativeReviewToken != review.nativeReviewToken || row.identityUnresolved ||
            row.savePath != review.destinationResolved.path || !registrationStillStopped(row) ||
            readVerifiedInfohashes(key)?.identity != review.identity) return null
        return row
    }

    internal fun recheckRebound(candidate: LocalMovedFolderFinder.Candidate, timeoutMs: Long = 600_000): LocalCommandResult {
        val registration = reboundRegistration(candidate) ?: return LocalCommandResult(LocalCommandOutcome.REFUSED, null)
        return recheckRegistration(registration, timeoutMs)
    }

    /**
     * Separate explicit approval: remove exactly the original files of a completed move. The job
     * must be stopped on [copy]'s folder, and a fresh stopped check, run here immediately before
     * anything is removed, must verify every piece there (a rebind alone keeps the old piece
     * state, which is no evidence about the copy). Each original must still be the exact
     * single-link file that was copied, and no job may claim its path. Folders on the way are
     * removed only when empty; the Place root never is.
     */
    internal fun removeOriginalFiles(copy: LocalRelocationCopy, checkTimeoutMs: Long = 600_000): LocalOriginalRemoval =
        recorded(copy.infoHash, TransferActionKind.DELETE_FILES, LocalOriginalRemoval::recorded) {
            removeOriginalFilesNow(copy, checkTimeoutMs)
        }

    private fun removeOriginalFilesNow(copy: LocalRelocationCopy, checkTimeoutMs: Long): LocalOriginalRemoval {
        val key = normal(copy.infoHash)
        val review = copy.candidate.rebindReview
        if (review == null || review.identity.legacyLocator() != key || review.original != copy.original ||
            copy.destination != copy.candidate.saveFolder)
            return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_folder_review_no_longer_matches_this",
                "The folder review no longer matches this copy"))
        val copiedFiles = copy.pairedFiles()
            ?: return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_copied_file_list_is_incomplete_originals",
                "The copied file list is incomplete. Originals kept"))
        val check = recheckRebound(copy.candidate, checkTimeoutMs)
        if (check.outcome != LocalCommandOutcome.VERIFIED || check.status?.progressPpm != 1_000_000)
            return LocalOriginalRemoval.Refused(
                if (check.outcome == LocalCommandOutcome.REFUSED) tr("engine.local_torrent_engine.stop_the_transfer_to_remove_the_original",
                    "Stop the transfer to remove the original files")
                else tr("engine.local_torrent_engine.every_piece_of_the_new_copy_must",
                    "Every piece of the new copy must check out first; nothing was removed"))
        // Read outside the engine lock. Revalidate registration, paths and ownership
        // under both locks below before allowing even the first unlink.
        if (copy.originals.any { !LocalPayloadCopy.originalIntact(copy.original.toPath(), it) } ||
            copy.created.any { !LocalPayloadCopy.intact(copy.destination.toPath(), it) })
            return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_original_or_copied_content_changed_nothing",
                "The original or copied content changed; nothing was removed"))
        synchronized(this) {
            synchronized(handles) {
                val handle = handles[key]?.takeIf { started && runCatching { it.isValid }.getOrDefault(false) }
                    ?: return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_transfer_is_no_longer_listed",
                        "The transfer is no longer listed"))
                // O217: share mode sets every priority to skip; those files were not skipped by the person.
                if (shareModeHeld(key, handle))
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.leave_share_mode_first_its_file_choices",
                        "Leave share mode first. Its file choices are temporary"))
                if (reboundRegistration(copy.candidate) == null)
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_transfer_registration_changed_during_its_check",
                        "The transfer registration changed during its check"))
                val now = runCatching { File(handle.savePath()).canonicalFile }.getOrNull()
                val there = runCatching { copy.destination.canonicalFile }.getOrNull()
                val original = runCatching { copy.original.canonicalFile }.getOrNull()
                if (now == null || there == null || now != there || original == null || original != review.originalResolved || original == there)
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_transfer_no_longer_uses_the_copied",
                        "The transfer no longer uses the copied folder"))
                // A live switch alone cannot justify deleting the only copy at
                // the path a cold engine would use. Inspect the committed bytes.
                val persisted = withStoredResume(key) { saved ->
                    File(saved.savePath).canonicalFile == there &&
                        saved.torrentInfo?.takeIf { it.isValid }?.let(LocalResumeIdentity::read) == review.identity &&
                        LocalResumeIdentity.read(saved.infoHashes) == review.identity && saved.hasDefaultBacking()
                }
                if (persisted != true)
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_saved_transfer_does_not_confirm_the",
                        "The saved transfer does not confirm the copy; originals kept"))
                // Still stopped and complete since the check just made.
                val unchanged = runCatching {
                    handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { status ->
                        status.runFlags().stopped && status.progressPpm() == 1_000_000
                    }
                }.getOrDefault(false)
                if (!unchanged || checkedPayloadReservations.isRebinding(key) || checkedStartProblems.containsKey(key))
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_transfer_changed_during_its_check_nothing",
                        "The transfer changed during its check; nothing was removed"))
                if (copiedFiles.any { !LocalPayloadCopy.copiedFileCurrent(there.toPath(), it) })
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_destination_changed_during_verification_originals_ke",
                        "The destination changed during verification. Originals kept"))
                val paths = copy.originals.map { it.path }
                for (item in copy.originals) {
                    if (!LocalPayloadCopy.originalCurrent(original.toPath(), item))
                        return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.changed_since_it_was_copied_nothing_was",
                            "\"{path}\" changed since it was copied; nothing was removed",
                            item.path))
                }
                val keys = LocalPayloadCollisionSurvey.ownershipKeys(original, paths)
                    ?: return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_original_folder_cannot_be_confirmed",
                        "The original folder cannot be confirmed"))
                competingBackingProblem(key, keys)?.let { return LocalOriginalRemoval.Refused(it) }
                if (checkedPayloadReservations.claimedByAnyone(keys))
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.a_transfer_still_uses_these_files_nothing",
                        "A transfer still uses these files; nothing was removed"))
                var removed = 0
                var bytes = 0L
                for ((index, item) in copy.originals.withIndex()) {
                    val path = original.toPath().resolve(item.path)
                    if (!LocalPayloadCopy.copiedFileCurrent(there.toPath(), copiedFiles[index]))
                        return LocalOriginalRemoval.Partial(removed, paths.size, tr("engine.local_torrent_engine.the_destination_changed",
                            "The destination changed"))
                    // Checked again immediately before each removal.
                    if (!LocalPayloadCopy.originalCurrent(original.toPath(), item))
                        return LocalOriginalRemoval.Partial(removed, paths.size, "\"${item.path}\" changed")
                    try { Files.delete(path) } catch (_: Exception) {
                        return LocalOriginalRemoval.Partial(removed, paths.size, tr("engine.local_torrent_engine.could_not_be_removed",
                            "\"{path}\" could not be removed",
                            item.path))
                    }
                    removed++
                    bytes += item.identity.backing.size
                }
                var kept = 0
                val folders = copy.originals.flatMap { item ->
                    val path = item.path
                    generateSequence(path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }) {
                        it.substringBeforeLast('/', "").takeIf { parent -> parent.isNotEmpty() }
                    }.map { it to item }.toList()
                }.toMap()
                for (folder in folders.keys.sortedByDescending { it.count { c -> c == '/' } }) {
                    val path = original.toPath().resolve(folder)
                    if (!LocalPayloadCopy.originalFolderCurrent(original.toPath(), folder, folders.getValue(folder))) {
                        kept++
                        continue
                    }
                    try { Files.delete(path) } catch (_: Exception) { kept++ }
                }
                return LocalOriginalRemoval.Removed(removed, bytes, kept)
            }
        }
    }

    /**
     * Delete exact payload files that one STOPPED job no longer wants (priority 0), such as the
     * volumes of an archive after a separately verified extraction (STORAGE-AND-EXTRACTION,
     * O054). Each item names a native file index and the exact file reviewed at that index.
     * Refused unless the job is still the reviewed registration in the same Place, stopped and
     * not checking, every item is skipped and still the exact single-link file, and no other job
     * claims or backs those paths. Each file is observed again immediately before it is deleted.
     * Folders are never removed.
     */
    internal fun removeSkippedStoppedFiles(
        infoHash: String, reviewToken: String, savePath: String,
        items: Map<Int, LocalExclusiveRename.Identity>,
        full: TorrentIdentity? = null,
        parents: Map<Int, LocalExclusiveRename.Folder>? = null
    ): LocalOriginalRemoval =
        recorded(infoHash, TransferActionKind.DELETE_FILES, LocalOriginalRemoval::recorded) {
            removeSkippedStoppedFilesNow(infoHash, reviewToken, savePath, items, full, parents)
        }

    private fun removeSkippedStoppedFilesNow(
        infoHash: String, reviewToken: String, savePath: String, items: Map<Int, LocalExclusiveRename.Identity>,
        full: TorrentIdentity?, parents: Map<Int, LocalExclusiveRename.Folder>?
    ): LocalOriginalRemoval {
        val key = normal(infoHash)
        if (items.isEmpty()) return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.nothing_was_selected",
            "Nothing was selected"))
        if (parents != null && parents.keys != items.keys ||
            full != null && (full.v2 == null || full.legacyLocator() != key || parents == null))
            return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_reviewed_archive_owner_or_folder_is",
                "The reviewed archive owner or folder is unavailable"))
        val expected = full ?: TorrentIdentity(key, null)
        synchronized(this) {
            synchronized(handles) {
                val handle = handles[key]?.takeIf { started && runCatching { it.isValid }.getOrDefault(false) }
                    ?: return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_transfer_is_no_longer_listed",
                        "The transfer is no longer listed"))
                // O217: share mode sets every priority to skip; those files were not skipped by the person.
                if (shareModeHeld(key, handle))
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.leave_share_mode_first_its_file_choices",
                        "Leave share mode first. Its file choices are temporary"))
                val native = try {
                    readNativeFiles(key, handle, LocalStoppedFilePriorityReview.MAX_FILES)
                } catch (_: Exception) { null } ?: return LocalOriginalRemoval.Refused(tr("common.the_transfers_files_cannot_be_confirmed",
                    "The transfer's files cannot be confirmed"))
                val review = try { stoppedPriorityReview(key, handle, native.files) } catch (_: Exception) { null }
                    ?: return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.stop_the_transfer_to_delete_these_files",
                        "Stop the transfer to delete these files"))
                if (review.registration != reviewToken || review.place != savePath ||
                    checkedPayloadReservations.isRebinding(key) || checkedStartProblems.containsKey(key) ||
                    renameJournal?.present(key) == true)
                    return LocalOriginalRemoval.Refused(tr("common.the_transfer_changed_since_review_nothing_was",
                        "The transfer changed since review; nothing was deleted"))
                // UNCHANGED can bypass the priority writer. A live skip alone is never
                // durable permission to discard backing that cold Start might still want.
                if (!currentMagnetRequest(key, handle) ||
                    !savedStoppedPrioritiesMatch(key, review.copy(verifiedV2Identity = full)) ||
                    readVerifiedInfohashes(key) != LocalVerifiedInfohashes(expected, reviewToken))
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_saved_stopped_file_selection_cannot_be",
                        "The saved stopped file selection cannot be confirmed"))
                val root = File(review.place)
                fun parentCurrent(file: LocalTransferFile) = LocalExclusiveRename.exactFolder(root.toPath(),
                    file.path.substringBeforeLast('/', ""), parents?.get(file.index)) != null
                val chosen = items.keys.sorted().map { index ->
                    val file = native.files.singleOrNull { it.index == index }
                        ?: return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.a_selected_file_is_not_part_of",
                            "A selected file is not part of this transfer"))
                    if (file.wanted || file.priority != 0)
                        return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.only_files_this_transfer_skips_can_be",
                            "Only files this transfer skips can be deleted; nothing was deleted"))
                    file
                }
                val paths = chosen.map { it.path }
                val keys = LocalPayloadCollisionSurvey.ownershipKeys(root, paths)
                    ?: return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.the_transfers_folder_cannot_be_confirmed",
                        "The transfer's folder cannot be confirmed"))
                competingBackingProblem(key, keys)?.let { return LocalOriginalRemoval.Refused(it) }
                if (checkedPayloadReservations.claimedByOthers(key, keys))
                    return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.another_transfer_uses_these_files_nothing_was",
                        "Another transfer uses these files; nothing was deleted"))
                for (file in chosen) {
                    if (!parentCurrent(file) || LocalExclusiveRename.observe(root.toPath().resolve(file.path)) !=
                        LocalExclusiveRename.Observed(items.getValue(file.index), 1))
                        return LocalOriginalRemoval.Refused(tr("engine.local_torrent_engine.changed_since_it_was_checked_nothing_was",
                            "\"{path}\" changed since it was checked; nothing was deleted",
                            file.path))
                }
                var removed = 0
                var bytes = 0L
                for (file in chosen) {
                    val path = root.toPath().resolve(file.path)
                    val identity = items.getValue(file.index)
                    if (!parentCurrent(file) || LocalExclusiveRename.observe(path) != LocalExclusiveRename.Observed(identity, 1))
                        return LocalOriginalRemoval.Partial(removed, chosen.size, "\"${file.path}\" changed")
                    try { Files.delete(path) } catch (_: Exception) {
                        return LocalOriginalRemoval.Partial(removed, chosen.size, tr("engine.local_torrent_engine.could_not_be_deleted",
                            "\"{path}\" could not be deleted",
                            file.path))
                    }
                    if (!parentCurrent(file) || !LocalExclusiveRename.absent(path))
                        return LocalOriginalRemoval.Partial(removed, chosen.size, tr("engine.local_torrent_engine.archive_removal_could_not_be_confirmed",
                            "Archive removal could not be confirmed"))
                    removed++
                    bytes += identity.backing.size
                }
                return LocalOriginalRemoval.Removed(removed, bytes, 0)
            }
        }
    }

    /**
     * Reattach reviewed files of one exact STOPPED registration in place (TRANSFER-FILE-RECOVERY,
     * Local per-file mapping admission). [proposed] maps native file indices to Place-relative
     * paths of files that already exist there; it is merged over any committed reviewed map.
     *
     * No file is moved, renamed, created or deleted: the pinned libtorrent rename_file is a
     * physical rename, so the map is applied by admitting a replacement registration. The commit
     * point is one atomic replacement of the saved snapshot by a copy carrying the exact map and
     * no trusted pieces, written while the old native handle is already fenced from further saves.
     * Interruption before it leaves the old registration; after it, cold restore admits the map.
     * The replacement is admitted through the same path as cold restore, kept stopped, and
     * Start stays refused until a complete stopped check verifies every mapped file.
     */
    internal fun relinkFiles(
        infoHash: String, reviewToken: String, savePath: String, proposed: Map<Int, String>,
        expected: Map<Int, LocalBackingIdentity>,
        drainTimeoutMs: Long = 5_000L, checkTimeoutMs: Long = 120_000L,
        reviewCurrent: () -> Boolean = { true }
    ): LocalFileRelink = replaceLayout(infoHash, reviewToken, savePath, proposed, expected, null, drainTimeoutMs,
        checkTimeoutMs, reviewCurrent)

    /**
     * Rename one complete, verified file of one exact STOPPED registration within its own
     * folder (O103, engine-backed file rename). Only the last path segment changes.
     *
     * The old native handle is drained before the file is touched. A durable app-private
     * journal records the intent; the rename itself never replaces an existing name
     * ([LocalExclusiveRename]). The commit point is the same atomic snapshot replacement as
     * [relinkFiles], carrying the new exact map and no trusted pieces; the same admission
     * path then reconciles the name with the committed snapshot, and a stopped native check
     * re-verifies every byte before Start. Interruption at any step is reconciled on the next
     * admission from the snapshot that is actually durable.
     */
    internal fun renameFile(
        source: LocalRenameSource, newName: String,
        drainTimeoutMs: Long = 5_000L, checkTimeoutMs: Long = 120_000L
    ): LocalFileRelink = renameFiles(listOf(source to newName), drainTimeoutMs, checkTimeoutMs)

    /**
     * [renameFile] for several reviewed files of one registration, such as a video and its
     * subtitles: one durable intent, one snapshot commit and one stopped check. All names change
     * or, when any of them is refused, every file goes back to the name it had.
     */
    internal fun renameFiles(
        names: List<Pair<LocalRenameSource, String>>,
        drainTimeoutMs: Long = 5_000L, checkTimeoutMs: Long = 120_000L
    ): LocalFileRelink {
        val owner = names.firstOrNull()?.first?.owner ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.choose_a_file_to_rename",
            "Choose a file to rename"))
        if (names.size > LocalRenameJournal.MAX_FILES || names.any { it.first.owner != owner } ||
            names.distinctBy { it.first.index }.size != names.size)
            return LocalFileRelink.Refused(tr("engine.local_torrent_engine.choose_up_to_different_files_of_one",
                "Choose up to {maxFILES} different files of one transfer",
                LocalRenameJournal.MAX_FILES))
        val (identity, reviewToken, savePath) = owner
        val infoHash = identity.legacyLocator()
        if (names.any { (_, name) -> name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\') })
            return LocalFileRelink.Refused(tr("engine.local_torrent_engine.enter_a_file_name_without_folders",
                "Enter a file name without folders"))
        fileRenamePlaceProblem(savePath)?.let { return LocalFileRelink.Refused(it) }
        return replaceLayout(infoHash, reviewToken, savePath, emptyMap(), emptyMap(), LocalRenameRequest(names), drainTimeoutMs, checkTimeoutMs)
    }

    /**
     * O103: rename one folder of a stopped transfer in place. Everything in the folder must be a
     * reviewed, complete file of this transfer. It shares [renameFiles]' admission, claims,
     * snapshot commit, interruption handling and stopped check; only the folder's own name changes on disk.
     */
    internal fun renameFolder(
        source: LocalRenameFolderSource, newName: String,
        drainTimeoutMs: Long = 5_000L, checkTimeoutMs: Long = 120_000L
    ): LocalFileRelink {
        val (identity, reviewToken, savePath) = source.owner
        if (newName.isEmpty() || newName == "." || newName == ".." || newName.contains('/') || newName.contains('\\'))
            return LocalFileRelink.Refused(tr("engine.local_torrent_engine.enter_a_folder_name_without_other_folders",
                "Enter a folder name without other folders"))
        if (newName == source.path.substringAfterLast('/')) return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_new_name_is_the_current_name",
            "The new name is the current name"))
        fileRenamePlaceProblem(savePath)?.let { return LocalFileRelink.Refused(it) }
        return replaceLayout(identity.legacyLocator(), reviewToken, savePath, emptyMap(), emptyMap(),
            LocalRenameRequest(source.files.map { it to it.path.substringAfterLast('/') }, source, newName), drainTimeoutMs, checkTimeoutMs)
    }

    /** Why the reviewed folder of [request] cannot take its new name, or null. */
    private fun folderRenameProblem(key: String, root: File, request: LocalRenameRequest, current: List<String>): String? {
        val source = request.folder ?: return null
        val inside = current.filterTo(HashSet()) { it.startsWith("${source.path}/") }
        if (inside != source.files.mapTo(HashSet()) { it.path }) return tr("engine.local_torrent_engine.only_a_folder_whose_files_are_all",
            "Only a folder whose files are all complete can be renamed")
        val target = LocalPayloadCollisionSurvey.aliasKey(request.target)
        if (current.any { path -> LocalPayloadCollisionSurvey.aliasKey(path).let { it == target || it.startsWith("$target/") } })
            return tr("engine.local_torrent_engine.this_transfer_already_has_a_folder_with",
                "This transfer already has a folder with the new name")
        val folder = LocalExclusiveRename.exactFolder(root.toPath(), source.path, source.folder)
        if (folder == null || LocalExclusiveRename.folder(folder.parent) != source.parent)
            return tr("common.the_folder_changed_since_review_nothing_was", "The folder changed since review; nothing was renamed")
        if (!LocalRenameFolderSource.holdsOnly(root.toPath(), source.path, inside)) return LocalRenameFolderSource.STRANGER
        if (!LocalExclusiveRename.absent(root.toPath().resolve(request.target))) return LocalExclusiveRename.FOLDER_EXISTS
        // Another transfer may still expect files here that it has not written yet.
        val real = try { LocalPayloadCollisionSurvey.aliasKey(folder.toRealPath().toString()) } catch (_: Exception) { null }
        for ((otherKey, other) in synchronized(handles) { handles.toList() }) {
            if (otherKey == key) continue
            val claimed = try {
                val files = requireNotNull(other.torrentFile()).files()
                LocalPayloadCollisionSurvey.ownershipKeys(File(other.savePath()), (0 until files.numFiles())
                    .filterNot { files.padFileAt(it) }.map { backingPath(otherKey, files, it) })
            } catch (_: Exception) { null }
            if (real == null || claimed == null) return tr("engine.local_torrent_engine.another_transfers_files_cannot_be_confirmed",
                "Another transfer's files cannot be confirmed")
            if (claimed.any { it.startsWith("$real/") }) return tr("engine.local_torrent_engine.another_transfer_uses_this_folder",
                "Another transfer uses this folder")
        }
        return null
    }

    /** Translate only a confirmed layout back to metainfo order for a subsequent file check.
     * Returned paths identify digest windows only. Open files using the effective roster. */
    @Synchronized
    internal fun declaredRelinkRoster(owner: LocalFolderOwner, roster: List<LocalTransferFile>): List<LocalTransferFile>? {
        val key = owner.identity.legacyLocator()
        val handle = handles[key] ?: return null
        if (!owner.confirmsFileReadback(fileRegistration(key, handle), checkedPayloadReservations.isRebinding(key)) ||
            layouts.isUnsettled(key) || layouts.isUnresolved(key) ||
            renameJournal?.present(key) == true) return null
        val record = layouts[key]
        if (record != null && (!record.verified || record.prior != null || !mappedFilesIntact(File(owner.place), record)))
            return null
        val files = handle.torrentFile()?.files() ?: return null
        val indices = (0 until files.numFiles()).filterNot { files.padFileAt(it) }
        if (indices.size != roster.size) return null
        return roster.mapIndexed { position, row ->
            val index = indices[position]
            if (row.registration != owner || row.index != index || row.sizeBytes != files.fileSize(index) ||
                row.path != backingPath(key, files, index)) return null
            row.copy(path = files.filePath(index))
        }
    }

    /** The torrent's own file name wherever it differs, for a file in any folder. The ordinary rename dispatch still
     * requires a new source observation, an absent destination and a stopped check. */
    @Synchronized
    internal fun originalNamesForRename(owner: LocalFolderOwner): Map<Int, String> {
        val key = owner.identity.legacyLocator()
        val layout = layouts[key]?.takeIf { it.verified && it.prior == null } ?: return emptyMap()
        val proof = readVerifiedInfohashes(key) ?: return emptyMap()
        if (owner.identity != proof.identity || owner.token != proof.nativeRegistration) return emptyMap()
        val handle = handles[key]?.takeIf { it.isValid && it.savePath() == owner.place } ?: return emptyMap()
        val files = handle.torrentFile()?.files() ?: return emptyMap()
        return buildMap {
            for ((index, current) in layout.map) {
                if (index !in 0 until files.numFiles() || files.padFileAt(index)) continue
                val declared = files.filePath(index).substringAfterLast('/')
                if (current.substringAfterLast('/') != declared) put(index, declared)
            }
        }
    }

    /** A rename must stay within an approved private root, through real directory components. */
    internal fun fileRenamePlaceProblem(savePath: String): String? {
        val confined = runCatching {
            val path = File(savePath).toPath()
            path.isAbsolute && path == path.normalize() && config.fileRenameRoots().any { root ->
                val anchor = root.toPath()
                path.startsWith(anchor) && LocalExclusiveRename.exactFolder(
                    anchor, anchor.relativize(path).joinToString("/")
                ) == path
            }
        }.getOrDefault(false)
        return if (confined) null else tr("engine.local_torrent_engine.renaming_files_requires_a_private_chunks_download",
            "Renaming files requires a private Chunks download folder on this device")
    }

    private fun replaceLayout(
        infoHash: String, reviewToken: String, savePath: String, requested: Map<Int, String>,
        expected: Map<Int, LocalBackingIdentity>, rename: LocalRenameRequest?, drainTimeoutMs: Long, checkTimeoutMs: Long,
        reviewCurrent: () -> Boolean = { true }
    ): LocalFileRelink =
        recorded(infoHash, if (rename == null) TransferActionKind.LOCATION else TransferActionKind.RENAME_FILE, LocalFileRelink::recorded) {
            replaceLayoutNow(infoHash, reviewToken, savePath, requested, expected, rename, drainTimeoutMs, checkTimeoutMs, reviewCurrent)
        }

    private fun replaceLayoutNow(
        infoHash: String, reviewToken: String, savePath: String, requested: Map<Int, String>,
        expected: Map<Int, LocalBackingIdentity>, rename: LocalRenameRequest?, drainTimeoutMs: Long,
        checkTimeoutMs: Long, reviewCurrent: () -> Boolean
    ): LocalFileRelink {
        require(drainTimeoutMs in 0L..30_000L && checkTimeoutMs in 0L..MAX_CHECK_MS)
        val key = normal(infoHash)
        if (config.stateDirectory == null) return LocalFileRelink.Refused(tr("engine.local_torrent_engine.reattachment_needs_saved_engine_state",
            "Reattachment needs saved engine state"))
        if (rename == null && (requested.isEmpty() || expected.keys != requested.keys))
            return LocalFileRelink.Refused(tr("engine.local_torrent_engine.each_reattached_file_needs_the_identity_it",
                "Each reattached file needs the identity it was checked with"))
        // Refresh the committed snapshot of the exact handle before composing its replacement.
        val reviewed = synchronized(handles) { handles[key] } ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_transfer_is_no_longer_listed",
            "The transfer is no longer listed"))
        if (!saveResumeDataFor(key, 3_000L, expectedHandle = reviewed))
            return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_transfers_current_state_could_not_be",
                "The transfer's current state could not be saved first; nothing changed"))
        val committed = synchronized(this) relink@{
            val store = resumeEvents ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.saved_engine_state_is_unavailable",
                "Saved engine state is unavailable"))
            val handle = synchronized(handles) { handles[key] }?.takeIf { started && it == reviewed && it.isValid }
                ?: return LocalFileRelink.Refused(tr("common.the_transfer_changed_since_review", "The transfer changed since review"))
            val current = snapshot(key, handle) ?: return LocalFileRelink.Refused(tr("common.the_transfer_changed_since_review",
                "The transfer changed since review"))
            if (current.nativeReviewToken != reviewToken || current.savePath != savePath)
                return LocalFileRelink.Refused(tr("common.the_transfer_changed_since_review", "The transfer changed since review"))
            if (shareModeHeld(key, handle))
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.finish_leaving_share_mode_before_changing_the",
                    "Finish leaving Share mode before changing the file layout"))
            val stoppedWithMetadata = handle.withBasicNativeStatus { state ->
                state.runFlags().let { it.stopped && !it.stopWhenReady } && state.hasMetadata() &&
                    state.state() != TorrentStatus.State.CHECKING_FILES &&
                    state.state() != TorrentStatus.State.CHECKING_RESUME_DATA
            }
            if (!stoppedWithMetadata || awaitingMetadata.contains(key) || startWhenMetadataArrives.contains(key) ||
                pendingNativeDeletions.containsKey(key) || layouts.isUnsettled(key) ||
                checkedPayloadReservations.isRebinding(key) || stoppedVerificationRequests.contains(key))
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.stop_the_transfer_and_let_any_check",
                    "Stop the transfer and let any check finish first"))
            // A never-started checked Add still owns its first check of the declared names.
            if (checkedFirstStarts.containsKey(key))
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.start_this_transfer_and_let_it_check",
                    "Start this transfer and let it check its files once before reattaching a file"))
            val info = handle.torrentFile()?.takeIf { it.isValid } ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.torrent_metadata_is_unavailable",
                "Torrent metadata is unavailable"))
            val declared = try { declaredFiles(info.files()) } catch (_: Exception) {
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.torrent_file_layout_is_unsupported",
                    "Torrent file layout is unsupported"))
            }
            val prior = layouts[key]
            if (renameJournal?.present(key) == true) return LocalFileRelink.Refused(UNRESOLVED_RENAME)
            if (prior?.verified == false || prior?.prior != null || layouts.isUnresolved(key))
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.finish_checking_or_restore_the_previous_reattachment",
                    "Finish checking or restore the previous reattachment first"))
            val root = File(handle.savePath())
            // A rename moves only complete, verified files, each within its own folder.
            val proof = readVerifiedInfohashes(key)?.takeIf { it.nativeRegistration == reviewToken }
                ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_full_transfer_identity_could_not_be",
                    "The full transfer identity could not be confirmed"))
            if (rename != null && prior != null && !mappedFilesIntact(root, prior))
                return LocalFileRelink.Refused(layouts.filesChanged)
            val progress = if (rename == null) null else try { handle.fileProgress(TorrentHandle.PIECE_GRANULARITY) }
                catch (_: Exception) { null }
            rename?.let { folderRenameProblem(key, root, it, layoutPaths(declared, prior?.map.orEmpty())) }
                ?.let { return LocalFileRelink.Refused(it) }
            val moves = rename?.files?.map { (source, name) ->
                val index = source.index
                if (proof.identity != source.owner.identity)
                    return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_torrent_identity_changed_since_review",
                        "The torrent identity changed since review"))
                val entry = declared.getOrNull(index)?.takeUnless { it.padding || it.symlink }
                    ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.that_file_cannot_be_renamed",
                        "That file cannot be renamed"))
                if (progress?.getOrNull(index) != entry.size || checkedStartProblems.containsKey(key))
                    return LocalFileRelink.Refused(tr("engine.local_torrent_engine.only_a_complete_verified_file_can_be",
                        "Only a complete, verified file can be renamed"))
                val from = prior?.map?.get(index) ?: entry.path
                val to = rename.renamed(from, name)
                if (to == from) return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_new_name_is_the_current_name",
                    "The new name is the current name"))
                // The exact folder, reached through real directories only, and its identity.
                val dir = from.substringBeforeLast('/', "")
                val parent = LocalExclusiveRename.exactFolder(root.toPath(), dir)
                    ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_files_folder_cannot_be_confirmed_nothing",
                        "The file's folder cannot be confirmed; nothing was renamed"))
                val folder = LocalExclusiveRename.folder(parent)
                    ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_files_folder_cannot_be_confirmed_nothing",
                        "The file's folder cannot be confirmed; nothing was renamed"))
                val observed = LocalExclusiveRename.observe(parent.resolve(from.substringAfterLast('/')))
                    ?.takeIf { it.links == 1 && it.identity.backing.size == entry.size }
                    ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_file_is_unavailable_or_has_shared",
                        "The file is unavailable or has shared backing"))
                if (source.path != from || source.folder != folder || source.observed != observed ||
                    source.changed != LocalRenameSource.changeTime(parent.resolve(from.substringAfterLast('/'))))
                    return LocalFileRelink.Refused(tr("common.the_file_changed_since_review_nothing_was",
                        "The file changed since review; nothing was renamed"))
                if (rename.folder == null && !LocalExclusiveRename.absent(parent.resolve(name)))
                    return LocalFileRelink.Refused(tr("common.a_file_with_the_new_name_already",
                        "A file with the new name already exists; nothing was renamed"))
                LocalRenameMove(LocalRenameJournal.Entry(index, from, to, observed.identity, folder, proof.identity),
                    observed, source.changed)
            }
            val proposed = moves?.associate { it.entry.index to it.entry.to } ?: requested
            // Keep a reviewed return in the same identity-bound layout and piece
            // check, even when this was the last non-default name.
            val returned = prior?.returned.orEmpty().toMutableSet()
            for ((index, path) in proposed) {
                if (declared.getOrNull(index)?.path == path) {
                    if (index !in prior?.map.orEmpty() || prior?.map?.get(index) == path)
                        return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_selected_file_already_has_its_declared",
                            "The selected file already has its declared name"))
                    returned.add(index)
                } else returned.remove(index)
            }
            val merged = prior?.map.orEmpty() + proposed
            LocalRetainedFileMap.problem(merged, declared, returned)?.let { return LocalFileRelink.Refused(it) }
            val oldPaths = layoutPaths(declared, prior?.map.orEmpty())
            val newPaths = layoutPaths(declared, merged)
            // A reattachment surveys the new layout; a rename surveys the current one it starts from.
            val roster = try {
                val surveyed = if (moves == null) merged else prior?.map.orEmpty()
                LocalEffectivePayloadRoster.surveyed(root, declared, surveyed, surveyed)
            } catch (failure: IllegalArgumentException) {
                return LocalFileRelink.Refused(failure.message ?: tr("engine.local_torrent_engine.the_selected_files_cannot_be_reattached",
                    "The selected files cannot be reattached"))
            }
            unreadableExistingPayload(root, roster.survey)?.let { return LocalFileRelink.Refused(it) }
            // The exact files that were checked, not whatever now holds their names. A rename
            // carries its own source identity into LocalExclusiveRename instead.
            fun replacedSinceCheck() = moves == null && try {
                proposed.any { (index, path) ->
                    LocalBackingIdentity.of(root.toPath().resolve(path)) != expected[index]
                } || prior?.identities?.any { (index, identity) ->
                    index !in proposed && LocalBackingIdentity.of(root.toPath().resolve(prior.map.getValue(index))) != identity
                } == true || !reviewCurrent()
            } catch (_: Exception) { true }
            if (replacedSinceCheck())
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_file_or_folder_changed_or_the",
                    "The file or folder changed, or the review was cancelled. Nothing was reattached."))
            val selected = LocalPayloadCollisionSurvey.ownershipKeys(root, newPaths)
                ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_reattached_backing_paths_cannot_be_confirmed",
                    "The reattached backing paths cannot be confirmed"))
            competingBackingProblem(key, selected)?.let { return LocalFileRelink.Refused(it) }
            // Every mapped file is bound to its reviewed identity: the selected ones to the
            // descriptor that was checked, unchanged mappings to their durable identities.
            val identities = merged.mapValues { (index, path) ->
                val held = moves?.firstOrNull { it.entry.index == index }?.entry?.from ?: path
                expected[index] ?: prior?.identities?.get(index)?.takeIf { index !in proposed }
                    ?: LocalBackingIdentity.of(root.toPath().resolve(held))
                    ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.a_reattached_file_cannot_be_identified",
                        "A reattached file cannot be identified"))
            }
            // Compose the replacement from the snapshot just committed for this exact handle.
            val base = store.current(key) ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_saved_transfer_state_is_unavailable",
                "The saved transfer state is unavailable"))
            if (base.size > LocalRetainedFileMap.MAX_PRIOR_BYTES)
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_saved_transfer_state_is_too_large",
                    "The saved transfer state is too large to keep for recovery"))
            val replacement = try {
                requireNotNull(readNativeResume(base) { raw ->
                    val params = AddTorrentParams(raw)
                    require(params.torrentInfo?.takeIf { it.isValid }?.let(LocalResumeIdentity::read) == proof.identity)
                    require(File(params.savePath).absolutePath == root.absolutePath)
                    val stored = retainedLayout(LocalRetainedFileMap.Fields(base), params).getOrThrow()
                    require(stored?.map == prior?.map)
                    raw.replaceRenamedFiles(merged - returned)
                    // The old layout's verified pieces are not evidence for the new one.
                    val noPieces = org.libtorrent4j.swig.bitfield()
                    try {
                        raw.set_have_pieces(noPieces)
                        raw.set_verified_pieces(noPieces)
                    } finally { noPieces.delete() }
                    val noBlocks = org.libtorrent4j.swig.int_bitfield_map()
                    try { raw.set_unfinished_pieces(noBlocks) } finally { noBlocks.delete() }
                    params.setFlags(params.flags.and_(org.libtorrent4j.TorrentFlags.SEED_MODE.inv()))
                    val native = requireNotNull(persistableResume(params))
                    // Pending until identity and a complete stopped check confirm it; the snapshot it
                    // replaces travels with it for an explicit recovery.
                    val selection = deferredStartNotices[key]?.takeIf { it.selection }
                    requireNotNull(LocalRetainedFileMap.amend(native,
                        LocalRetainedFileMap.Record(merged, verified = false, identities = identities, prior = base, returned = returned),
                        selectionNeedsReview = selection != null, requestedSelection = selection?.requested))
                })
            } catch (_: Exception) {
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_saved_transfer_state_cannot_carry_the",
                    "The saved transfer state cannot carry the reviewed files; nothing changed"))
            }
            if (!checkedPayloadReservations.hasReservation(key)) {
                val held = checkedPayloadReservations.reserve(key, root, oldPaths, allowExistingOwner = true)
                if (held is LocalCheckedPayloadReservations.Result.Refused) return LocalFileRelink.Refused(held.problem)
            }
            // Both layouts stay claimed until the new one is confirmed (promoteCheckedMap) or
            // the prior one is explicitly restored (restorePriorLayout).
            val pendingClaim = (oldPaths + newPaths).distinct()
            when (val target = checkedPayloadReservations.reserveRebindTarget(key, root, pendingClaim)) {
                LocalCheckedPayloadReservations.Result.Reserved -> Unit
                is LocalCheckedPayloadReservations.Result.Refused -> return LocalFileRelink.Refused(target.problem)
            }
            // Fence the old handle from any further snapshot, then commit.
            synchronized(handles) {
                pendingSaves.cancel(key, handle)
                pendingFlushes.cancel(key, handle)
                handles.remove(key)
                forgetSsl(key)
            }
            if (moves != null) {
                val (renamed, outcome) = renameAndCommit(
                    store, key, handle, base, replacement, moves, rename, root, prior, pendingClaim, merged, drainTimeoutMs)
                return@relink renamed ?: return requireNotNull(outcome)
            }
            // Repeat the identity check at the commit boundary, with the old handle fenced.
            if (replacedSinceCheck()) {
                synchronized(handles) { handles[key] = handle }
                checkedPayloadReservations.abandonRebind(key)
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_file_or_folder_changed_or_the",
                    "The file or folder changed, or the review was cancelled. Nothing was reattached."))
            }
            try {
                store.save(key, replacement)
                relinkCommitFault?.invoke(key)
            } catch (_: Exception) {
                // An exception does not prove the replacement was not committed. Keep the old
                // handle listed but fenced from every snapshot, and keep both claims: the
                // unconfirmed rebind target refuses Start, Recheck and competing claims until a
                // restart reopens the durable record and admits whichever layout it holds.
                layouts.saveFailed(key)
                synchronized(handles) { handles[key] = handle }
                return LocalFileRelink.Uncertain(layouts.savingUnconfirmed)
            }
            registrations.retireHandle(key)
            // Keep the engine monitor: no Add, Start or Remove may observe the gap.
            if (!removeAndAwaitNativeRetirement(key, handle, drainTimeoutMs))
                return LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_reattachment_is_saved_restart_the_apps",
                    "The reattachment is saved; restart the app's engine to finish it"))
            // The owner's claim becomes both layouts; neither is released here.
            if (!checkedPayloadReservations.confirmRebind(key, root, pendingClaim))
                return LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_reattachment_is_saved_restart_the_apps",
                    "The reattachment is saved; restart the app's engine to finish it"))
            admitStoredRecord(store, key, replacement)?.let {
                return LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_reattachment_is_saved_but_was_not",
                    "The reattachment is saved but was not admitted: {value}",
                    it))
            }
            val admitted = synchronized(handles) { handles[key] }
            if (admitted != null && layouts.isUnresolved(key)) return LocalFileRelink.Uncertain(layouts.filesChanged)
            if (admitted == null || layouts[key]?.map != merged || !layouts.awaitsCheck(key))
                return LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_reattached_layout_could_not_be_read",
                    "The reattached layout could not be read back"))
            admitted
        }
        // Independent native verification of the mapped bytes, without Start.
        val check = recheckStopped(key, checkTimeoutMs)
        val record = layouts[key]
        return LocalFileRelink.Relinked(check.status, check.outcome, verified = record?.verified == true && record.prior == null && !layouts.isUnresolved(key) &&
            synchronized(handles) { handles[key] } == committed)
    }

    /** Whether [infoHash] holds a pending reattachment, and whether its backing is unresolved. */
    internal fun pendingReattachment(infoHash: String): LocalPendingReattachment? {
        val key = normal(infoHash)
        val record = layouts[key]?.takeIf { it.prior != null || layouts.isUnresolved(key) } ?: return null
        return LocalPendingReattachment(unresolved = layouts.isUnresolved(key), files = record.map.size, canRestore = record.prior != null)
    }

    /**
     * Explicit recovery of a pending reattachment of one exact STOPPED registration: the snapshot
     * it replaced, retained in its record, becomes the committed snapshot again and is admitted
     * through the shared routine. No file is moved, renamed, created or deleted. Both layouts stay
     * claimed until the prior one is admitted; a commit that throws is indeterminate, as in
     * [relinkFiles]. The restored layout keeps whatever verification its own snapshot carried.
     */
    internal fun restorePriorLayout(infoHash: String, reviewToken: String, drainTimeoutMs: Long = 5_000L): LocalFileRelink {
        require(drainTimeoutMs in 0L..30_000L)
        val key = normal(infoHash)
        return synchronized(this) restore@{
            val store = resumeEvents ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.saved_engine_state_is_unavailable",
                "Saved engine state is unavailable"))
            val handle = synchronized(handles) { handles[key] }?.takeIf { started && it.isValid }
                ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_transfer_is_no_longer_listed",
                    "The transfer is no longer listed"))
            val current = snapshot(key, handle) ?: return LocalFileRelink.Refused(tr("common.the_transfer_changed_since_review",
                "The transfer changed since review"))
            if (current.nativeReviewToken != reviewToken) return LocalFileRelink.Refused(tr("common.the_transfer_changed_since_review",
                "The transfer changed since review"))
            if (!current.stopped || layouts.isUnsettled(key) || checkedPayloadReservations.isRebinding(key) ||
                stoppedVerificationRequests.contains(key))
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.stop_the_transfer_and_let_any_check",
                    "Stop the transfer and let any check finish first"))
            val record = layouts[key]?.takeIf { it.prior != null }
                ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.this_transfer_has_no_pending_reattachment",
                    "This transfer has no pending reattachment"))
            val prior = requireNotNull(record.prior)
            val root = File(handle.savePath())
            // The nested prior snapshot is independent input. Validate it before
            // fencing the current handle or committing any replacement bytes.
            val proof = readVerifiedInfohashes(key)?.takeIf { it.nativeRegistration == reviewToken }
                ?: return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_transfer_identity_changed_since_review",
                    "The transfer identity changed since review"))
            val matches = try {
                readNativeResume(prior) { raw ->
                    val params = AddTorrentParams(raw)
                    params.torrentInfo?.takeIf { it.isValid }?.let(LocalResumeIdentity::read) == proof.identity &&
                        File(params.savePath).absolutePath == root.absolutePath && retainedLayout(LocalRetainedFileMap.Fields(prior), params).isSuccess
                } == true
            } catch (_: Exception) { false }
            if (!matches) return LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_previous_layout_does_not_match_this",
                "The previous layout does not match this transfer and Place"))
            val declared = try { declaredFiles(handle.torrentFile()!!.files()) } catch (_: Exception) {
                return LocalFileRelink.Refused(tr("engine.local_torrent_engine.torrent_file_layout_is_unsupported",
                    "Torrent file layout is unsupported"))
            }
            val priorPaths = layoutPaths(declared, priorLayout(record).orEmpty())
            synchronized(handles) {
                pendingSaves.cancel(key, handle)
                pendingFlushes.cancel(key, handle)
                handles.remove(key)
                forgetSsl(key)
            }
            try {
                store.save(key, prior)
                relinkCommitFault?.invoke(key)
            } catch (_: Exception) {
                layouts.saveFailed(key)
                synchronized(handles) { handles[key] = handle }
                return LocalFileRelink.Uncertain(layouts.savingUnconfirmed)
            }
            registrations.retireHandle(key)
            layouts.forgetUnresolved(key)
            val restart = tr("engine.local_torrent_engine.the_previous_layout_is_saved_restart_the",
                "The previous layout is saved; restart the app's engine to finish restoring it")
            if (!removeAndAwaitNativeRetirement(key, handle, drainTimeoutMs)) return LocalFileRelink.Uncertain(restart)
            // Release the abandoned layout's claim only now, keeping the prior one.
            if (!checkedPayloadReservations.narrowTo(key, root, priorPaths)) return LocalFileRelink.Uncertain(restart)
            admitStoredRecord(store, key, prior)?.let {
                return LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_previous_layout_is_saved_but_was",
                    "The previous layout is saved but was not admitted: {value}",
                    it))
            }
            val admitted = synchronized(handles) { handles[key] } ?: return LocalFileRelink.Uncertain(restart)
            LocalFileRelink.Relinked(snapshot(key, admitted), LocalCommandOutcome.VERIFIED,
                verified = layouts[key]?.verified != false)
        }
    }

    /**
     * The physical half of [renameFiles], under the engine monitor with [handle] already fenced
     * from further snapshots. Returns the admitted replacement handle, or the outcome to report.
     * Every step after the journal is durable is reconciled by [admitStoredRecord].
     */
    private fun renameAndCommit(
        store: LocalResumeStore, key: String, handle: TorrentHandle, base: ByteArray, replacement: ByteArray,
        moves: List<LocalRenameMove>, request: LocalRenameRequest, root: File,
        prior: LocalRetainedFileMap.Record?, claimedPaths: List<String>, merged: Map<Int, String>, drainTimeoutMs: Long
    ): Pair<TorrentHandle?, LocalFileRelink?> {
        val journal = requireNotNull(renameJournal)
        val restart = tr("engine.local_torrent_engine.the_rename_did_not_finish_restart_the",
            "The rename did not finish; restart the app's engine to reconcile the file name")
        val folder = request.folder
        if (!(if (folder == null) journal.write(key, moves.map { it.entry })
                else journal.writeFolder(key, LocalRenameJournal.FolderEntry(folder.path, request.target, folder.folder, folder.parent, folder.owner.identity)))) {
            synchronized(handles) { handles[key] = handle }
            checkedPayloadReservations.abandonRebind(key)
            return null to LocalFileRelink.Refused(tr("engine.local_torrent_engine.the_rename_could_not_be_recorded_first",
                "The rename could not be recorded first; nothing was renamed"))
        }
        registrations.retireHandle(key)
        // No native handle may hold or write the file while its name changes.
        if (!removeAndAwaitNativeRetirement(key, handle, drainTimeoutMs)) return null to LocalFileRelink.Uncertain(restart)
        // Native drain can outlive the initial survey. Recheck the entire old map,
        // including every source, before the first filesystem mutation.
        val intact = fileRenamePlaceProblem(root.path) == null && (prior == null || mappedFilesIntact(root, prior))
        var physical: LocalExclusiveRename.Result = LocalExclusiveRename.Result.Renamed
        if (folder != null) physical = if (!intact || moves.any { !unchanged(root, it) })
                LocalExclusiveRename.Result.Refused(tr("common.the_folder_changed_since_review_nothing_was",
                    "The folder changed since review; nothing was renamed"))
            else renameReviewedFolder(root, folder, request.target)
        else for (move in moves) {
            val entry = move.entry
            renameStepFault?.invoke(entry.index)
            val parent = if (!intact) null
                else LocalExclusiveRename.exactFolder(root.toPath(), entry.from.substringBeforeLast('/', ""), entry.folder)
            physical = if (parent == null) LocalExclusiveRename.Result.Refused(tr("common.the_files_folder_changed_since_review_nothing",
                "The file's folder changed since review; nothing was renamed"))
                else LocalExclusiveRename.rename(parent, entry.folder, entry.from.substringAfterLast('/'),
                    entry.to.substringAfterLast('/'), move.observed.identity, expectedChange = move.changed)
            // The saved snapshot still holds the old names, so admitting it below puts back any file already renamed.
            if (physical != LocalExclusiveRename.Result.Renamed) break
        }
        when (val stopped = physical) {
            LocalExclusiveRename.Result.Renamed -> Unit
            is LocalExclusiveRename.Result.Refused -> {
                checkedPayloadReservations.abandonRebind(key)
                val reopened = admitStoredRecord(store, key, base)
                return null to if (reopened == null && !journal.present(key)) LocalFileRelink.Refused(stopped.reason)
                    else LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_transfer_needs_review",
                        "{reason}. The transfer needs review: {reopened}",
                        stopped.reason, reopened ?: UNRESOLVED_RENAME))
            }
            is LocalExclusiveRename.Result.Uncertain -> {
                checkedPayloadReservations.abandonRebind(key)
                admitStoredRecord(store, key, base)
                return null to LocalFileRelink.Uncertain(stopped.reason)
            }
        }
        // Commit point: the snapshot that names the new file.
        try { store.save(key, replacement) } catch (_: Exception) { return null to LocalFileRelink.Uncertain(restart) }
        if (!checkedPayloadReservations.confirmRebind(key, root, claimedPaths)) return null to LocalFileRelink.Uncertain(restart)
        admitStoredRecord(store, key, replacement)?.let {
            return null to LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_rename_is_saved_but_was_not",
                "The rename is saved but was not admitted: {value}",
                it))
        }
        val admitted = synchronized(handles) { handles[key] }
        if (admitted == null || journal.present(key) || layouts[key]?.map != merged ||
            !layouts.awaitsCheck(key))
            return null to LocalFileRelink.Uncertain(tr("engine.local_torrent_engine.the_renamed_layout_could_not_be_read",
                "The renamed layout could not be read back"))
        return admitted to null
    }

    private fun unchanged(root: File, move: LocalRenameMove): Boolean {
        val file = root.toPath().resolve(move.entry.from)
        return LocalExclusiveRename.observe(file) == move.observed && LocalRenameSource.changeTime(file) == move.changed
    }

    private fun renameReviewedFolder(root: File, folder: LocalRenameFolderSource, target: String): LocalExclusiveRename.Result {
        renameStepFault?.invoke(-1)
        val parent = LocalExclusiveRename.exactFolder(root.toPath(), folder.path.substringBeforeLast('/', ""), folder.parent)
        if (parent == null || !LocalRenameFolderSource.holdsOnly(root.toPath(), folder.path, folder.files.mapTo(HashSet()) { it.path }))
            return LocalExclusiveRename.Result.Refused(tr("common.the_folder_changed_since_review_nothing_was",
                "The folder changed since review; nothing was renamed"))
        return LocalExclusiveRename.renameFolder(parent, folder.parent, folder.path.substringAfterLast('/'),
            target.substringAfterLast('/'), folder.folder)
    }

    /** [settleRename] for a folder: the saved snapshot's paths say which of the two names is right. */
    private fun settleFolderRename(entry: LocalRenameJournal.FolderEntry, params: AddTorrentParams,
                                   record: LocalRetainedFileMap.Record?, root: java.nio.file.Path): Boolean {
        val paths = try { layoutPaths(declaredFiles(requireNotNull(params.torrentInfo).files()), record?.map.orEmpty()) }
            catch (_: Exception) { return false }
        val before = paths.any { it.startsWith("${entry.from}/") }
        val after = paths.any { it.startsWith("${entry.to}/") }
        val above = entry.from.substringBeforeLast('/', "")
        if (before == after || LocalPayloadCollisionSurvey.relativePathProblem(entry.from) != null ||
            LocalPayloadCollisionSurvey.relativePathProblem(entry.to) != null ||
            above != entry.to.substringBeforeLast('/', "")) return false
        val (desired, other) = if (after) entry.to to entry.from else entry.from to entry.to
        val parent = LocalExclusiveRename.exactFolder(root, above, entry.parent) ?: return false
        return LocalExclusiveRename.settleFolder(parent, entry.parent, desired.substringAfterLast('/'),
            other.substringAfterLast('/'), entry.folder)
    }

    /**
     * Bring an interrupted rename of [key] into agreement with the snapshot being admitted:
     * the snapshot's effective path for each journaled file is correct, and each journaled file
     * (exact identity, exact folder) is left there alone by [LocalExclusiveRename.settle]. Null
     * when no rename is pending or it was reconciled; otherwise nothing changes and the journal
     * is kept.
     */
    private fun reconcileRename(key: String, params: AddTorrentParams, record: LocalRetainedFileMap.Record?,
                                expected: TorrentIdentity): String? {
        val journal = renameJournal ?: return null
        if (!journal.present(key)) return null
        val intent = journal.read(key) ?: return UNRESOLVED_RENAME
        // Legacy journals have only a SHA-1 locator. Never infer a v2 digest from it.
        val owner = intent.owner
        if (owner == null && expected.v2 != null || owner != null && owner != expected) return UNRESOLVED_RENAME
        if (expected.v2 != null && resumeEvents?.boundIdentity(key) != expected) return UNRESOLVED_RENAME
        val root = try { File(params.savePath).toPath() } catch (_: Exception) { null }
            ?.takeIf { it.isAbsolute } ?: return UNRESOLVED_RENAME
        if (fileRenamePlaceProblem(root.toString()) != null) return UNRESOLVED_RENAME
        // Every file is settled even when one cannot be; the intent stays until all of them are.
        val settled = when (intent) {
            is LocalRenameJournal.FolderEntry -> settleFolderRename(intent, params, record, root)
            is LocalRenameJournal.FileEntries -> {
                var allSettled = true
                for (entry in intent.entries) {
                    if (!settleRename(entry, params, record, root)) allSettled = false
                }
                allSettled
            }
        }
        return if (settled && journal.delete(key)) null else UNRESOLVED_RENAME
    }

    private fun settleRename(entry: LocalRenameJournal.Entry, params: AddTorrentParams,
                             record: LocalRetainedFileMap.Record?, root: java.nio.file.Path): Boolean {
        val declared = try {
            params.torrentInfo?.takeIf { it.isValid }?.files()?.takeIf { entry.index < it.numFiles() }?.filePath(entry.index)
        } catch (_: Exception) { null } ?: return false
        if (LocalPayloadCollisionSurvey.relativePathProblem(entry.from) != null ||
            LocalPayloadCollisionSurvey.relativePathProblem(entry.to) != null ||
            entry.from.substringBeforeLast('/', "") != entry.to.substringBeforeLast('/', ""))
            return false
        val desired = record?.map?.get(entry.index) ?: declared
        val other = when (desired) {
            entry.to -> entry.from
            entry.from -> entry.to
            else -> return false
        }
        // The exact journaled folder, reached through real directories only. A changed or
        // symbolic-link ancestor leaves both names and the journal untouched.
        val parent = LocalExclusiveRename.exactFolder(root, entry.from.substringBeforeLast('/', ""), entry.folder)
            ?: return false
        // Only the journaled file itself (device, inode, length, modification time) is ever
        // moved; a different file at either name is never touched.
        return LocalExclusiveRename.settle(parent, desired.substringAfterLast('/'), other.substringAfterLast('/'),
            entry.identity)
    }

    /**
     * Explicit "Recheck" of a STOPPED job with metadata, using libtorrent's own
     * mechanism: force_recheck, then stop_when_ready, then resume. libtorrent
     * reads every piece and pauses itself inside the same network-thread state
     * transition that leaves checking, before any peer download or upload.
     * Read-only for payload bytes; the job ends stopped again.
     *
     * VERIFIED means the check ran and the job is stopped again, with
     * [LocalCommandResult.status] carrying the re-measured progress. UNCERTAIN
     * means it is still checking (or could not be observed) within the timeout;
     * the person can keep watching or Stop it. Never retried automatically.
     */
    fun recheckStopped(infoHash: String, timeoutMs: Long = 60_000): LocalCommandResult =
        recheckStopped(infoHash, timeoutMs, null)

    /** How long to wait for a check of this many bytes, allowing for storage as slow as 5 MB/s. */
    internal fun checkTime(bytes: Long, base: Long = 60_000L) = minOf(base + bytes / 5_000L, MAX_CHECK_MS)

    internal fun recheckRegistration(reviewed: LocalTransferStatus, timeoutMs: Long = 60_000): LocalCommandResult =
        recheckStopped(reviewed.infoHash, timeoutMs, reviewed)

    private fun mappedFilesIntact(root: File, record: LocalRetainedFileMap.Record): Boolean =
        runCatching {
            record.identities.all { (index, id) ->
                val path = record.map.getValue(index)
                val folder = LocalExclusiveRename.exactFolder(root.toPath(), path.substringBeforeLast('/', ""))
                    ?: return@all false
                val file = LocalExclusiveRename.observe(folder.resolve(path.substringAfterLast('/')))
                file?.links == 1 && file.identity.backing == id
            }
        }.getOrDefault(false)

    /** The command lock is held. A previous snapshot can be restored separately while pending.
     * After confirmation, only the exact same mapped files can return through a fresh check. */
    private fun reviewedBackingForCheck(key: String, handle: TorrentHandle, recover: Boolean): Boolean {
        val record = layouts[key] ?: return !layouts.isUnresolved(key)
        val root = File(handle.savePath())
        val intact = mappedFilesIntact(root, record)
        if (!intact) {
            layouts.unresolve(key)
            return false
        }
        if (!layouts.isUnresolved(key)) return true
        if (!recover || !record.verified || record.prior != null || !layouts.waitsForFiles(key) ||
            renameJournal?.present(key) == true || shareModeHeld(key, handle)) return false
        val files = handle.torrentFile()?.files() ?: return false
        val paths = layoutPaths(declaredFiles(files), record.map)
        if (!checkedPayloadReservations.matchesRebindSource(key, root, paths)) return false
        val claim = LocalPayloadCollisionSurvey.ownership(root, paths, requireSingleLinks = true)
            as? LocalPayloadCollisionSurvey.Ownership.Known ?: return false
        return !checkedPayloadReservations.claimedByOthers(key, claim.keys) && competingBackingProblem(key, claim.keys) == null
    }

    private fun finishReturnedBacking(key: String, handle: TorrentHandle, row: LocalTransferStatus): Boolean {
        fun complete() = synchronized(this) {
            val record = layouts[key] ?: return@synchronized false
            if (handles[key] !== handle || !registrationCurrent(row, requireStopped = true) ||
                layouts.isUnsettled(key) || checkedPayloadReservations.isRebinding(key) ||
                !reviewedBackingForCheck(key, handle, true)) return@synchronized false
            val state = handle.status(TorrentHandle.QUERY_NAME)
            val files = handle.torrentFile()?.files() ?: return@synchronized false
            val progress = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
            state.errorCode()?.isError != true && progress.size == files.numFiles() &&
                record.map.keys.all { progress[it] == files.fileSize(it) }
        }
        val staged = synchronized(this) {
            if (!complete()) return false
            layouts[key]?.takeIf { it.folderCheck }?.confirmed()?.also { layouts.stage(key, it) }
        }
        if (staged == null) {
            if (!saveResumeDataFor(key, 5_000L, expectedHandle = handle)) return false
        } else {
            if (!durablyRecorded(key, handle, staged)) return settleIndeterminate(key, staged)
            synchronized(this) {
                synchronized(handles) {
                    if (handles[key] !== handle) {
                        layouts.abandon(key, staged)
                        return false
                    }
                    if (!layouts.commit(key, staged)) return false
                }
            }
        }
        return synchronized(this) {
            if (!complete() || !layouts.waitsForFiles(key)) return@synchronized false
            layouts.resolve(key)
            true
        }
    }

    private fun recheckStopped(infoHash: String, timeoutMs: Long, registration: LocalTransferStatus?): LocalCommandResult =
        recorded(infoHash, TransferActionKind.RECHECK, { it.outcome.recorded() }) {
            recheckStoppedNow(infoHash, timeoutMs, registration)
        }

    private fun recheckStoppedNow(
        infoHash: String, timeoutMs: Long, registration: LocalTransferStatus?
    ): LocalCommandResult {
        require(timeoutMs in 0L..MAX_CHECK_MS)
        val key = normal(infoHash)
        val returning: Boolean
        val handle = synchronized(this) {
            synchronized(handles) {
                val exact = handles[key]?.takeIf { started && runCatching { it.isValid }.getOrDefault(false) }
                    ?: return LocalCommandResult(LocalCommandOutcome.NOT_FOUND, null)
                if (registration != null && (!registrationCurrent(registration) || !registration.stopped))
                    return LocalCommandResult(LocalCommandOutcome.REFUSED, null)
                val pendingCheck = exact.withBasicNativeStatus { state ->
                    if (!state.runFlags().stopped || !state.hasMetadata())
                        return LocalCommandResult(LocalCommandOutcome.REFUSED, snapshot(key, exact))
                    state.state() == TorrentStatus.State.CHECKING_FILES ||
                        state.state() == TorrentStatus.State.CHECKING_RESUME_DATA
                }
                returning = layouts.isUnresolved(key)
                if (checkedPayloadReservations.isRebinding(key) ||
                    layouts.isUnsettled(key) ||
                    awaitingMetadata.contains(key) ||
                    startWhenMetadataArrives.contains(key) || !currentMagnetRequest(key, exact) ||
                    !reviewedBackingForCheck(key, exact, registration != null))
                    return LocalCommandResult(LocalCommandOutcome.REFUSED, snapshot(key, exact))
                // A never-started checked Add reads through its recorded paths only
                // when the same survey that guards its first Start admits them.
                checkedFirstStarts[key]?.let { pending ->
                    if (firstStartSurvey(key, pending, exact).second != null)
                        return LocalCommandResult(LocalCommandOutcome.REFUSED, snapshot(key, exact))
                }
                // A stopped Add over existing files (or an adopted partial set)
                // already holds a queued check that libtorrent runs only once
                // unpaused; let that one run rather than queueing another.
                // One ordered, restop-on-failure start shared with every stopped check.
                if (!StoppedCheck.begin(exact.stoppedCheck(), queueCheck = !pendingCheck))
                    return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, snapshot(key, exact))
                exact
            }
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val current = synchronized(handles) { handles[key] }
            if (current != handle) return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
            // libtorrent clears stop_when_ready when it auto-pauses on leaving checking.
            // A user Stop may clear it during the check, so a paused checking state is not a result.
            val finished = try {
                handle.withBasicNativeStatus { status ->
                    val flags = status.runFlags()
                    flags.paused && !flags.stopWhenReady && status.state() != TorrentStatus.State.CHECKING_FILES &&
                        status.state() != TorrentStatus.State.CHECKING_RESUME_DATA
                }
            } catch (_: Exception) { false }
            if (finished) {
                if (returning) {
                    if (registration == null || !finishReturnedBacking(key, handle, registration))
                        return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
                } else {
                    synchronized(this) {
                        if (handles[key] !== handle || !reviewedBackingForCheck(key, handle, false))
                            return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
                    }
                    promoteCheckedMap(key, handle)
                }
                val row = snapshot(key, handle)
                if (registration != null && (!registration.matchesRegistration(row) || row?.stopped != true ||
                        !registrationCurrent(registration))) return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
                return LocalCommandResult(LocalCommandOutcome.VERIFIED, row)
            }
            if (System.nanoTime() >= deadline) {
                // A stopped job never stays running because its recheck ran out of time. Only a
                // LOST stop (running, unarmed, not checking) is repaired; a slow legitimate check
                // is still armed or checking and stops itself when it ends.
                val lost = try {
                    handle.withBasicNativeStatus { status ->
                        val flags = status.runFlags()
                        StoppedCheck.stopWasLost(paused = flags.paused, armed = flags.stopWhenReady,
                            checking = status.state() == TorrentStatus.State.CHECKING_FILES ||
                                status.state() == TorrentStatus.State.CHECKING_RESUME_DATA)
                    }
                } catch (_: Exception) { false }
                if (lost) StoppedCheck.restop(handle.stoppedCheck())
                return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, snapshot(key, handle))
            }
            Thread.sleep(50)
        }
    }

    fun pause(infoHash: String, readbackTimeoutMs: Long = 5_000): LocalCommandResult =
        command(infoHash, wantStopped = true, readbackTimeoutMs) {
            pauseNative(normal(infoHash), it)
            true
        }

    /** Lifecycle for a bound v2 or hybrid registration. Revalidate inside the existing
     * command fence, then check the independent observation before reporting success. */
    internal fun setVerifiedStarted(identity: TorrentIdentity, generation: String, start: Boolean,
                                    additionalStartHold: () -> String? = { null }): LocalCommandResult {
        if (identity.v2 == null) return LocalCommandResult(LocalCommandOutcome.REFUSED, null)
        val key = identity.legacyLocator()
        fun matches(status: LocalTransferStatus?) = status != null && generation.isNotBlank() &&
            status.nativeReviewToken == generation && status.verifiedV2Identity == identity
        val before = runCatching { exactStatus(identity) }.getOrNull()
        if (before == null || !matches(before)) return LocalCommandResult(LocalCommandOutcome.REFUSED, null)
        val result = if (start) resumeWithReview(key, 5_000, authorize = {
            if (!matches(status(key))) false else {
                additionalStartHold()?.let { throw StartHeld(it) }
                true
            }
        })
            else pauseIfMatching(before) { matches(it) }
        if (result.outcome == LocalCommandOutcome.REFUSED) return result
        return if (matches(result.status)) result else LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
    }

    private fun LocalTransferStatus.matchesRegistration(row: LocalTransferStatus?): Boolean =
        nativeReviewToken.isNotBlank() && row != null && row.nativeReviewToken == nativeReviewToken &&
            row.infoHash == infoHash && row.verifiedV2Identity == verifiedV2Identity && row.savePath == savePath

    @Synchronized
    internal fun registrationCurrent(reviewed: LocalTransferStatus, requireStopped: Boolean = false): Boolean {
        val key = reviewed.infoHash
        if (!started || key in pendingVerifiedAdds || key in unresolvedVerifiedRestores) return false
        val handle = handles[key]?.takeIf { it.isValid } ?: return false
        val matching = handle.withBasicNativeStatus { status ->
            matchesBasicRegistration(reviewed, handle, status) && (!requireStopped || nativeStopped(status))
        }
        if (!matching) return false
        return try {
            val bound = resumeEvents?.boundIdentity(key)
            bound?.takeIf { it.v2 != null } == reviewed.verifiedV2Identity
        } catch (_: Exception) { false }
    }

    /** One read of the exact established registration for presentation and seed verification. */
    @Synchronized
    internal fun registeredStatus(reviewed: LocalTransferStatus, readTrackers: Boolean): LocalTransferStatus? {
        val key = reviewed.infoHash
        if (!started || key in pendingVerifiedAdds || key in unresolvedVerifiedRestores ||
            reviewed.nativeReviewToken.isBlank() || nativeReviewTokens[key] != reviewed.nativeReviewToken) return null
        val handle = handles[key]?.takeIf { it.isValid } ?: return null
        return snapshot(key, handle, readTrackers = readTrackers, readAvailability = false)?.takeIf {
            it.metadataKnown && !it.identityUnresolved && reviewed.matchesRegistration(it)
        }
    }

    @Synchronized
    internal fun registrationStillStopped(added: LocalTransferStatus): Boolean {
        val handle = handles[added.infoHash]?.takeIf { it.isValid } ?: return false
        return handle.withBasicNativeStatus { status -> nativeStopped(status) && matchesBasicRegistration(added, handle, status) }
    }

    private fun matchesBasicRegistration(reviewed: LocalTransferStatus, handle: TorrentHandle, status: TorrentStatus): Boolean {
        val key = reviewed.infoHash
        return reviewed.nativeReviewToken.isNotBlank() && nativeReviewTokens[key] == reviewed.nativeReviewToken &&
            observedStatusIdentity(key, status)?.takeIf { it.v2 != null } == reviewed.verifiedV2Identity &&
            handle.savePath() == reviewed.savePath
    }

    private fun nativeStopped(status: TorrentStatus): Boolean = status.runFlags().stopped

    /** Only the registration returned by Add or Create can be started or paused. */
    internal fun setRegisteredStarted(created: LocalTransferStatus, start: Boolean,
                                      additionalStartHold: () -> String? = { null }): LocalCommandResult {
        created.verifiedV2Identity?.let { return setVerifiedStarted(it, created.nativeReviewToken, start, additionalStartHold) }
        fun matches(row: LocalTransferStatus?) = created.matchesRegistration(row)
        val result = if (start) resumeWithReview(created.infoHash, 5_000, authorize = {
            if (!matches(status(created.infoHash))) false else {
                additionalStartHold()?.let { throw StartHeld(it) }
                true
            }
        })
            else pauseIfMatching(created) { matches(it) }
        if (result.outcome == LocalCommandOutcome.REFUSED) return result
        return if (matches(result.status)) result else LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
    }

    private fun LocalTransferStatus.sameLifecycleOwner(row: LocalTransferStatus?) =
        row != null && matchesRegistration(row) && metadataKnown == row.metadataKnown &&
            identityUnresolved == row.identityUnresolved

    private fun LocalTransferStatus.canToggle(row: LocalTransferStatus?) =
        sameLifecycleOwner(row) && stopped == row?.stopped &&
            (!stopped || !metadataKnown || !identityUnresolved)

    private fun lifecycleStatus(reviewed: LocalTransferStatus): LocalTransferStatus? {
        val identity = reviewed.verifiedV2Identity
        return try {
            if (identity != null) exactStatus(identity) else status(reviewed.infoHash)
        } catch (_: Exception) { null }
    }

    /** A pending magnet can fetch metadata. A known but unbound registration can still be stopped. */
    internal fun toggleReviewed(reviewed: LocalTransferStatus): LocalCommandResult {
        val key = reviewed.infoHash
        val before = lifecycleStatus(reviewed)
        if (!reviewed.canToggle(before)) return LocalCommandResult(LocalCommandOutcome.REFUSED, null,
            tr("engine.local_torrent_engine.the_registration_identity_or_state_needs_a",
                "The registration, identity or state needs a fresh review. No command was sent."))
        val result = if (reviewed.stopped) resumeWithReview(key, 5_000, reviewedStart = reviewed)
            else pauseIfMatching(reviewed) { reviewed.canToggle(it) }
        if (result.outcome == LocalCommandOutcome.REFUSED) return result
        return if (reviewed.sameLifecycleOwner(result.status)) result
            else LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
    }

    /** Pin the post-Stop save to the handle and the stopped observation across any older save. */
    internal fun saveReviewedStop(stopped: LocalTransferStatus, timeoutMs: Long = 3_000,
                                  beforeSave: (() -> Boolean)? = null): Boolean {
        if (!stopped.stopped) return false
        val handle = synchronized(this) {
            val row = lifecycleStatus(stopped)
            if (!stopped.sameLifecycleOwner(row) || row?.stopped != true) return false
            handles[stopped.infoHash] ?: return false
        }
        return saveResumeDataFor(stopped.infoHash, timeoutMs, handle, expectedStop = stopped, beforeSave = beforeSave)
    }

    internal fun saveVerifiedStop(identity: TorrentIdentity, generation: String, timeoutMs: Long): Boolean {
        if (identity.v2 == null) return false
        val row = runCatching { exactStatus(identity) }.getOrNull() ?: return false
        if (generation.isBlank() || row.nativeReviewToken != generation || row.verifiedV2Identity != identity) return false
        return saveReviewedStop(row, timeoutMs)
    }

    /** Check eligibility and the reviewed generation while the native command fence is held. */
    internal fun pauseIfMatching(
        reviewed: LocalTransferStatus,
        readbackTimeoutMs: Long = 5_000,
        mayPause: (LocalTransferStatus) -> Boolean
    ): LocalCommandResult =
        recorded(reviewed.infoHash, TransferActionKind.STOP, { it.outcome.recorded() }) {
            pauseIfMatchingNow(reviewed, readbackTimeoutMs, mayPause)
        }

    private fun pauseIfMatchingNow(
        reviewed: LocalTransferStatus, readbackTimeoutMs: Long, mayPause: (LocalTransferStatus) -> Boolean
    ): LocalCommandResult {
        val key = normal(reviewed.infoHash)
        val token = reviewed.nativeReviewToken
        return command(key, wantStopped = true, readbackTimeoutMs) { handle ->
            val current = snapshot(key, handle) ?: return@command false
            if (token.isBlank() || current.nativeReviewToken != token || !mayPause(current)) return@command false
            pauseNative(key, handle)
            true
        }
    }

    /** Enrol a paused download in place, without issuing Resume or changing any position. */
    internal fun enqueuePausedDownload(reviewed: LocalTransferStatus, authorize: () -> Boolean): LocalCommandOutcome =
        recorded(reviewed.infoHash, TransferActionKind.QUEUE, LocalCommandOutcome::recorded) {
            enqueuePausedDownloadNow(reviewed, authorize)
        }

    private fun enqueuePausedDownloadNow(reviewed: LocalTransferStatus, authorize: () -> Boolean): LocalCommandOutcome {
        val key = reviewed.infoHash
        val result = command(key, wantStopped = false, 5_000, startHold = ::effectiveStartHold) { handle ->
            val row = snapshot(key, handle) ?: return@command false
            if (!row.stopped || row.automaticallyManaged || row.error != null || row.stopsAfterCheck ||
                row.selectionHeld || row.uploadOnly || !row.metadataKnown || row.state != LocalTransferState.DOWNLOADING ||
                !reviewed.matchesRegistration(row) || row.identityUnresolved ||
                unresolvedVerifiedRestores.isNotEmpty() || magnetCollisionProblems.containsKey(key) ||
                !currentMagnetRequest(key, handle) || !authorize()) return@command false
            val state = admittedStartState(key, handle) ?: return@command false
            // Unlike direct Start there is no synchronous opportunity to schedule
            // a recheck when libtorrent later grants a slot. Require a stopped check first.
            if (!state.hasMetadata() || !checkedPayloadReservations.hasReservation(key) ||
                handle.withOwnedPieceStatus { _, bits ->
                    restoredPayloadIsShort(handle, bits, key = key, refuseUnknown = true)
                } ||
                effectiveStartHold() != null || !currentMagnetRequest(key, handle) || !authorize()) return@command false
            handle.setFlags(org.libtorrent4j.TorrentFlags.AUTO_MANAGED)
            retireFirstStart(key)
            true
        }
        if (result.outcome == LocalCommandOutcome.REFUSED) return result.outcome
        val row = result.status ?: return LocalCommandOutcome.UNCERTAIN
        return if (row.waitingForSlot && row.nativeReviewToken == reviewed.nativeReviewToken &&
            row.error == null) LocalCommandOutcome.VERIFIED else LocalCommandOutcome.UNCERTAIN
    }

    /** Only an already running, reviewed transfer may opt into session scheduling.
     * A paused automatic transfer remains eligible and is never a stopped-file witness. */
    internal fun returnToQueueIfMatching(
        reviewed: LocalTransferStatus, authorize: () -> Boolean
    ): LocalCommandOutcome =
        recorded(reviewed.infoHash, TransferActionKind.QUEUE, LocalCommandOutcome::recorded) {
            returnToQueueIfMatchingNow(reviewed, authorize)
        }

    private fun returnToQueueIfMatchingNow(
        reviewed: LocalTransferStatus, authorize: () -> Boolean
    ): LocalCommandOutcome {
        val key = reviewed.infoHash
        val result = command(key, wantStopped = false, 5_000, startHold = ::effectiveStartHold) { handle ->
            val now = snapshot(key, handle) ?: return@command false
            if (reviewed.nativeReviewToken.isBlank() || now.nativeReviewToken != reviewed.nativeReviewToken ||
                now.stopped || now.automaticallyManaged || now.error != null || !now.metadataKnown ||
                now.stopsAfterCheck || now.uploadOnly || now.state !in setOf(LocalTransferState.DOWNLOADING,
                    LocalTransferState.SEEDING, LocalTransferState.FINISHED) || !authorize()) return@command false
            if (!currentMagnetRequest(key, handle)) return@command false
            handle.setFlags(org.libtorrent4j.TorrentFlags.AUTO_MANAGED)
            true
        }
        if (result.outcome == LocalCommandOutcome.REFUSED) return result.outcome
        val row = result.status ?: return LocalCommandOutcome.UNCERTAIN
        return if (row.nativeReviewToken == reviewed.nativeReviewToken && row.automaticallyManaged &&
            row.error == null) LocalCommandOutcome.VERIFIED else LocalCommandOutcome.UNCERTAIN
    }

    private fun pauseNative(key: String, handle: TorrentHandle) {
        // Stop supersedes pending Add-and-start consent and recheck auto-stop.
        startWhenMetadataArrives.remove(key)
        stopAfterMagnetCheck.remove(key, handle)
        handle.unsetFlags(org.libtorrent4j.TorrentFlags.AUTO_MANAGED)
        handle.unsetFlags(org.libtorrent4j.TorrentFlags.STOP_WHEN_READY)
        handle.pause()
    }

    /** F13.14: report the outermost command for one proven transfer. Observes only; the outcome is returned unchanged. */
    private fun <T> recorded(infoHash: String, kind: TransferActionKind, result: (T) -> TransferActionResult,
                             command: () -> T): T =
        TransferActionLog.blocking(EnvironmentSnapshots.LOCAL.value, kind, {
            status(infoHash)?.takeIf { it.metadataKnown && !it.identityUnresolved }?.localRecordIdentity()
        }, result, command)

    private class StartHeld(val reason: String) : RuntimeException()

    private fun command(
        infoHash: String,
        wantStopped: Boolean,
        readbackTimeoutMs: Long,
        startHold: (() -> String?)? = null,
        action: (TorrentHandle) -> Boolean
    ): LocalCommandResult =
        recorded(infoHash, if (wantStopped) TransferActionKind.STOP else TransferActionKind.START, { it.outcome.recorded() }) {
            commandNow(infoHash, wantStopped, readbackTimeoutMs, startHold, action)
        }

    private fun commandNow(
        infoHash: String, wantStopped: Boolean, readbackTimeoutMs: Long, startHold: (() -> String?)?,
        action: (TorrentHandle) -> Boolean
    ): LocalCommandResult {
        require(readbackTimeoutMs in 0..60_000)
        val key = normal(infoHash)
        val (dispatched, generation) = synchronized(this) {
            if (key in pendingVerifiedAdds) return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
            synchronized(handles) {
                val handle = handles[key]?.takeIf { started && it.isValid }
                    ?: return LocalCommandResult(LocalCommandOutcome.NOT_FOUND, null)
                val generation = nativeReviewTokens[key]
                try {
                    startHold?.invoke()?.let { throw StartHeld(it) }
                    if (!action(handle))
                        return LocalCommandResult(LocalCommandOutcome.REFUSED, snapshot(key, handle))
                } catch (hold: StartHeld) {
                    return LocalCommandResult(LocalCommandOutcome.REFUSED, snapshot(key, handle), hold.reason)
                }
                handle to generation
            }
        }
        return waitForCommandReadback(key, dispatched, generation, wantStopped, readbackTimeoutMs)
    }

    private fun waitForCommandReadback(
        key: String, dispatched: TorrentHandle, generation: String?, wantStopped: Boolean, readbackTimeoutMs: Long
    ): LocalCommandResult {
        val deadline = System.nanoTime() + readbackTimeoutMs * 1_000_000
        while (true) {
            synchronized(this) {
                if (!started || handles[key] != dispatched || nativeReviewTokens[key] != generation || !dispatched.isValid)
                    return LocalCommandResult(LocalCommandOutcome.UNCERTAIN, null)
                dispatched.withOwnedStatus(TorrentHandle.QUERY_NAME) { observed ->
                    val flags = observed.runFlags()
                    if (flags.stopped == wantStopped || System.nanoTime() >= deadline) {
                        val outcome = if (flags.stopped == wantStopped) LocalCommandOutcome.VERIFIED else LocalCommandOutcome.UNCERTAIN
                        return LocalCommandResult(outcome, projectTransferStatus(key, dispatched, observed,
                            readTrackers = false, readAvailability = false, flags = flags))
                    }
                }
            }
            Thread.sleep(25)
        }
    }

    /** Private offline comparison only. Native export can omit hybrid piece layers.
     * The original may contain tracker credentials and must never be shared as a fallback. */
    @Synchronized
    internal fun comparisonMetainfo(infoHash: String): ByteArray? {
        val key = normal(infoHash)
        val row = exactStatus(key) ?: return null
        val identity = row.verifiedV2Identity ?: return exportTorrentFile(key)
        if (identity.legacyLocator() != key) return null
        val store = resumeEvents as? LocalResumeDatabase ?: return null
        if (store.boundIdentity(key) != identity) return null
        val info = handles[key]?.torrentFile() ?: return null
        val retained = store.retainedMetainfo(key) ?: return null
        return retained.takeIf { LocalResumeIdentity.verifyV2Definition(it, info)?.identity == identity }
    }

    /**
     * A complete .torrent for this transfer: its exact info dictionary (so the
     * infohash is unchanged) plus the trackers and web seeds the session holds
     * now. Null while magnet metadata is unknown. Contains tracker URLs, which
     * for private torrents may embed a passkey: callers must disclose that
     * before sending it anywhere. Read-only; never changes the transfer.
     */
    @Synchronized
    fun exportTorrentFile(infoHash: String): ByteArray? {
        val handle = handles[normal(infoHash)]?.takeIf { it.isValid } ?: return null
        val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
        val params = AddTorrentParams()
        params.setTorrentInfo(info)
        val roster = handle.trackerRoster().filter { nativeTrackerUrlAdmitted(it.first) }
        params.setTrackers(roster.map { it.first })
        params.setTrackerTiers(roster.map { it.second })
        val seeds = handle.urlSeeds()
        if (seeds.isNotEmpty()) params.setUrlSeeds(seeds)
        val expected = try { LocalResumeIdentity.read(info) } catch (_: Exception) { return null }
        if (expected.legacyLocator() != normal(infoHash)) return null
        if (expected.v2 != null) {
            return try {
                fun complete() = LocalResumeIdentity.exportNativeMetainfo(params)?.takeIf {
                    LocalResumeIdentity.verifyV2Definition(it, info)?.identity == expected
                }
                val bytes = complete() ?: run {
                    // setTorrentInfo can omit piece layers. Recover only from the
                    // live handle, never from retained source credentials or disk.
                    val live = LocalPeerLayerRead.capture(info)?.read(handle) ?: return null
                    if (LocalResumeIdentity.verifyV2Definition(live, info)?.identity != expected ||
                        !LocalResumeIdentity.installPieceLayers(params, live, expected)) return null
                    complete() ?: return null
                }
                val (urls, tiers) = trackerTiers(bytes)
                bytes.takeIf {
                    sameTrackerGroups(roster, urls.zip(tiers)) && webSeeds(it).toSet() == seeds.toSet() &&
                        handle.trackerRoster() == roster &&
                        handle.urlSeeds().toSet() == seeds.toSet()
                }
            } catch (_: Exception) { null }
        }
        val bytes = Vectors.byte_vector2bytes(libtorrent.write_torrent_file_buf_ex(params.swig()))
        return withDecodedNativeDefinition(bytes) { check ->
            bytes.takeIf { check.isValid && identity(check) == expected.v1 }
        }
    }

    /**
     * libtorrent's own magnet for a job that has NO metadata yet (a magnet still
     * fetching): infohash, name and trackers, from `make_magnet_uri`. Once
     * metadata exists the faithful .torrent export is the only path, so a
     * magnet never stands in for a metainfo identity problem.
     */
    @Synchronized
    fun exportMagnetWithoutMetadata(infoHash: String): String? {
        val key = normal(infoHash)
        val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
        // The shared Copy workflow verifies one v1 digest. It cannot require
        // the target to honor an additional topic or a pending file subset.
        if (key !in awaitingMetadata || magnetSelectOnly.containsKey(key) || !currentMagnetRequest(key, handle))
            return null
        return try {
            val status = handle.status(TorrentHandle.QUERY_NAME)
            val topics = LocalResumeIdentity.read(status.infoHashes)
            if (status.hasMetadata() || topics.v1 != key || topics.v2 != null) return null
            val magnet = handle.makeMagnetUri()
            val emitted = TorrentMagnetTopics.parse(magnet)
            magnet.takeIf {
                emitted.btih == key && emitted.btmh == null &&
                    LocalMagnetSelection.parse(it)?.isEmpty == true && !handle.status().hasMetadata() &&
                    key in awaitingMetadata && currentMagnetRequest(key, handle)
            }
        } catch (_: Exception) { null }
    }

    /**
     * Repair the missing announce list in a stopped torrent already in
     * this engine, without removing, resuming, rechecking, moving, or replacing
     * any payload. The caller must separately review a user-chosen, strictly
     * validated original .torrent; this method independently verifies its full
     * identity and refuses any transfer that is running or already has trackers.
     *
     * An uncertain native write or resume-data flush MUST NOT be retried
     * automatically. Subsequent list/status will reveal any applied trackers.
     * Neither URLs nor native exception messages are ever returned.
     */
    @Synchronized
    fun repairMissingTrackers(
        review: LocalTransferStatus,
        originalTorrent: ByteArray, authorized: () -> Boolean = { true }
    ): LocalTrackerRepairOutcome {
        check(started) { tr("engine.local_torrent_engine.engine_not_started", "Engine not started") }
        val key = normal(review.infoHash)
        val handle = handles[key]?.takeIf { it.isValid }
            ?: return LocalTrackerRepairOutcome.NOT_FOUND
        if (!originalTorrent.size.let { it in 1..TorrentMetainfoReader.MAX_BYTES })
            return LocalTrackerRepairOutcome.REFUSED
        val bytes = originalTorrent.copyOf()
        val verified = try { TorrentMetainfoReader.reviewLocalFile(bytes) }
            catch (_: Exception) { return LocalTrackerRepairOutcome.REFUSED }
        if (verified.identity.legacyLocator() != key || verified.trackerCount == 0 ||
            verified.v2InfoHash != null && (verified.isPrivate || verified.identity != review.verifiedV2Identity ||
                exactStatus(verified.identity)?.matchesTrackerRepair(review) != true))
            return LocalTrackerRepairOutcome.REFUSED
        val before = try { snapshot(key, handle) }
            catch (_: Exception) { null }
            ?: return LocalTrackerRepairOutcome.UNCERTAIN
        val owner = sourceRegistration(key, handle) ?: return LocalTrackerRepairOutcome.REFUSED
        if (!before.matchesTrackerRepair(review) || owner.native.identity != verified.identity ||
            config.stateDirectory == null)
            return LocalTrackerRepairOutcome.REFUSED
        val current = try { handle.trackerRoster() } catch (_: Exception) {
            return LocalTrackerRepairOutcome.UNCERTAIN
        }
        if (current.isNotEmpty()) return LocalTrackerRepairOutcome.REFUSED

        // Use the same bounded, tier-preserving extraction as a fresh Add.
        val (urls, tiers) = trackerTiers(bytes)
        if (urls.isEmpty() || urls.size != tiers.size)
            return LocalTrackerRepairOutcome.REFUSED
        val proposed = urls.mapIndexed { index, url ->
            AnnounceEntry(url).also { it.tier(tiers[index].toShort()) }
        }
        if (!authorized() || sourceRegistration(key, handle) != owner ||
            snapshot(key, handle)?.matchesTrackerRepair(review) != true ||
            handle.trackerRoster().isNotEmpty()) return LocalTrackerRepairOutcome.REFUSED
        try { handle.replaceTrackers(proposed) } catch (_: Exception) {
            return LocalTrackerRepairOutcome.UNCERTAIN
        }
        val readback = try { handle.trackerRoster() } catch (_: Exception) {
            return LocalTrackerRepairOutcome.UNCERTAIN
        }
        val expected = urls.zip(tiers)
        if (readback != expected)
            return LocalTrackerRepairOutcome.UNCERTAIN

        val confirmed = saveAndVerifySources(handle, owner) { record ->
            val saved = record.savedTrackerRoster() ?: return@saveAndVerifySources false
            sameTrackerGroups(expected, saved) &&
                handle.trackerRoster() == expected &&
                snapshot(key, handle)?.stopped == true
        }
        return if (confirmed) LocalTrackerRepairOutcome.VERIFIED
        else LocalTrackerRepairOutcome.UNCERTAIN
    }

    private val webSeedFailures = linkedMapOf<String, Int>()
    private fun webSeedObservation(generation: String, url: String) =
        trackerToken(-4, -1, generation + "\u0000" + url)

    /** O220: web seeds by scheme and host, with live web-seed connection traffic; null when unknown. */
    internal fun webSeedView(infoHash: String, limit: Int = 32): LocalWebSeedView? = try {
        synchronized(this) {
            val handle = handles[normal(infoHash)]?.takeIf { started && it.isValid } ?: return null
            val web = handle.peerInfo().filter {
                it.connectionType() == org.libtorrent4j.PeerInfo.ConnectionType.WEB_SEED ||
                    it.connectionType() == org.libtorrent4j.PeerInfo.ConnectionType.HTTP_SEED
            }
            val complete = handle.urlSeeds()
            val urls = complete.take(limit.coerceIn(0, 64))
            val generation = nativeReviewTokens[normal(infoHash)]
            LocalWebSeedView(
                seeds = urls.map(::redactedWebSeed),
                connected = web.size,
                connectionLimit = webSeedLimit(),
                receivedWhileConnected = web.sumOf { it.totalDownload().coerceAtLeast(0) },
                downBytesPerSecond = web.sumOf { it.downSpeed().coerceAtLeast(0) },
                observedErrors = if (generation == null) emptyList() else urls.map { url ->
                    val id = webSeedObservation(generation, url)
                    synchronized(webSeedFailures) { webSeedFailures[id] ?: 0 }
                },
                tokens = urls.map(::webSeedToken),
                editWitness = if (urls.size == complete.size && handle.torrentFile()?.isPrivate == false)
                    webSeedRoster(normal(infoHash), urls) else null,
                replacementWitness = if (urls.size == complete.size)
                    replacementWitness(normal(infoHash), handle, urls) else null)
        }
    } catch (_: Exception) { null }

    /** Scheme and host of an http(s) web seed; anything else is named, never echoed. */
    internal fun redactedWebSeed(url: String): Pair<String, String> =
        redactedTracker(url).takeIf { it.first == "http" || it.first == "https" } ?: ("" to tr("common.unreadable_address",
            "unreadable address"))

    private fun webSeedToken(url: String): String = trackerToken(-1, -1, "web-seed\u0000$url")

    private fun webSeedRoster(key: String, urls: Collection<String>): String? {
        val generation = nativeReviewTokens[key]?.takeIf { it.isNotBlank() } ?: return null
        if (urls.size > 64 || urls.distinct().size != urls.size) return null
        val info = handles[key]?.torrentFile()?.takeIf { it.isValid && !it.isPrivate } ?: return null
        val identity = LocalResumeIdentity.read(info)
        if (identity.legacyLocator() != key) return null
        val owner = if (identity.v1 == null) {
            val row = exactStatus(identity) ?: return null
            if (!row.stopped || row.automaticallyManaged || row.identityUnresolved || row.error != null ||
                row.stopsAfterCheck || row.nativeReviewToken != generation || row.verifiedV2Identity != identity ||
                row.savePath.isBlank()) return null
            generation + ":" + identity.encode() + ":" + row.savePath.length + ":" + row.savePath
        } else if (identity.v2 != null) {
            val place = handles[key]?.savePath()?.takeIf { it.isNotBlank() } ?: return null
            // A provisional native pair must never reuse a verified Details review.
            val bound = readVerifiedInfohashes(key) == LocalVerifiedInfohashes(identity, generation)
            "$generation:${identity.encode()}:$bound:${place.length}:$place"
        } else {
            val place = handles[key]?.savePath()?.takeIf { it.isNotBlank() } ?: return null
            "$generation:${identity.encode()}:${place.length}:$place"
        }
        return trackerToken(-5, urls.size, owner + ":" + urls.map(::webSeedToken).sorted().joinToString())
    }

    /**
     * O220: an address a person may add as a BEP 19 web seed: http or https with a host, at most 2,048
     * characters, no spaces or control characters and no fragment. Null when admissible; otherwise the
     * refusal. An address carrying a user name or password is refused separately: Chunks would keep
     * and send that credential to the server, and could export it with the transfer.
     */
    internal fun webSeedRefusal(url: String): LocalWebSeedEditOutcome? = SourceAddresses.webSeedRefusal(url)

    /**
     * O220: add one BEP 19 web seed to one exact transfer whose file information is known. Refused for a
     * private torrent (its files are fetched only from its own swarm), for an inadmissible address
     * ([webSeedRefusal]), for a duplicate and past twenty web seeds. Every piece from a web seed is
     * hash-checked like any peer's. The list is read back exactly and saved with the transfer.
     */
    internal fun addWebSeed(infoHash: String, witness: String, url: String, readbackTimeoutMs: Long = 5_000L): LocalWebSeedEditOutcome {
        val proposed = url.trim()
        webSeedRefusal(proposed)?.let { return it }
        return editWebSeeds(infoHash, readbackTimeoutMs) { current, handle ->
            when {
                webSeedRoster(normal(infoHash), current) != witness -> LocalWebSeedEditOutcome.CHANGED
                proposed in current -> LocalWebSeedEditOutcome.DUPLICATE
                current.size >= MAX_WEB_SEEDS -> LocalWebSeedEditOutcome.LIMIT
                else -> { handle.addUrlSeed(proposed); current + proposed }
            }
        }
    }

    private fun replacementWitness(key: String, handle: TorrentHandle, urls: Collection<String>): String? {
        if (urls.isEmpty() || urls.size >= MAX_WEB_SEEDS || urls.distinct().size != urls.size) return null
        val token = nativeReviewTokens[key]?.takeIf { it.isNotEmpty() } ?: return null
        val info = handle.torrentFile()?.takeIf { it.isValid && !it.isPrivate } ?: return null
        // Both BEP 52 families require a complete, durable stopped registration.
        if (info.withBorrowedHashes { it.hasV2() }) {
            val identity = LocalResumeIdentity.read(info)
            if (identity.legacyLocator() != key ||
                readVerifiedInfohashes(key) != LocalVerifiedInfohashes(identity, token)) return null
            val row = exactStatus(identity) ?: return null
            if (!row.stopped || row.automaticallyManaged || row.stopsAfterCheck || row.error != null ||
                row.identityUnresolved || row.verifiedV2Identity != identity || row.nativeReviewToken != token ||
                row.savePath.isBlank() || row.savePath != handle.savePath()) return null
            val roster = webSeedRoster(key, urls) ?: return null
            return trackerToken(-2, -1, roster)
        }
        if (!info.withBorrowedHashes { it.hasV1() && !it.hasV2() } || identity(info) != key) return null
        if (!handle.withBasicNativeStatus { it.runFlags().stopped }) return null
        return trackerToken(-2, -1, webSeedRoster(key, urls) ?: return null)
    }

    /** Add and verify before retiring the old seed. Never retry or roll back a partial native edit. */
    internal fun replaceWebSeed(infoHash: String, witness: String, token: String, url: String): LocalWebSeedEditOutcome {
        webSeedRefusal(url)?.let { return it }
        return editWebSeeds(infoHash, 5_000L) { current, handle ->
            val key = normal(infoHash)
            if (replacementWitness(key, handle, current) != witness)
                return@editWebSeeds LocalWebSeedEditOutcome.CHANGED
            val old = current.singleOrNull { webSeedToken(it) == token }
                ?: return@editWebSeeds LocalWebSeedEditOutcome.CHANGED
            val label = redactedWebSeed(old)
            if (label.first.isEmpty() || current.count { redactedWebSeed(it) == label } != 1)
                return@editWebSeeds LocalWebSeedEditOutcome.CHANGED
            if (url in current) return@editWebSeeds LocalWebSeedEditOutcome.DUPLICATE
            val single = handle.torrentFile()?.files()?.numFiles() == 1
            try {
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.validateMirror(url, single)
            } catch (_: IllegalArgumentException) {
                return@editWebSeeds LocalWebSeedEditOutcome.INVALID
            }
            handle.addUrlSeed(url)
            val interim = handle.urlSeeds().toSet()
            if (interim != current + url || replacementWitness(key, handle, interim - url) != witness)
                return@editWebSeeds LocalWebSeedEditOutcome.UNCONFIRMED
            handle.removeUrlSeed(old)
            interim - old
        }
    }

    /** O220: remove the exact web seed a person reviewed, by its token; CHANGED if the list moved since. */
    internal fun removeWebSeed(infoHash: String, witness: String, token: String, readbackTimeoutMs: Long = 5_000L): LocalWebSeedEditOutcome =
        editWebSeeds(infoHash, readbackTimeoutMs) { current, handle ->
            if (webSeedRoster(normal(infoHash), current) != witness)
                return@editWebSeeds LocalWebSeedEditOutcome.CHANGED
            val url = current.singleOrNull { webSeedToken(it) == token }
                ?: return@editWebSeeds LocalWebSeedEditOutcome.CHANGED
            val label = redactedWebSeed(url)
            if (label.first.isEmpty() || current.count { redactedWebSeed(it) == label } != 1)
                LocalWebSeedEditOutcome.CHANGED
            else { handle.removeUrlSeed(url); current - url }
        }

    // Old native hybrid registrations may have no verified database binding. Preserve that
    // distinction in the source readback, without granting them file or payload authority.
    private data class SourceRegistration(val native: LocalFolderOwner, val bound: TorrentIdentity?)

    private fun sourceRegistration(key: String, handle: TorrentHandle): SourceRegistration? {
        if (!started || handles[key] !== handle || key in pendingVerifiedAdds || key in unresolvedVerifiedRestores)
            return null
        val token = nativeReviewTokens[key]?.takeIf { it.isNotBlank() } ?: return null
        val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
        val native = LocalResumeIdentity.read(info)
        val bound = resumeEvents?.boundIdentity(key)
        if (native.legacyLocator() != key || bound != null && bound != native ||
            native.v1 == null && bound == null) return null
        return SourceRegistration(LocalFolderOwner(native, token, handle.savePath()), bound)
    }

    /** Observe queued source changes without sleeping while holding the engine monitor. */
    private fun awaitSourceReadback(
        key: String, handle: TorrentHandle, owner: SourceRegistration, timeoutMs: Long,
        matches: (TorrentHandle) -> Boolean
    ): Boolean = awaitNativeReadback(timeoutMs) {
        try {
            synchronized(this) {
                if (!started || handles[key] !== handle || !handle.isValid ||
                    nativeReviewTokens[key] != owner.native.token) return false
                if (matches(handle)) return sourceRegistration(key, handle) == owner
                false
            }
        } catch (_: Exception) {
            // A failed native observation cannot confirm the edit.
            false
        }
    }

    /** A successful save alert alone does not establish which source list reached durable storage. */
    private fun saveAndVerifySources(
        handle: TorrentHandle, owner: SourceRegistration, verify: (AddTorrentParams) -> Boolean
    ): Boolean {
        val key = owner.native.identity.legacyLocator()
        return try {
            if (!saveResumeDataFor(key, 3_000, expectedHandle = handle)) return false
            synchronized(this) {
                if (sourceRegistration(key, handle) != owner) return false
                withStoredResume(key) { record ->
                    LocalResumeIdentity.read(record.infoHashes) == owner.native.identity &&
                        File(record.savePath) == File(owner.native.place) && verify(record)
                } == true
            }
        } catch (_: Exception) { false }
    }

    /** [apply] makes one native change and returns the expected whole list, or a refusal before any change. */
    private fun editWebSeeds(
        infoHash: String, readbackTimeoutMs: Long, apply: (Set<String>, TorrentHandle) -> Any
    ): LocalWebSeedEditOutcome =
        recorded(infoHash, TransferActionKind.WEB_SEEDS, LocalWebSeedEditOutcome::recorded) {
            editWebSeedsNow(infoHash, readbackTimeoutMs, apply)
        }

    private fun editWebSeedsNow(
        infoHash: String, readbackTimeoutMs: Long, apply: (Set<String>, TorrentHandle) -> Any
    ): LocalWebSeedEditOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val expected: Set<String>
        val handle: TorrentHandle
        val owner: SourceRegistration
        try {
            synchronized(this) {
                if (!started) return LocalWebSeedEditOutcome.NOT_FOUND
                handle = handles[key]?.takeIf { it.isValid } ?: return LocalWebSeedEditOutcome.NOT_FOUND
                if (handle.torrentFile()?.takeIf { it.isValid }?.isPrivate != false) return LocalWebSeedEditOutcome.PRIVATE
                owner = sourceRegistration(key, handle) ?: return LocalWebSeedEditOutcome.CHANGED
                @Suppress("UNCHECKED_CAST")
                expected = when (val next = apply(handle.urlSeeds().toSet(), handle)) {
                    is LocalWebSeedEditOutcome -> return next
                    else -> next as Set<String>
                }
            }
        } catch (_: Exception) { return LocalWebSeedEditOutcome.UNCONFIRMED }
        if (!awaitSourceReadback(key, handle, owner, readbackTimeoutMs) { it.urlSeeds().toSet() == expected })
            return LocalWebSeedEditOutcome.UNCONFIRMED
        if (config.stateDirectory == null) return LocalWebSeedEditOutcome.APPLIED
        val confirmed = saveAndVerifySources(handle, owner) { record ->
            val urls = record.swig().url_seeds
            urls.size.toLong() == expected.size.toLong() &&
                (0 until urls.size).map { urls.get(it) }.toSet() == expected && handle.urlSeeds().toSet() == expected
        }
        return if (confirmed) LocalWebSeedEditOutcome.APPLIED
        else LocalWebSeedEditOutcome.APPLIED_NOT_SAVED
    }

    /** O221: fresh native counters for one exact transfer; null when it cannot be read. */
    internal fun transferCounters(infoHash: String): LocalTransferCounters? = try {
        synchronized(this) {
            val handle = handles[normal(infoHash)]?.takeIf { started && it.isValid } ?: return null
            val status = handle.status()
            LocalTransferCounters(
                sinceReceived = status.totalDownload().coerceAtLeast(0),
                sincePayloadReceived = status.totalPayloadDownload().coerceAtLeast(0),
                sinceSent = status.totalUpload().coerceAtLeast(0),
                sincePayloadSent = status.totalPayloadUpload().coerceAtLeast(0),
                failedBytes = status.totalFailedBytes().coerceAtLeast(0),
                redundantBytes = status.totalRedundantBytes().coerceAtLeast(0),
                allTimePayloadReceived = status.allTimeDownload().coerceAtLeast(0),
                allTimePayloadSent = status.allTimeUpload().coerceAtLeast(0),
                activeSeconds = status.activeDuration().takeIf { it >= 0 },
                finishedSeconds = status.finishedDuration().takeIf { it >= 0 },
                seedingSeconds = status.seedingDuration().takeIf { it >= 0 })
        }
    } catch (_: Exception) { null }

    /** O219: last manual tracker request per transfer and kind, so a person cannot flood trackers. */
    private val manualTrackerRequests = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** O219: redacted per-tracker readback for one exact transfer, in tier order; null when unknown. */
    internal fun trackerEntries(infoHash: String, limit: Int = 50): List<LocalTrackerEntry>? = try {
        synchronized(this) {
            val handle = handles[normal(infoHash)]?.takeIf { started && it.isValid } ?: return null
            handle.withTrackers { all ->
            val visible = all.take(limit.coerceIn(0, 200))
            val now = System.currentTimeMillis()
            val paused = session.isPaused ||
                handle.withBasicNativeStatus { it.runFlags().paused }
            val witness = if (all.size == visible.size && all.size in 2..50)
                tierWitness(normal(infoHash), handle, all.map { it.url() to it.tier() }) else null
            visible.mapIndexed { index, entry ->
                // libtorrent's is_working() only means "no failures", which an unused v1/v2 slot or an
                // uncontacted tracker also reads; state comes from slots with real activity only.
                val infos = buildList {
                    entry.forEachTrackerTopic {
                        if (it.start_sent || it.updating || it.fails > 0 ||
                            it.scrape_complete >= 0 || it.scrape_incomplete >= 0 || it.scrape_downloaded >= 0) add(it)
                    }
                }
                val state = trackerState(infos)
                fun count(read: (org.libtorrent4j.swig.announce_infohash) -> Int) =
                    infos.maxOfOrNull(read)?.takeIf { it >= 0 }
                // Only display a shared wait when every active protocol/endpoint agrees.
                // A scrape alone is not evidence of an announce schedule.
                val schedule = if (paused || infos.any { it.updating }) null else infos
                    .filter { it.start_sent || it.fails > 0 || it.triggered_manually }
                    .map { LocalTrackerSchedule.sample(now, it.get_next_announce(), it.get_min_announce()) }
                    .distinct().singleOrNull()
                val url = entry.url()
                val tier = entry.tier()
                val (scheme, host) = redactedTracker(url)
                LocalTrackerEntry(tier, scheme, host, state, infos.maxOfOrNull { it.fails.toInt() } ?: 0,
                    count { it.scrape_complete }, count { it.scrape_incomplete }, count { it.scrape_downloaded },
                    announceRequested = infos.any { it.triggered_manually },
                    token = trackerToken(index, tier, url), tierReview = witness, schedule = schedule)
            }.sortedBy { it.tier }
            }
        }
    } catch (_: Exception) { null }

    /** Per-engine salt, so an entry token never lets anyone test a guessed tracker address. */
    private val trackerTokenSalt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }

    private fun trackerToken(index: Int, tier: Int, url: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(trackerTokenSalt)
        digest.update("$index\u0000$tier\u0000$url".toByteArray(Charsets.UTF_8))
        return digest.digest().toHexString(0, 12)
    }

    /** Browser sharing observations live with the exact native handle. Guarded by [handles]. */
    private class BrowserSession(val handle: TorrentHandle) {
        var address: String? = null
        var peers = 0
        var connections = 0
    }

    private val browserSessions = mutableMapOf<String, BrowserSession>()

    private fun browserSession(key: String, handle: TorrentHandle): BrowserSession =
        browserSessions[key]?.takeIf { it.handle == handle }
            ?: BrowserSession(handle).also { browserSessions[key] = it }

    private fun hasBrowserShare(exclude: String? = null): Boolean = synchronized(handles) {
        browserSessions.any { (key, state) ->
            key != exclude && state.address != null && handles[key] == state.handle
        }
    }

    /**
     * O108: a WebTorrent signaling address a person may choose: wss with a host, no user info,
     * query or fragment. Plain ws would expose the announce (and so the torrent) on the network.
     */
    internal fun browserSignalingUrlAdmitted(url: String): Boolean = url.length in 7..512 &&
        url.none { it.isISOControl() || it.isWhitespace() } && try {
            val uri = java.net.URI(url)
            uri.scheme == "wss" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null && uri.port in -1..65535
        } catch (_: Exception) { false }

    /** O108: a STUN server as host:port, with an optional "stun:" in front; null when it is not one. */
    internal fun browserStunAdmitted(text: String): String? {
        val address = text.trim().removePrefix("stun:")
        if (!Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?:[0-9]{1,5}").matches(address) || ".." in address) return null
        return address.takeIf { it.substringAfterLast(':').toInt() in 1..65535 }
    }

    private fun browserStun(): String? =
        session.settings()?.getString(settings_pack.string_types.webtorrent_stun_server.swigValue())?.takeIf(String::isNotEmpty)

    private fun useBrowserStun(server: String?) {
        if (browserStun() != server) session.applySettings(SettingsPack().also { it.setWebtorrentStunServer(server.orEmpty()) })
    }

    /** The STUN server belongs to the shares that asked for it and goes with the last of them. */
    @Synchronized
    private fun endBrowserShare(key: String) {
        synchronized(handles) { browserSessions[key]?.address = null }
        clearUnusedBrowserStun()
    }

    private fun clearUnusedBrowserStun() {
        if (started && !hasBrowserShare()) runCatching { useBrowserStun(null) }
    }

    /**
     * O108: share one exact, public, running transfer with WebTorrent browser peers through the
     * wss signaling address the person chose. Refused under a peer proxy, a VPN-required route or
     * anonymous mode, because WebRTC connections do not follow them. The address is added as a
     * last tier and read back; it lasts until [stopBrowserSharing] or the app restarts (restore
     * admits http(s) and udp trackers only), and is never exported. [stun] is asked for this device's
     * public address only when the person names one; the engine has a single one for all browser shares.
     */
    internal fun startBrowserSharing(row: LocalTransferStatus, url: String, stun: String = "",
        readbackTimeoutMs: Long = 5_000L): LocalBrowserShareOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val address = url.trim()
        if (!browserSignalingUrlAdmitted(address)) return LocalBrowserShareOutcome.INVALID_ADDRESS
        val stunServer = if (stun.isBlank()) null else
            browserStunAdmitted(stun) ?: return LocalBrowserShareOutcome.INVALID_STUN
        val key = row.infoHash
        val handle: TorrentHandle
        try {
            synchronized(this) {
                if (!started) return LocalBrowserShareOutcome.NOT_FOUND
                if (browserNetworkProtected()) return LocalBrowserShareOutcome.NETWORK_PROTECTED
                handle = handles[key]?.takeIf { it.isValid } ?: return LocalBrowserShareOutcome.NOT_FOUND
                if (!registrationCurrent(row)) return LocalBrowserShareOutcome.CHANGED
                val live = status(key) ?: return LocalBrowserShareOutcome.CHANGED
                if (live.stopped || !live.metadataKnown || live.identityUnresolved || live.error != null)
                    return LocalBrowserShareOutcome.NOT_RUNNING
                val info = handle.torrentFile()?.takeIf { it.isValid } ?: return LocalBrowserShareOutcome.NOT_RUNNING
                if (info.isPrivate) return LocalBrowserShareOutcome.PRIVATE
                if (LocalResumeIdentity.read(info).v1 != key) return LocalBrowserShareOutcome.NO_V1
                if (hasBrowserShare(exclude = key) && browserStun() != stunServer)
                    return LocalBrowserShareOutcome.OTHER_STUN
                val current = handle.trackerRoster()
                if (current.any { it.first == address }) {
                    useBrowserStun(stunServer)
                    synchronized(handles) { browserSession(key, handle).address = address }
                    return LocalBrowserShareOutcome.STARTED
                }
                if (current.any { !nativeTrackerUrlAdmitted(it.first) } || current.size >= 50)
                    return LocalBrowserShareOutcome.CHANGED
                // libtorrent skips later tiers once an earlier tracker works, unless every tier is announced.
                // Required even with no trackers yet, so a tracker added later is never starved either.
                if (announcePolicy()?.allTiers != true)
                    return LocalBrowserShareOutcome.NEEDS_ALL_TIERS
                synchronized(handles) {
                    browserSession(key, handle).apply {
                        peers = 0
                        connections = 0
                    }
                }
                useBrowserStun(stunServer)
                val tier = (current.maxOfOrNull { it.second } ?: -1) + 1
                handle.addTracker(AnnounceEntry(address).also { it.tier(tier.toShort()) })
            }
        } catch (_: Exception) { return LocalBrowserShareOutcome.UNCONFIRMED }
        awaitNativeReadback(readbackTimeoutMs) {
            try {
                synchronized(this) {
                    if (browserNetworkProtected()) return LocalBrowserShareOutcome.NETWORK_PROTECTED
                    if (handles[key] !== handle || !handle.isValid) return LocalBrowserShareOutcome.CHANGED
                    val index = handle.trackerRoster().indexOfFirst { it.first == address }
                    if (index >= 0) {
                        synchronized(handles) { browserSession(key, handle).address = address }
                        try { handle.forceReannounce(0, index) } catch (_: Exception) { }
                        return LocalBrowserShareOutcome.STARTED
                    }
                    false
                }
            } catch (_: Exception) { return LocalBrowserShareOutcome.UNCONFIRMED }
        }
        return LocalBrowserShareOutcome.UNCONFIRMED
    }

    private fun browserNetworkProtected(): Boolean =
        pendingPeerNetworkReadback != null || config.peerProxy != null || appliedPeerProxy != null ||
            appliedRoute != null || anonymousMode() != false

    /**
     * O108: stop announcing [infoHash] to browser signaling: remove every ws/wss entry and read back
     * their absence. Browsers already connected keep their connection until they or the transfer stop.
     */
    internal fun stopBrowserSharing(infoHash: String, readbackTimeoutMs: Long = 5_000L): LocalBrowserShareOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val handle = try {
            synchronized(this) {
                removeBrowserTrackers(key) ?: run {
                    endBrowserShare(key)
                    return LocalBrowserShareOutcome.STOPPED
                }
            }
        } catch (_: Exception) { return LocalBrowserShareOutcome.UNCONFIRMED }
        val clear = awaitNativeReadback(readbackTimeoutMs) {
            try {
                synchronized(this) {
                    if (!browserTrackersCleared(key, handle)) false else {
                        endBrowserShare(key)
                        true
                    }
                }
            } catch (_: Exception) { false }
        }
        return if (clear) LocalBrowserShareOutcome.STOPPED else LocalBrowserShareOutcome.UNCONFIRMED
    }

    /** Called under the engine lock. Return the exact native registration only if it needs readback. */
    private fun removeBrowserTrackers(key: String): TorrentHandle? {
        val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
        val ordinary = handle.withTrackers { entries ->
            if (entries.all { nativeTrackerUrlAdmitted(it.url()) }) return null
            entries.mapNotNull { entry ->
                val url = entry.url().takeIf(::nativeTrackerUrlAdmitted) ?: return@mapNotNull null
                AnnounceEntry(url).also { it.tier(entry.tier().toShort()) }
            }
        }
        handle.replaceTrackers(ordinary)
        return handle
    }

    private fun browserTrackersCleared(key: String, handle: TorrentHandle): Boolean =
        handles[key] === handle && handle.isValid &&
            handle.withTrackers { entries -> entries.all { nativeTrackerUrlAdmitted(it.url()) } }

    /** Submit all removals while holding the engine monitor. Unconfirmed shares may still have native trackers. */
    private fun beginBrowserRetirement(): MutableMap<String, TorrentHandle>? {
        val keys = synchronized(handles) { handles.keys.toList() }
        val pending = mutableMapOf<String, TorrentHandle>()
        try {
            for (key in keys) {
                val handle = removeBrowserTrackers(key)
                if (handle == null) synchronized(handles) { browserSessions[key]?.address = null }
                else pending[key] = handle
            }
        } catch (_: Exception) { return null }
        return pending
    }

    /** A network mutation can keep its admission ticket while yielding the monitor between samples. */
    private fun awaitBrowserRetirement(
        pending: MutableMap<String, TorrentHandle>, current: () -> Boolean
    ): Boolean = awaitNativeReadback(2_000) {
        synchronized(this) {
            if (!started || !current()) return false
            pending.entries.removeAll { (key, handle) ->
                val cleared = try { browserTrackersCleared(key, handle) } catch (_: Exception) { false }
                if (cleared) synchronized(handles) { browserSessions[key]?.address = null }
                cleared
            }
            if (pending.isEmpty()) {
                clearUnusedBrowserStun()
                true
            } else false
        }
    }

    /** O108: browser sharing as read back now; null when this transfer is not announced to one. */
    internal fun browserSharing(infoHash: String): LocalBrowserShareStatus? = try {
        val key = normal(infoHash)
        synchronized(this) {
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
            handle.withTrackers { trackers ->
                val entry = trackers.firstOrNull { !nativeTrackerUrlAdmitted(it.url()) } ?: return null
                val address = entry.url()
                val endpoints = entry.endpoints()
                val infos = endpoints.filter { it.enabled() }.map { it.infohashV1().swig() }
                val message = endpoints.firstNotNullOfOrNull {
                    it.infohashV1().swig().message?.filterNot(Char::isISOControl)?.takeIf(String::isNotBlank)
                }
                val host = try { java.net.URI(address).host.orEmpty() } catch (_: Exception) { "" }
                val state = trackerState(infos)
                val failures = infos.maxOfOrNull { it.fails.toInt() } ?: 0
                val stun = browserStun()
                synchronized(handles) {
                    val observed = browserSessions[key]?.takeIf { it.handle == handle }
                    LocalBrowserShareStatus(host, state, failures, observed?.peers ?: 0,
                        observed?.connections ?: 0, message?.take(200), observed?.address == address, stun)
                }
            }
        }
    } catch (_: Exception) { null }

    /**
     * O219: add one tracker, as a new last tier, to one exact transfer. Refused for a private torrent
     * or one whose metadata has not arrived (announcing it to another tracker could expose it), for an
     * address that is not http(s) or udp with a host, for a duplicate, and past fifty trackers. The new
     * list is read back exactly and saved through the exact-handle resume save. The info identity is
     * unchanged; an exported .torrent or magnet carries the current list.
     */
    internal fun addTracker(infoHash: String, url: String, readbackTimeoutMs: Long = 5_000L,
        review: LocalTrackerEditReview? = null): LocalTrackerEditOutcome {
        val proposedUrl = url.trim()
        if (!nativeTrackerUrlAdmitted(proposedUrl) || redactedTracker(proposedUrl).first.isEmpty())
            return LocalTrackerEditOutcome.INVALID
        return editTrackers(infoHash, readbackTimeoutMs, review) { current ->
            when {
                current.any { it.first == proposedUrl } -> LocalTrackerEditOutcome.DUPLICATE
                current.size >= 50 -> LocalTrackerEditOutcome.LIMIT
                else -> current + (proposedUrl to ((current.maxOfOrNull { it.second } ?: -1) + 1))
            }
        }
    }

    /**
     * O219: remove the exact tracker entry a person reviewed (by its token). Refused for a private
     * torrent, whose list belongs to its tracker, and as CHANGED when the list moved since the review.
     */
    internal fun removeTracker(infoHash: String, token: String, readbackTimeoutMs: Long = 5_000L,
        review: LocalTrackerEditReview? = null): LocalTrackerEditOutcome =
        editTrackers(infoHash, readbackTimeoutMs, review) { current ->
            val index = current.indices.firstOrNull { trackerToken(it, current[it].second, current[it].first) == token }
            if (token.isEmpty() || index == null) LocalTrackerEditOutcome.CHANGED
            else {
                val kept = current.filterIndexed { position, _ -> position != index }
                if (review == null) kept else {
                    // Empty tiers carry no ordering information and may disappear in resume data.
                    // Preserve every group and its priority, with the same labels before and after restart.
                    val tiers = kept.map { it.second }.distinct().sorted().withIndex().associate { it.value to it.index }
                    kept.map { (url, tier) -> url to tiers.getValue(tier) }
                }
            }
        }

    /** Bind all positions, addresses and tiers without exposing tracker paths or passkeys. */
    private fun tierWitness(key: String, handle: TorrentHandle, rows: List<Pair<String, Int>>): String? {
        if (rows.size !in 2..50 || rows.any { it.second !in 0..255 || redactedTracker(it.first).first.isEmpty() } ||
            rows.map { it.first }.distinct().size != rows.size || rows.map { it.second }.distinct().size < 2) return null
        val generation = nativeReviewTokens[key]?.takeIf { it.isNotBlank() } ?: return null
        val info = handle.torrentFile()?.takeIf { it.isValid && !it.isPrivate } ?: return null
        val full = LocalResumeIdentity.read(info)
        if (full.legacyLocator() != key) return null
        val owner = if (full.v2 == null) generation else {
            if (readVerifiedInfohashes(key) != LocalVerifiedInfohashes(full, generation)) return null
            val row = exactStatus(full) ?: return null
            if (!row.stopped || row.automaticallyManaged || row.stopsAfterCheck || row.error != null ||
                row.identityUnresolved || row.verifiedV2Identity != full || row.nativeReviewToken != generation ||
                row.savePath.isBlank() || row.savePath != handle.savePath()) return null
            "$generation:${full.encode()}:${row.savePath.length}:${row.savePath}"
        }
        if (!handle.withBasicNativeStatus { it.runFlags().stopped }) return null
        val tokens = rows.mapIndexed { index, (url, tier) -> trackerToken(index, tier, url) }
        return trackerToken(-3, -1, owner + tokens.joinToString())
    }

    /** Exchange adjacent groups, preserving membership, within-tier order and any numeric gaps. */
    internal fun promoteTrackerTier(infoHash: String, witness: String, tier: Int): LocalTrackerEditOutcome {
        val key = normal(infoHash)
        return editTrackers(infoHash, 5_000L) { current ->
            val handle = handles[key] ?: return@editTrackers LocalTrackerEditOutcome.NOT_FOUND
            if (tierWitness(key, handle, current) != witness || current.none { it.second == tier })
                return@editTrackers LocalTrackerEditOutcome.CHANGED
            val previous = current.map { it.second }.filter { it < tier }.maxOrNull()
                ?: return@editTrackers LocalTrackerEditOutcome.CHANGED
            current.map { (address, old) ->
                address to when (old) {
                    tier -> previous
                    previous -> tier
                    else -> old
                }
            }.sortedBy { it.second }
        }
    }

    /** [plan] returns the whole new (url, tier) list, or a refusal; applied only on exact readback. */
    private fun editTrackers(
        infoHash: String, readbackTimeoutMs: Long, review: LocalTrackerEditReview? = null,
        plan: (List<Pair<String, Int>>) -> Any
    ): LocalTrackerEditOutcome =
        recorded(infoHash, TransferActionKind.TRACKERS, LocalTrackerEditOutcome::recorded) {
            editTrackersNow(infoHash, readbackTimeoutMs, review, plan)
        }

    private fun editTrackersNow(
        infoHash: String, readbackTimeoutMs: Long, review: LocalTrackerEditReview?,
        plan: (List<Pair<String, Int>>) -> Any
    ): LocalTrackerEditOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val proposed: List<Pair<String, Int>>
        val handle: TorrentHandle
        val owner: SourceRegistration
        try {
            synchronized(this) {
                if (!started) return LocalTrackerEditOutcome.NOT_FOUND
                handle = handles[key]?.takeIf { it.isValid } ?: return LocalTrackerEditOutcome.NOT_FOUND
                if (handle.torrentFile()?.takeIf { it.isValid }?.isPrivate != false) return LocalTrackerEditOutcome.PRIVATE
                val current = handle.trackerRoster()
                owner = sourceRegistration(key, handle) ?: return LocalTrackerEditOutcome.CHANGED
                @Suppress("UNCHECKED_CAST")
                proposed = when (val next = plan(current)) {
                    is LocalTrackerEditOutcome -> return next
                    else -> next as List<Pair<String, Int>>
                }
                // replace_trackers swaps lower-priority UDP with earlier HTTP(S) on the
                // same host. Do not submit an order we already know cannot survive.
                val earlierWebHosts = mutableSetOf<String>()
                for ((address, _) in proposed) {
                    val (scheme, host) = redactedTracker(address)
                    if (scheme == "http" || scheme == "https") earlierWebHosts += host
                    if (scheme == "udp" && host in earlierWebHosts && announcePolicy()?.preferUdp != false)
                        return LocalTrackerEditOutcome.UDP_ORDER
                }
                if (review != null) {
                    val full = review.identity
                    if (full != owner.native.identity || full.legacyLocator() != key || review.registration.isBlank() ||
                        review.place.isBlank() || current.size > 50 || !review.current() ||
                        current.mapIndexed { index, (url, tier) -> trackerToken(index, tier, url) }.sorted() != review.tokens.sorted())
                        return LocalTrackerEditOutcome.CHANGED
                    val row = (if (full.v2 == null) exactStatus(key) else exactStatus(full))
                        ?: return LocalTrackerEditOutcome.CHANGED
                    if (row.identityUnresolved || row.verifiedV2Identity != full.takeIf { it.v2 != null } ||
                        row.nativeReviewToken != review.registration || row.savePath != review.place ||
                        handle.savePath() != review.place || !review.current()) return LocalTrackerEditOutcome.CHANGED
                }
                handle.replaceTrackers(proposed.map { (address, tier) -> AnnounceEntry(address).also { it.tier(tier.toShort()) } })
            }
        } catch (_: Exception) { return LocalTrackerEditOutcome.UNCONFIRMED }
        if (!awaitSourceReadback(key, handle, owner, readbackTimeoutMs) { it.trackerRoster() == proposed })
            return LocalTrackerEditOutcome.UNCONFIRMED
        if (config.stateDirectory == null) return LocalTrackerEditOutcome.APPLIED
        val confirmed = saveAndVerifySources(handle, owner) { record ->
            val saved = record.savedTrackerRoster() ?: return@saveAndVerifySources false
            sameTrackerGroups(proposed, saved) &&
                handle.trackerRoster() == proposed
        }
        return if (confirmed) LocalTrackerEditOutcome.APPLIED
        else LocalTrackerEditOutcome.APPLIED_NOT_SAVED
    }

    /** Scheme and host only; anything unreadable is named, never echoed. */
    internal fun redactedTracker(url: String): Pair<String, String> = SourceAddresses.label(url)

    /**
     * O219: ask this running transfer's trackers to announce now. The native request keeps each
     * tracker's own minimum interval (no IGNORE_MIN_INTERVAL), so the announce may be sent later;
     * the readback shows it as requested until then. Each tracker is named by index: the pinned
     * binding's no-argument force_reannounce changes nothing. A person may ask at most once a
     * minute per transfer. A stopped transfer is not announced.
     */
    internal fun requestReannounce(infoHash: String, nowMs: Long = System.currentTimeMillis()): LocalTrackerRequestOutcome =
        recorded(infoHash, TransferActionKind.ANNOUNCE, LocalTrackerRequestOutcome::recorded) {
            requestReannounceNow(infoHash, nowMs)
        }

    private fun requestReannounceNow(infoHash: String, nowMs: Long): LocalTrackerRequestOutcome =
        manualTrackerRequest(infoHash, "announce", nowMs, needsRunning = true) { handle, count ->
            for (index in 0 until count) handle.forceReannounce(0, index)
        }

    /**
     * O219: ask each tracker (at most the first eight) for this transfer's swarm counts. A scrape
     * reports counts only; it does not announce this device and changes no transfer state.
     */
    internal fun requestScrape(infoHash: String, nowMs: Long = System.currentTimeMillis()): LocalTrackerRequestOutcome =
        manualTrackerRequest(infoHash, "scrape", nowMs, needsRunning = false) { handle, count ->
            for (index in 0 until count) handle.scrapeTracker(index)
        }

    /** Details shows only redacted hosts. Bind the actual tracker URLs and order
     * to the engine-salted tokens from that review before asking the native session. */
    @Synchronized
    internal fun requestReviewedTrackers(
        reviewed: LocalTransferStatus, tokens: List<String>, announce: Boolean, current: () -> Boolean
    ): LocalTrackerRequestOutcome? {
        if (reviewed.identityUnresolved || !reviewed.metadataKnown || reviewed.nativeReviewToken.isBlank() ||
            tokens.size !in 1..50 || !current()) return null
        val handle = handles[reviewed.infoHash] ?: return null
        val identity = sourceRegistration(reviewed.infoHash, handle)?.native?.identity ?: return null
        if (reviewed.verifiedV2Identity != identity.takeIf { it.v2 != null }) return null
        val row = (if (identity.v2 == null) exactStatus(reviewed.infoHash) else exactStatus(identity)) ?: return null
        if (row.nativeReviewToken != reviewed.nativeReviewToken || row.savePath != reviewed.savePath ||
            row.identityUnresolved || row.verifiedV2Identity != reviewed.verifiedV2Identity) return null
        // Compare in native order, including tier and index, before applying the request cap.
        val targets = handle.trackerRoster().take(50)
        if (targets.mapIndexed { i, (url, tier) -> trackerToken(i, tier, url) }.sorted() != tokens.sorted() ||
            targets.any { !nativeTrackerUrlAdmitted(it.first) } ||
            session.isPaused || effectiveStartHold() != null || !current()) return null
        return if (announce) requestReannounce(row.infoHash) else requestScrape(row.infoHash)
    }

    private fun manualTrackerRequest(
        infoHash: String, kind: String, nowMs: Long, needsRunning: Boolean, send: (TorrentHandle, Int) -> Unit
    ): LocalTrackerRequestOutcome {
        val key = normal(infoHash)
        synchronized(this) {
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return LocalTrackerRequestOutcome.NOT_FOUND
            if (pendingPeerNetworkReadback != null || proxyReadbackHeld) return LocalTrackerRequestOutcome.STOPPED
            val asked = if (needsRunning) 50 else 8
            val count = try { handle.trackerRoster().size.coerceAtMost(asked) } catch (_: Exception) { return LocalTrackerRequestOutcome.UNCONFIRMED }
            if (count == 0) return LocalTrackerRequestOutcome.NO_TRACKERS
            if (needsRunning) {
                val paused = try { session.isPaused || handle.withBasicNativeStatus { it.runFlags().paused } }
                    catch (_: Exception) { return LocalTrackerRequestOutcome.UNCONFIRMED }
                if (paused) return LocalTrackerRequestOutcome.STOPPED
            }
            // forceReannounce honors min_announce, but can move next_announce ahead of
            // a failure retry. Never shorten an observed backoff or silently send a subset.
            val backingOff = try {
                val now = System.currentTimeMillis()
                handle.withTrackers { all -> all.take(asked).any { tracker ->
                    tracker.endpoints().any { endpoint ->
                        endpoint.enabled() && listOf(endpoint.infohashV1(), endpoint.infohashV2()).any {
                            val slot = it.swig()
                            slot.fails > 0 && (slot.updating || slot.get_next_announce() > now)
                        }
                    }
                } }
            } catch (_: Exception) { return LocalTrackerRequestOutcome.UNCONFIRMED }
            if (backingOff) return LocalTrackerRequestOutcome.BACKOFF
            val slot = "$key/$kind"
            val last = manualTrackerRequests[slot]
            if (last != null && nowMs - last in 0 until MANUAL_TRACKER_REQUEST_SPACING_MS) return LocalTrackerRequestOutcome.TOO_SOON
            // Recorded before dispatch: a failed or uncertain send still spends the request.
            manualTrackerRequests[slot] = nowMs
            return try { send(handle, count); LocalTrackerRequestOutcome.REQUESTED }
            catch (_: Exception) { LocalTrackerRequestOutcome.UNCONFIRMED }
        }
    }

    /** Use this live registration's saved row, including on the Android database store. */
    @Synchronized
    internal fun savedV1ResumeForSnapshot(reviewed: LocalTransferStatus): ByteArray? {
        if (!reviewed.metadataKnown || reviewed.identityUnresolved || reviewed.verifiedV2Identity != null ||
            !registrationCurrent(reviewed)) return null
        val owner = readVerifiedInfohashes(reviewed.infoHash) ?: return null
        if (owner.identity.v1 != reviewed.infoHash || owner.identity.v2 != null ||
            owner.nativeRegistration != reviewed.nativeReviewToken) return null
        return try {
            resumeEvents?.current(reviewed.infoHash)?.takeIf { registrationCurrent(reviewed) }
        } catch (_: Exception) {
            null
        }
    }

    /** Read-only inspection. Cold admission can bind records, so never invoke it here. */
    @Synchronized
    internal fun recoveryRecord(reviewed: LocalVerifiedInfohashes): LocalRecoveryRecord? =
        withRecoveryEvidence(reviewed, accept = { true }) { evidence -> evidence.report() }

    @Synchronized
    internal fun stoppedRecoveryRates(owner: LocalFolderOwner): Pair<LocalTransferStatus, LocalRecoveryRates>? {
        if (owner.token.isBlank() || owner.place.isBlank()) return null
        return withRecoveryEvidence(LocalVerifiedInfohashes(owner.identity, owner.token), accept = { row ->
            row.savePath == owner.place && row.nativeReviewToken == owner.token && row.stopped &&
                !row.automaticallyManaged && !row.waitingForSlot && !row.stopsAfterCheck &&
                row.metadataKnown && !row.identityUnresolved && row.error == null &&
                (row.state == LocalTransferState.DOWNLOADING || row.state == LocalTransferState.FINISHED ||
                    row.state == LocalTransferState.SEEDING)
        }) { evidence ->
            if (evidence.layout?.verified == false || evidence.layout?.prior != null) null
            else evidence.row to evidence.rates()
        }
    }

    /** Keep the saved layout and native registration checks common to both projections. */
    private inline fun <T> withRecoveryEvidence(
        reviewed: LocalVerifiedInfohashes,
        accept: (LocalTransferStatus) -> Boolean,
        observe: (RecoveryEvidence) -> T?
    ): T? {
        val key = reviewed.identity.legacyLocator()
        val store = resumeEvents ?: return null
        return try {
            if (readVerifiedInfohashes(key) != reviewed) return null
            val row = status(key, readAvailability = false, readTrackers = false)?.takeIf(accept) ?: return null
            val bytes = store.current(key) ?: return null
            readNativeResume(bytes) { raw ->
                val params = AddTorrentParams(raw)
                val info = params.torrentInfo?.takeIf { it.isValid } ?: return null
                if (LocalResumeIdentity.read(info) != reviewed.identity ||
                    LocalResumeIdentity.read(params.infoHashes) != reviewed.identity ||
                    File(params.savePath) != File(row.savePath)) return null
                val layout = retainedLayout(LocalRetainedFileMap.Fields(bytes), params).getOrThrow()
                val retained = if (reviewed.identity.v2 == null) null else {
                    val original = (store as? LocalResumeDatabase)?.retainedMetainfo(key)
                    if (original == null) false else {
                        if (LocalResumeIdentity.verifyV2Definition(original, info)?.identity != reviewed.identity) return null
                        true
                    }
                }
                val handle = handles[key] ?: return null
                val result = observe(RecoveryEvidence(row, bytes.size, params, info, handle, layout, retained)) ?: return null
                if (readVerifiedInfohashes(key) != reviewed ||
                    status(key, readAvailability = false, readTrackers = false)?.takeIf(accept)?.savePath != row.savePath ||
                    store.current(key)?.contentEquals(bytes) != true) return null
                result
            }
        } catch (_: Exception) { null }
    }

    /** The borrowed resume objects are only usable within withRecoveryEvidence. */
    private class RecoveryEvidence(
        val row: LocalTransferStatus,
        private val savedBytes: Int,
        private val params: AddTorrentParams,
        private val info: TorrentInfo,
        private val handle: TorrentHandle,
        val layout: LocalRetainedFileMap.Record?,
        private val retainedV2: Boolean?
    ) {
        fun rates() = LocalRecoveryRates(
            LocalRateLimits(params.downloadLimit.coerceAtLeast(0), params.uploadLimit.coerceAtLeast(0)),
            LocalRateLimits(handle.downloadLimit.coerceAtLeast(0), handle.uploadLimit.coerceAtLeast(0)))

        fun report(): LocalRecoveryRecord {
            val have = params.swig().get_have_pieces()
            try {
                val count = info.numPieces()
                val claimed = if (savedPieceWidth(count, have.size(), have::get_bit)) have.count() else null
                val files by lazy { LocalNativePieceEvidence.fileLayout(info, count) }
                val difference = if (claimed == null || count !in 1..LocalVerifiedPieceMap.MAX_PIECES) null else {
                    handle.withVerifiedPieceStatus(count) { _, live ->
                        LocalPieceDifference.observe(count, have::get_bit, live::getBit) { files }
                    }
                }
                val partial = LocalSavedBlocks.read(params.swig(), have, info.totalSize(), info.pieceLength(), count) { files }
                val selection = LocalSavedSelection.describe(params, handle)
                return LocalRecoveryRecord(savedBytes, count, claimed, layout?.map?.size ?: 0,
                    layout?.verified == false, layout?.prior != null, retainedV2, selection, difference, rates(), partial)
            } finally {
                have.delete()
            }
        }
    }

    /** Read-only recovery evidence. Never authorize a switch or cleanup from the path alone. */
    @Synchronized
    internal fun savedFolderMatches(owner: LocalFolderOwner): Boolean? {
        val key = owner.identity.legacyLocator()
        val live = handles[key]?.let { fileRegistration(key, it) }
        require(owner.confirmsFileReadback(live, checkedPayloadReservations.isRebinding(key)))
        return withStoredResume(key) { saved ->
            val info = saved.torrentInfo ?: return@withStoredResume null
            if (!info.isValid || LocalResumeIdentity.read(info) != owner.identity ||
                LocalResumeIdentity.read(saved.infoHashes) != owner.identity ||
                !File(saved.savePath).isAbsolute) return@withStoredResume null
            saved.savePath == owner.place
        }
    }

    private inline fun <T> withStoredResume(key: String, observe: (AddTorrentParams) -> T?): T? {
        return try {
            val bytes = resumeEvents?.current(key) ?: return null
            readNativeResume(bytes) { observe(AddTorrentParams(it)) }
        } catch (_: Exception) { null }
    }

    /** Default save layout is distinct from a bound remapped payload. */
    private fun AddTorrentParams.hasDefaultBacking(): Boolean {
        if (swig().getPart_file_dir().isNotEmpty()) return false
        val renamed = swig().get_renamed_files()
        return try { renamed.isEmpty() } finally { renamed.delete() }
    }

    /** In-memory identity for reviewed file text; this check never calls native code. */
    internal fun fileCopyGeneration(infoHash: String): String? = nativeReviewTokens[normal(infoHash)]

    private fun fileRegistration(key: String, handle: TorrentHandle, observedInfo: TorrentInfo? = null): LocalFolderOwner? {
        if (!started || key in pendingVerifiedAdds || key in unresolvedVerifiedRestores ||
            handles[key] !== handle) return null
        val token = nativeReviewTokens[key]?.takeIf { it.isNotBlank() } ?: return null
        val info = observedInfo ?: handle.torrentFile() ?: return null
        val identity = info.withBorrowedHashes { observedIdentity(key, it) } ?: return null
        return LocalFolderOwner(identity, token, handle.savePath())
    }

    /** Files with progress and selection, or null if unknown or metadata is not yet known. */
    @Synchronized
    fun files(infoHash: String, limit: Int = TorrentMetainfoReader.MAX_FILES): List<LocalTransferFile>? {
        val handle = handles[normal(infoHash)] ?: return null
        if (!handle.isValid) return null
        val info = handle.torrentFile() ?: return null
        val storage = info.files()
        val registration = fileRegistration(normal(infoHash), handle)
        val progress = handle.fileProgress()
        val priorities = handle.filePriorities()
        // Pad files are internal alignment padding (BEP 47), never user content.
        return (0 until storage.numFiles()).asSequence().filter { !storage.padFileAt(it) }.take(limit).map { index ->
            LocalTransferFile(index, backingPath(normal(infoHash), storage, index), storage.fileSize(index),
                progress.getOrElse(index) { 0L },
                priorities.getOrNull(index)?.let { it != org.libtorrent4j.Priority.IGNORE } ?: true,
                priorities.getOrNull(index)?.swig()?.toInt() ?: 4, registration)
        }.toList()
    }

    /** Bounded paths and lengths for classification. No status, progress or priorities are materialized. */
    @Synchronized
    internal fun readFileGeometry(
        identity: TorrentIdentity, limit: Int, reviewed: LocalFolderOwner? = null
    ): List<LocalFileGeometry>? = synchronized(handles) {
        require(limit in 1..TorrentMetainfoReader.MAX_FILES)
        val key = identity.legacyLocator()
        val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
        val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
        val before = fileRegistration(key, handle, info) ?: return null
        if (before.identity != identity || reviewed != null && before != reviewed) return null
        val storage = info.files()
        val geometry = storage.mapNativePayload(limit) {
            LocalFileGeometry(backingPath(key, storage, it), storage.fileSize(it))
        } ?: return null
        geometry.takeIf { handle.isValid && fileRegistration(key, handle) == before }
    }

    /** Combined selection owns both digests. Never widen a stale v1 selection
     * to a newly bound hybrid, or accept a matching truncated v2 locator. */
    @Synchronized
    internal fun readSearchFiles(owner: TorrentIdentity, maxFiles: Int): List<LocalTransferFile>? {
        val key = owner.legacyLocator()
        val before = readVerifiedInfohashes(key)?.takeIf { it.identity == owner } ?: return null
        val files = readSearchFiles(key, maxFiles) ?: return null
        return files.takeIf { readVerifiedInfohashes(key) == before }
    }

    /** Explicit metadata search: refuse oversized native vectors before reading
     * priorities or progress. Padding is bounded too; never return a prefix. */
    @Synchronized
    internal fun readSearchFiles(infoHash: String, maxFiles: Int): List<LocalTransferFile>? {
        require(maxFiles in 1..TorrentMetainfoReader.MAX_FILES)
        val key = normal(infoHash)
        return synchronized(handles) {
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return@synchronized null
            val observed = readNativeFiles(key, handle, maxFiles, NativeFileRead.SEARCH) ?: return@synchronized null
            val after = handle.torrentFile()?.takeIf { it.isValid } ?: return@synchronized null
            if (handles[key] !== handle || !handle.isValid || identity(after) != key ||
                after.files().numFiles() != observed.values.size) null else observed.files
        }
    }

    private enum class NativeFileRead { PRIORITIES, SEARCH, VERIFIED }

    private data class NativeFileReadback(
        val files: List<LocalTransferFile>,
        val values: Array<Priority>
    )

    private fun LocalTransferStatus.usableVerifiedFileStatus(key: String): Boolean =
        infoHash == key && metadataKnown && error == null && nativeReviewToken.isNotBlank() && !stopsAfterCheck &&
            progressPpm in 0..1_000_000 && when (state) {
                LocalTransferState.DOWNLOADING, LocalTransferState.FINISHED, LocalTransferState.SEEDING -> true
                else -> false
            }

    /**
     * Exact registration and complete bounded native file inventory, with
     * PIECE_GRANULARITY counters only (hash-verified whole pieces, including
     * shared boundary pieces). Never use default block progress, missing
     * vector entries or a truncated inventory as evidence of readiness.
     * This is point-in-time native evidence, not cache flush, filesystem
     * stability, archive integrity or authorization to extract.
     * Tracker states and distributed availability belong to their own reads.
     */
    @Synchronized
    internal fun readVerifiedFileInventory(
        infoHash: String,
        maxFiles: Int = TorrentMetainfoReader.MAX_FILES,
        selectedIndex: Int? = null
    ): LocalVerifiedFileInventory? {
        require(maxFiles in 1..TorrentMetainfoReader.MAX_FILES)
        val key = normal(infoHash)
        return try {
            synchronized(handles) {
                val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
                val before = snapshot(key, handle, readTrackers = false, readAvailability = false)
                    ?.takeIf { it.usableVerifiedFileStatus(key) } ?: return null
                val observed = readNativeFiles(key, handle, maxFiles, NativeFileRead.VERIFIED,
                    projectIndex = selectedIndex) ?: return null
                val after = snapshot(key, handle, readTrackers = false, readAvailability = false)
                    ?.takeIf { it.usableVerifiedFileStatus(key) } ?: return null
                if (handles[key] !== handle || after.nativeReviewToken != before.nativeReviewToken ||
                    after.savePath != before.savePath) return null
                LocalVerifiedFileInventory(after, observed.files)
            }
        } catch (_: Exception) { null }
    }

    /** Independent bounded archive-piece read plan. No native
     * handle escapes and no skipped/padding backing is admitted. */
    @Synchronized
    internal fun readArchivePiecePlan(infoHash: String, token: String, place: String,
                                      selected: List<LocalTransferFile>,
                                      budget: LocalArchivePiecePlan.CaptureBudget =
                                          LocalArchivePiecePlan.CaptureBudget.MEMORY): LocalArchivePiecePlan? {
        if (token.isBlank() || place.isBlank() || selected.size !in 1..LocalArchivePiecePlan.MAX_SELECTED) return null
        return try {
            synchronized(handles) {
                val key = normal(infoHash)
                val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
                val before = readVerifiedFileInventory(key) ?: return null
                if (before.status.nativeReviewToken != token || before.status.savePath != place ||
                    !before.containsReviewedFiles(selected))
                    return null
                val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
                val owner = before.status.verifiedV2Identity
                if (!registrationCurrent(before.status) || LocalResumeIdentity.read(info) !=
                    (owner ?: TorrentIdentity(key, null))) return null
                val storage = info.files()
                val plan = handle.withVerifiedPieceStatus(info.numPieces()) { _, bits ->
                    if (owner != null) {
                        val bytes = (resumeEvents as? LocalResumeDatabase)?.retainedMetainfo(key) ?: return null
                        val definition = LocalResumeIdentity.verifyV2Definition(bytes, info) ?: return null
                        if (owner.legacyLocator() != key || definition.identity != owner) return null
                        LocalArchivePiecePlan.fromDefinition(selected, before.files, definition, budget) { index ->
                            !Thread.currentThread().isInterrupted && index < bits.size() && bits.getBit(index)
                        }
                    } else {
                        if (storage.numFiles() != before.files.size) return null
                        val layout = before.files.map { file ->
                            LocalArchivePiecePlan.Span(file.copy(doneBytes = 0L), storage.fileOffset(file.index))
                        }
                        LocalArchivePiecePlan.build(selected, layout, info.totalSize(),
                            info.pieceLength(), info.numPieces(), budget) { index ->
                            if (Thread.currentThread().isInterrupted || !bits.getBit(index)) null
                            else info.hashForPiece(index).toHex()
                        }
                    }
                } ?: return null
                val after = readVerifiedFileInventory(key) ?: return null
                if (handles[key] !== handle || after.status.nativeReviewToken != token ||
                    after.status.savePath != place || after.status.verifiedV2Identity != owner ||
                    !after.containsReviewedFiles(selected))
                    null else plan
            }
        } catch (_: Exception) { null }
    }

    /** Complete native file-priority observation for a portable snapshot. */
    @Synchronized
    internal fun readFilePriorities(infoHash: String, maxFiles: Int): List<LocalTransferFile>? {
        val key = normal(infoHash)
        val handle = handles[key]?.takeIf { it.isValid } ?: return null
        return readNativeFiles(key, handle, maxFiles)?.files
    }

    private fun readNativeFiles(
        key: String, handle: TorrentHandle, maxFiles: Int, read: NativeFileRead = NativeFileRead.PRIORITIES,
        selectedIndices: Set<Int>? = null,
        projectIndex: Int? = null
    ): NativeFileReadback? {
        val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
        if (identity(info) != key) return null
        val storage = info.files()
        val count = storage.numFiles()
        // Bound even the padded native vectors before retrieving priorities or progress.
        fun oversized(): NativeFileReadback? {
            if (read == NativeFileRead.SEARCH) throw io.github.gamesbyian.chunks.rpc.FileSearchLimitReached()
            return null
        }
        if (count > maxFiles * 2) return oversized()
        if (count < 1) return null
        val nativeIndices = 0 until count
        val content = if (selectedIndices == null) nativeIndices.filterNot(storage::padFileAt)
        else {
            // The raw native count already proves the content bound for ordinary rosters.
            // Only a larger, padded roster needs a whole-layout count.
            if (count > maxFiles && nativeIndices.count { !storage.padFileAt(it) } > maxFiles) return oversized()
            selectedIndices.filter { it in nativeIndices && !storage.padFileAt(it) }
        }
        if (content.size > maxFiles) return oversized()
        if (content.isEmpty() && (selectedIndices == null || nativeIndices.all(storage::padFileAt))) return null
        val priorities = handle.filePriorities()
        if (priorities.size != count || !handle.isValid) return null
        val registration = fileRegistration(key, handle)
        val progress = when (read) {
            NativeFileRead.PRIORITIES -> null
            NativeFileRead.SEARCH -> handle.fileProgress()
            NativeFileRead.VERIFIED -> handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
        }
        if (read != NativeFileRead.PRIORITIES && (progress == null || progress.size != count)) return null
        val verifiedPaths = if (read == NativeFileRead.VERIFIED) HashSet<String>(content.size) else null
        // A caller rechecking a selected file still needs the whole roster's
        // bounds, verified progress and unique paths. Only its row is retained.
        val files = buildList(if (projectIndex == null) content.size else 1) {
            for (index in content) {
                val priority = priorities[index].swig().toInt()
                val path = backingPath(key, storage, index)
                val bytes = storage.fileSize(index)
                val done = progress?.get(index) ?: 0L
                if (progress != null && (bytes < 0L || done !in 0..bytes || priority !in 0..7)) return null
                if (verifiedPaths != null && !verifiedPaths.add(path)) return null
                if (projectIndex == null || index == projectIndex)
                    add(LocalTransferFile(index, path, bytes, done, priority != 0, priority, registration))
            }
        }
        return NativeFileReadback(files, priorities)
    }

    @Synchronized
    internal fun readStoppedFilePriorities(
        infoHash: String, verifiedV2Identity: TorrentIdentity? = null
    ): LocalStoppedFilePriorityReview? =
        synchronized(handles) {
            val key = normal(infoHash)
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
            val priorities = readNativeFiles(key, handle, LocalStoppedFilePriorityReview.MAX_FILES)
                ?: return null
            readStoppedPriorityReview(key, handle, priorities.files, verifiedV2Identity)
        }

    /**
     * Libtorrent's native priority changes can open or flush .<best infohash>.parts.
     * Preserve the v1-only locator overload. For an exact BEP 52 owner also
     * exclude both possible 20-byte names and the native selected name.
     */
    private fun supportsSnapshotPriorityStorage(expected: TorrentIdentity, handle: TorrentHandle): Boolean {
        val names = handle.torrentFile()?.withBorrowedHashes { hashes ->
            if (LocalResumeIdentity.read(hashes) != expected) return false
            setOfNotNull(expected.v1, expected.v2?.take(40), hashes.best.toHex().lowercase(Locale.ROOT))
        } ?: return false
        return names.all { Files.notExists(File(handle.savePath(), ".$it.parts").toPath(), LinkOption.NOFOLLOW_LINKS) }
    }

    private fun hasDefaultSnapshotBacking(expected: TorrentIdentity, place: String): Boolean =
        withStoredResume(expected.legacyLocator()) { params ->
            val info = params.torrentInfo
            info != null && info.isValid && LocalResumeIdentity.read(info) == expected &&
                File(params.savePath).canonicalPath == place && params.hasDefaultBacking()
        } == true

    /** Check durable backing and stopped admission against the same file vector used by the caller. */
    private fun readStoppedPriorityReview(
        key: String, handle: TorrentHandle, files: List<LocalTransferFile>, verifiedV2Identity: TorrentIdentity?
    ): LocalStoppedFilePriorityReview? {
        val review = stoppedPriorityReview(key, handle, files) ?: return null
        if (verifiedV2Identity != null && (verifiedV2Identity.v2 == null ||
                verifiedV2Identity.legacyLocator() != key || readVerifiedInfohashes(key)?.identity != verifiedV2Identity))
            return null
        val identity = verifiedV2Identity ?: TorrentIdentity(key, null)
        if (!supportsSnapshotPriorityStorage(identity, handle) || !hasDefaultSnapshotBacking(identity, review.place))
            return null
        return review.copy(verifiedV2Identity = verifiedV2Identity)
    }

    private fun stoppedPriorityReview(
        key: String, handle: TorrentHandle, files: List<LocalTransferFile>
    ): LocalStoppedFilePriorityReview? {
        val status = handle.status(TorrentHandle.QUERY_NAME)
        val flags = status.flags()
        if (!status.hasMetadata() || awaitingMetadata.contains(key) ||
            startWhenMetadataArrives.contains(key) || stopAfterMagnetCheck[key] == handle ||
            !flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.PAUSED) ||
            flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.AUTO_MANAGED) ||
            flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.STOP_WHEN_READY) ||
            status.state() == TorrentStatus.State.CHECKING_FILES ||
            status.state() == TorrentStatus.State.CHECKING_RESUME_DATA ||
            status.errorCode()?.isError == true || storageFileErrors[key]?.first == handle)
            return null
        val root = File(handle.savePath())
        if (!root.isAbsolute || !Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val token = nativeReviewTokens[key]?.takeIf { it.isNotEmpty() } ?: return null
        return LocalStoppedFilePriorityReview(key, status.name(), root.canonicalPath, token, files)
    }

    /**
     * Update the complete content file vector once on an independently reviewed
     * stopped job. Keep native padding slots as observed. Refuse if the
     * registration, Place, layout or any previously reviewed priority changed.
     */
    internal fun applyStoppedFilePriorities(
        review: LocalStoppedFilePriorityReview,
        desiredByIndex: Map<Int, Int>,
        readbackTimeoutMs: Long = 5_000L
    ): LocalFileBatchOutcome = recorded(review.infoHash, TransferActionKind.FILE_PRIORITY, LocalFileBatchOutcome::recorded) {
        applyStoppedFilePrioritiesNow(review, desiredByIndex, readbackTimeoutMs)
    }

    private fun applyStoppedFilePrioritiesNow(
        review: LocalStoppedFilePriorityReview, desiredByIndex: Map<Int, Int>, readbackTimeoutMs: Long
    ): LocalFileBatchOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(review.infoHash)
        if (review.files.size !in 1..LocalStoppedFilePriorityReview.MAX_FILES ||
            desiredByIndex.size != review.files.size) return LocalFileBatchOutcome.STALE_REVIEW
        val desired = desiredByIndex.toMap()
        if (desired.keys != review.files.map { it.index }.toSet() ||
            desired.values.any { it !in setOf(0, 1, 4, 7) } ||
            review.files.any { it.priority == 0 && desired[it.index] != 0 })
            return LocalFileBatchOutcome.STALE_REVIEW
        val expected = review.copy(files = review.files.map { file ->
            val value = desired.getValue(file.index)
            file.copy(priority = value, wanted = value != 0)
        })
        val handle = synchronized(this) {
            synchronized(handles) {
                val candidate = handles[key]?.takeIf { started && it.isValid }
                    ?: return LocalFileBatchOutcome.NOT_FOUND
                val before = readNativeFiles(key, candidate, LocalStoppedFilePriorityReview.MAX_FILES)
                    ?: return LocalFileBatchOutcome.STALE_REVIEW
                if (before.files != review.files ||
                    readStoppedPriorityReview(key, candidate, before.files, review.verifiedV2Identity) != review)
                    return LocalFileBatchOutcome.STALE_REVIEW
                if (expected == review) return LocalFileBatchOutcome.UNCHANGED
                // Existing skipped files must stay skipped. Even while paused,
                // libtorrent can export their partfile pieces on re-selection.
                if (LocalPayloadCollisionSurvey.inspect(File(candidate.savePath()),
                        before.files.map { it.path }) is LocalPayloadCollisionSurvey.Result.Unknown ||
                    checkedPriorityMutationProblem(key, candidate) != null || shareModeHeld(key, candidate))
                    return LocalFileBatchOutcome.STALE_REVIEW

                for ((index, priority) in desired) {
                    before.values[index] = when (priority) {
                        0 -> Priority.IGNORE
                        1 -> Priority.LOW
                        4 -> Priority.DEFAULT
                        else -> Priority.TOP_PRIORITY
                    }
                }
                try { candidate.prioritizeFiles(before.values) }
                catch (_: Exception) { return LocalFileBatchOutcome.UNCERTAIN }
                candidate
            }
        }
        val deadline = System.nanoTime() + readbackTimeoutMs * 1_000_000L
        fun observed(): LocalStoppedFilePriorityReview? =
            runCatching { readStoppedFilePriorities(key, review.verifiedV2Identity) }.getOrNull()
        while (true) {
            val current = observed()
            if (current == expected) break
            if (current?.registration != review.registration || current.place != review.place ||
                System.nanoTime() >= deadline) return LocalFileBatchOutcome.UNCERTAIN
            try { Thread.sleep(25) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return LocalFileBatchOutcome.UNCERTAIN
            }
        }
        // Match the exact durable native snapshot as well as the full live
        // vector. Unknown persistence is a separate failure to verify.
        if (!runCatching { saveResumeDataFor(key, 3_000L, handle) }.getOrDefault(false))
            return LocalFileBatchOutcome.UNCERTAIN
        return if (savedStoppedPrioritiesMatch(key, expected) && observed() == expected)
            LocalFileBatchOutcome.VERIFIED else LocalFileBatchOutcome.UNCERTAIN
    }

    /** One stopped save for the complete Add edit, never a checkpoint per file. */
    internal fun checkpointAddChoices(added: LocalTransferStatus, changes: Map<Int, Int>): Boolean {
        val key = added.infoHash
        val owner = LocalFolderOwner(added.verifiedV2Identity ?: TorrentIdentity(key, null),
            added.nativeReviewToken, added.savePath)
        fun current(): List<LocalTransferFile>? = synchronized(this) {
            if (!registrationStillStopped(added)) return null
            readFilePriorities(key, TorrentMetainfoReader.MAX_FILES)?.takeIf { files ->
                files.all { it.registration == owner } &&
                    files.associate { it.index to it.priority }.entries.containsAll(changes.entries)
            }
        }
        val expected = current() ?: return false
        if (config.stateDirectory == null) return true
        if (!saveReviewedStop(added, beforeSave = { current() == expected })) return false
        val review = LocalStoppedFilePriorityReview(key, added.name, File(added.savePath).canonicalPath,
            owner.token, expected, added.verifiedV2Identity)
        return savedStoppedPrioritiesMatch(key, review) && current() == expected
    }

    private fun savedStoppedPrioritiesMatch(key: String, expected: LocalStoppedFilePriorityReview): Boolean =
        withStoredResume(key) { persisted ->
            val priorities = persisted.filePriorities()
            val info = persisted.torrentInfo
            val flags = persisted.getFlags()
            info != null && info.isValid && persisted.hasDefaultBacking() &&
                LocalResumeIdentity.read(info) == (expected.verifiedV2Identity ?: TorrentIdentity(key, null)) &&
                flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.PAUSED) &&
                !flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.AUTO_MANAGED) &&
                File(persisted.savePath).canonicalPath == expected.place &&
                expected.files.all { priorities.getOrNull(it.index)?.swig()?.toInt() == it.priority }
        } == true

    /**
     * Select or skip one file. libtorrent applies priorities asynchronously, so
     * the result is VERIFIED only once readback shows the requested selection.
     * Skipping never deletes bytes already written.
     */
    /** Reject unsupported native path targets before priority-driven writes. */
    /** File-priority changes can move bytes into or out of the part file, including on Skip. */
    private fun layoutPriorityHold(key: String, handle: TorrentHandle): String? {
        layouts.problem(key)?.let { return it }
        if (renameJournal?.present(key) == true) return UNRESOLVED_RENAME
        val record = layouts[key] ?: return null
        if (!record.verified || record.prior != null) return layouts.needsCheck
        return if (mappedFilesIntact(File(handle.savePath()), record)) null else layouts.filesChanged
    }

    private fun checkedPriorityMutationProblem(key: String, handle: TorrentHandle): String? {
        layoutPriorityHold(key, handle)?.let { return it }
        if (unresolvedVerifiedRestores.isNotEmpty()) return UNRESOLVED_VERIFIED_BACKING
        if (checkedPayloadReservations.isRebinding(key)) return tr("engine.local_torrent_engine.the_transfer_has_an_unconfirmed_folder_change",
            "The transfer has an unconfirmed folder change")
        if (!checkedPayloadReservations.hasReservation(key) ||
            checkedFirstStarts.containsKey(key)) return null
        val problem = inspectCheckedRestartCollision(key, handle)
        if (problem != null) checkedStartProblems[key] = problem
        else checkedStartProblems.remove(key)
        return problem
    }

    /** RESET_SAVE_PATH can move the same native handle. Sample under the rebind lock. */
    @Synchronized
    private fun reviewedPriorities(key: String, handle: TorrentHandle, owner: LocalFolderOwner): Array<Priority>? =
        try {
            if (handles[key] !== handle || !handle.isValid || checkedPayloadReservations.isRebinding(key)) null
            else handle.filePriorities()?.takeIf {
                owner.confirmsFileReadback(fileRegistration(key, handle), checkedPayloadReservations.isRebinding(key))
            }
        } catch (_: Exception) { null }

    /** Wait on one exact file registration without holding the engine monitor between observations. */
    private fun settleManualPriorities(
        key: String, handle: TorrentHandle, owner: LocalFolderOwner, timeoutMs: Long,
        checkpoint: Boolean, verifyLayout: (() -> Boolean)? = null, matches: (Array<Priority>) -> Boolean
    ): LocalFileBatchOutcome {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val actual = reviewedPriorities(key, handle, owner) ?: return LocalFileBatchOutcome.UNCERTAIN
            if (matches(actual)) {
                if (verifyLayout?.invoke() == false) return LocalFileBatchOutcome.UNCERTAIN
                return confirmManualPriorities(key, handle, owner, actual, checkpoint)
            }
            if (System.nanoTime() >= deadline) return LocalFileBatchOutcome.UNCERTAIN
            try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return LocalFileBatchOutcome.UNCERTAIN
            }
        }
    }

    // Interactive edits settle once per gesture. Add and portable batches own
    // their own boundaries, so a multi-file operation need not save per JNI call.
    private fun confirmManualPriorities(key: String, handle: TorrentHandle, owner: LocalFolderOwner,
                                        observed: Array<Priority>, checkpoint: Boolean): LocalFileBatchOutcome {
        if (!checkpoint || config.stateDirectory == null) return LocalFileBatchOutcome.VERIFIED
        fun unchanged() = reviewedPriorities(key, handle, owner)?.contentEquals(observed) == true
        val durable = try {
            if (!saveResumeDataFor(key, 3_000, handle, beforeSave = ::unchanged)) return LocalFileBatchOutcome.UNCERTAIN
            withStoredResume(key) { saved ->
                val info = saved.torrentInfo ?: return@withStoredResume false
                val files = info.files()
                val priorities = saved.filePriorities()
                LocalResumeIdentity.read(info) == owner.identity && LocalResumeIdentity.read(saved.infoHashes) == owner.identity &&
                    File(saved.savePath) == File(owner.place) && !saved.flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.SHARE_MODE) &&
                    priorities.size == observed.size && files.numFiles() == observed.size &&
                    observed.indices.all { files.padFileAt(it) || priorities[it] == observed[it] } && unchanged()
            } == true
        } catch (_: Exception) { false }
        return if (durable) LocalFileBatchOutcome.VERIFIED else LocalFileBatchOutcome.UNCERTAIN
    }

    // Registration stamps only. Inventory polling must never open a record. Zero means
    // a record was present but unreadable, so completion cannot be established.
    private val shareRecovery = ConcurrentHashMap<String, Long>()
    private fun shareRecoveryPending(key: String, status: TorrentStatus) =
        shareRecovery[key]?.let { it == 0L || it == status.addedTime() } == true

    /** O217: original file choices recorded before share mode; null without an engine state directory. */
    private val shareModeRecords: LocalShareModeRecords? = config.stateDirectory?.let {
        LocalShareModeRecords(File(it.parentFile ?: it, it.name + "-share-mode"))
    }

    /** O217: share mode is set or a pre-entry record exists; file priorities then stay unchanged. */
    private fun shareModeHeld(key: String, handle: TorrentHandle): Boolean = try {
        val records = shareModeRecords
        handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { observed ->
            observed.runFlags().shareMode || records != null && shareRecordHolds(records, key, observed.addedTime())
        }
    } catch (_: Exception) { true }

    /** Unreadable current choices hold the job. A readable prior registration does not. */
    private fun shareRecordHolds(records: LocalShareModeRecords, key: String, added: Long): Boolean {
        if (!records.present(key)) return false
        val record = records.read(key) ?: return true
        return record.added == added
    }

    /** The record for this exact native registration (same libtorrent added time), or null. */
    private fun currentShareRecord(key: String, added: Long): LocalShareModeRecords.Record? =
        shareModeRecords?.read(key)?.takeIf { it.added == added }

    /** O217: native share flag (fresh) and whether the original choices are recorded; null when unknown. */
    internal fun shareMode(infoHash: String): LocalShareModeStatus? = try {
        val key = normal(infoHash)
        synchronized(this) {
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
            handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { observed ->
                LocalShareModeStatus(observed.runFlags().shareMode,
                    currentShareRecord(key, observed.addedTime()) != null, shareModeRecords != null)
            }
        }
    } catch (_: Exception) { null }

    /**
     * O217: put one exact stopped transfer into native share mode. Its every file priority, full
     * identity and Place are first written durably; only then is the flag set, read back fresh and
     * confirmed in the exact saved resume data. libtorrent then ignores the file choices and fetches
     * only pieces it can pass on; the transfer may never complete. Refused while running, before
     * metadata, during a folder change or when choices cannot be recorded.
     */
    internal fun enterShareMode(reviewed: LocalTransferStatus, readbackTimeoutMs: Long = 5_000L): LocalShareModeOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val records = shareModeRecords ?: return LocalShareModeOutcome.UNAVAILABLE
        val key = reviewed.infoHash
        val handle: TorrentHandle
        val owner: SourceRegistration
        try {
            synchronized(this) {
                handle = handles[key]?.takeIf { started && it.isValid } ?: return LocalShareModeOutcome.NOT_FOUND
                if (!registrationCurrent(reviewed, requireStopped = true)) return LocalShareModeOutcome.NOT_STOPPED
                if (!reviewed.metadataKnown || reviewed.identityUnresolved || reviewed.automaticallyManaged ||
                    checkedPayloadReservations.isRebinding(key)) return LocalShareModeOutcome.CHANGED
                if (shareModeHeld(key, handle) || layoutPriorityHold(key, handle) != null) return LocalShareModeOutcome.CHANGED
                owner = sourceRegistration(key, handle) ?: return LocalShareModeOutcome.CHANGED
                if (owner.native.place != reviewed.savePath) return LocalShareModeOutcome.CHANGED
                val priorities = handle.filePriorities().map { it.swig().toInt() }
                val count = handle.torrentFile()?.files()?.numFiles() ?: return LocalShareModeOutcome.CHANGED
                if (priorities.size != count) return LocalShareModeOutcome.CHANGED
                val added = handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { it.addedTime() }
                if (added <= 0L) return LocalShareModeOutcome.CHANGED
                val record = LocalShareModeRecords.Record(owner.native.identity, owner.native.place, priorities, added)
                if (!records.write(key, record)) {
                    if (records.present(key)) shareRecovery[key] = records.read(key)?.added ?: 0L
                    return LocalShareModeOutcome.UNAVAILABLE
                }
                shareRecovery[key] = added
                handle.setFlags(org.libtorrent4j.TorrentFlags.SHARE_MODE)
            }
        } catch (_: Exception) { return LocalShareModeOutcome.UNCERTAIN }
        if (!awaitShareState(key, handle, owner, true, readbackTimeoutMs)) return LocalShareModeOutcome.UNCERTAIN
        val saved = config.stateDirectory == null || saveAndVerifySources(handle, owner) {
            it.flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.SHARE_MODE)
        }
        return if (saved) LocalShareModeOutcome.ENTERED else LocalShareModeOutcome.UNCERTAIN
    }

    /**
     * O217: leave share mode for one exact stopped transfer: the recorded choices are applied, the
     * flag is cleared, both read back fresh and in the exact saved resume data, and only then is the
     * record removed. Safe to repeat after an interruption; refused without a matching record.
     */
    internal fun exitShareMode(reviewed: LocalTransferStatus, readbackTimeoutMs: Long = 5_000L): LocalShareModeOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val records = shareModeRecords ?: return LocalShareModeOutcome.UNAVAILABLE
        val key = reviewed.infoHash
        val handle: TorrentHandle
        val owner: SourceRegistration
        val record: LocalShareModeRecords.Record
        try {
            synchronized(this) {
                handle = handles[key]?.takeIf { started && it.isValid } ?: return LocalShareModeOutcome.NOT_FOUND
                if (!registrationCurrent(reviewed, requireStopped = true)) return LocalShareModeOutcome.NOT_STOPPED
                if (checkedPayloadReservations.isRebinding(key)) return LocalShareModeOutcome.CHANGED
                owner = sourceRegistration(key, handle) ?: return LocalShareModeOutcome.CHANGED
                val added = handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { it.addedTime() }
                record = currentShareRecord(key, added) ?: return LocalShareModeOutcome.NO_RECORD
                if (record.identity != owner.native.identity || record.place != owner.native.place ||
                    record.priorities.size != handle.torrentFile()?.files()?.numFiles())
                    return LocalShareModeOutcome.CHANGED
                handle.unsetFlags(org.libtorrent4j.TorrentFlags.SHARE_MODE)
                handle.prioritizeFiles(record.priorities.map { Priority.fromSwig(it) }.toTypedArray())
            }
        } catch (_: Exception) { return LocalShareModeOutcome.UNCERTAIN }
        if (!awaitShareState(key, handle, owner, false, readbackTimeoutMs, record.priorities))
            return LocalShareModeOutcome.UNCERTAIN
        val saved = config.stateDirectory == null || saveAndVerifySources(handle, owner) { params ->
            !params.flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.SHARE_MODE) &&
                sharePrioritiesMatch(params.filePriorities(), record.priorities)
        }
        if (!saved) return LocalShareModeOutcome.UNCERTAIN
        synchronized(this) {
            if (!registrationStillStopped(reviewed) || handles[key] !== handle ||
                handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { it.addedTime() } != record.added ||
                !records.delete(key, record)) return LocalShareModeOutcome.UNCERTAIN
            shareRecovery.remove(key)
        }
        return LocalShareModeOutcome.EXITED
    }

    /**
     * O217: turn off share mode that has no record of earlier choices (set outside Chunks or before
     * records existed). The flag is cleared and confirmed live and saved; file choices stay as they
     * are now, for the person to review. Refused when a current record exists: use [exitShareMode].
     */
    internal fun clearUnrecordedShareMode(reviewed: LocalTransferStatus, readbackTimeoutMs: Long = 5_000L): LocalShareModeOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = reviewed.infoHash
        val handle: TorrentHandle
        val owner: SourceRegistration
        try {
            synchronized(this) {
                handle = handles[key]?.takeIf { started && it.isValid } ?: return LocalShareModeOutcome.NOT_FOUND
                if (!registrationCurrent(reviewed, requireStopped = true)) return LocalShareModeOutcome.NOT_STOPPED
                owner = sourceRegistration(key, handle) ?: return LocalShareModeOutcome.CHANGED
                val records = shareModeRecords
                if (records != null) {
                    val added = handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { it.addedTime() }
                    if (shareRecordHolds(records, key, added)) return LocalShareModeOutcome.CHANGED
                }
                handle.unsetFlags(org.libtorrent4j.TorrentFlags.SHARE_MODE)
            }
        } catch (_: Exception) { return LocalShareModeOutcome.UNCERTAIN }
        if (!awaitShareState(key, handle, owner, false, readbackTimeoutMs)) return LocalShareModeOutcome.UNCERTAIN
        val saved = config.stateDirectory == null || saveAndVerifySources(handle, owner) {
            !it.flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.SHARE_MODE)
        }
        if (!saved) return LocalShareModeOutcome.UNCERTAIN
        // Keep older registrations intact. The next explicit entry can archive a valid stale record.
        return LocalShareModeOutcome.CLEARED
    }

    private fun awaitShareState(
        key: String, handle: TorrentHandle, owner: SourceRegistration, on: Boolean, timeoutMs: Long,
        priorities: List<Int>? = null
    ): Boolean = awaitSourceReadback(key, handle, owner, timeoutMs) {
        val observed = it.withOwnedStatus(TorrentHandle.QUERY_NAME) { status -> status.runFlags().shareMode }
        observed == on && (priorities == null || sharePrioritiesMatch(it.filePriorities(), priorities))
    }

    private fun sharePrioritiesMatch(actual: Array<out Priority>?, expected: List<Int>): Boolean =
        actual != null && actual.size == expected.size && actual.indices.all { actual[it].swig().toInt() == expected[it] }

    internal fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean): LocalCommandOutcome =
        when (setFilesWantedBatch(infoHash, listOf(reviewed), wanted, checkpoint = true)) {
            LocalFileBatchOutcome.VERIFIED, LocalFileBatchOutcome.UNCHANGED -> LocalCommandOutcome.VERIFIED
            LocalFileBatchOutcome.STALE_REVIEW -> LocalCommandOutcome.REFUSED
            LocalFileBatchOutcome.NOT_FOUND -> LocalCommandOutcome.NOT_FOUND
            LocalFileBatchOutcome.UNCERTAIN -> LocalCommandOutcome.UNCERTAIN
        }

    /** The shared client accepts only v1 keys. Commit one native vector including untouched padding. */
    /** [verified] names an exact v2 or hybrid job; without it only a v1 job is changed. */
    internal fun applyClientPriorities(
        infoHash: String, reviewed: List<LocalTransferFile>, changes: Map<Int, Int>, verified: TorrentIdentity? = null
    ): LocalFileBatchOutcome = applyPriorityVector(infoHash, reviewed, changes, null, verified)

    /** Add owns the final stopped checkpoint. Its second phase changes only already wanted files. */
    internal fun applyAddedPriorities(
        added: LocalTransferStatus, reviewed: List<LocalTransferFile>, levels: Map<Int, Int>
    ): LocalFileBatchOutcome {
        val byIndex = reviewed.associateBy { it.index }
        if (levels.any { (index, level) -> byIndex[index]?.wanted != true || level !in setOf(1, 4, 7) })
            return LocalFileBatchOutcome.STALE_REVIEW
        return applyPriorityVector(added.infoHash, reviewed, levels, added)
    }

    private fun applyPriorityVector(
        infoHash: String, reviewed: List<LocalTransferFile>, changes: Map<Int, Int>, added: LocalTransferStatus?,
        verified: TorrentIdentity? = added?.verifiedV2Identity
    ): LocalFileBatchOutcome =
        recorded(infoHash, TransferActionKind.FILE_PRIORITY, LocalFileBatchOutcome::recorded) {
            applyPriorityVectorNow(infoHash, reviewed, changes, added, verified)
        }

    private fun applyPriorityVectorNow(
        infoHash: String, reviewed: List<LocalTransferFile>, changes: Map<Int, Int>, added: LocalTransferStatus?,
        verified: TorrentIdentity?
    ): LocalFileBatchOutcome {
        val key = normal(infoHash)
        val stale = LocalFileBatchOutcome.STALE_REVIEW
        val owner = reviewed.firstOrNull()?.registration ?: return stale
        if (owner.identity != (verified ?: TorrentIdentity(key, null)) || owner.identity.legacyLocator() != key) return stale
        val handle: TorrentHandle
        val desired: Array<Priority>
        synchronized(this) {
            handle = handles[key]?.takeIf { it.isValid } ?: return LocalFileBatchOutcome.NOT_FOUND
            if (added != null && (!registrationStillStopped(added) ||
                owner.token != added.nativeReviewToken || owner.place != added.savePath)) return stale
            val current = readNativeFiles(key, handle, TorrentMetainfoReader.MAX_FILES) ?: return stale
            if (!current.files.samePriorityRoster(reviewed) ||
                changes.keys.any { index -> current.files.binarySearchBy(index, selector = LocalTransferFile::index) < 0 } ||
                checkedPayloadReservations.isRebinding(key)) return stale
            if (changes.isEmpty()) return LocalFileBatchOutcome.UNCHANGED
            if (shareModeHeld(key, handle)) return stale
            val hold = if (changes.values.any { it != 0 }) checkedPriorityMutationProblem(key, handle)
                else layoutPriorityHold(key, handle)
            if (hold != null) return stale
            desired = current.values.copyOf()
            for ((index, value) in changes) desired[index] = when (value) {
                0 -> Priority.IGNORE
                1 -> Priority.LOW
                4 -> Priority.DEFAULT
                7 -> Priority.TOP_PRIORITY
                else -> return stale
            }
            if (reviewedPriorities(key, handle, owner)?.contentEquals(current.values) != true) return stale
            try { handle.prioritizeFiles(desired) }
            catch (_: Exception) { return LocalFileBatchOutcome.UNCERTAIN }
        }
        return settleManualPriorities(key, handle, owner, 5_000L, checkpoint = added == null) { actual ->
            // libtorrent normalizes virtual pad priorities on first submission.
            actual.size == desired.size && reviewed.all { actual[it.index] == desired[it.index] }
        }
    }

    /**
     * Change one already-selected file's native piece scheduling priority.
     * The full reviewed file identity, existing priority and enabled selection
     * must still match before ANY write. No file is implicitly unskipped.
     * Readback uncertainty is surfaced, never blindly retried or rolled back.
     */
    internal fun setFilePriority(
        infoHash: String,
        reviewed: LocalTransferFile,
        requestedPriority: Int,
        readbackTimeoutMs: Long = 5_000L,
        registration: LocalTransferStatus? = null,
        checkpoint: Boolean = false
    ): LocalFileBatchOutcome =
        recorded(infoHash, TransferActionKind.FILE_PRIORITY, LocalFileBatchOutcome::recorded) {
            setFilePriorityNow(infoHash, reviewed, requestedPriority, readbackTimeoutMs, registration, checkpoint)
        }

    private fun setFilePriorityNow(
        infoHash: String, reviewed: LocalTransferFile, requestedPriority: Int, readbackTimeoutMs: Long,
        registration: LocalTransferStatus?, checkpoint: Boolean
    ): LocalFileBatchOutcome {
        require(requestedPriority in setOf(1, 4, 7)) {
            tr("engine.local_torrent_engine.only_explicit_low_normal_and_high_native",
                "Only explicit Low, Normal and High native priorities are supported")
        }
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val owner = reviewed.registration ?: return LocalFileBatchOutcome.STALE_REVIEW
        val dispatched: TorrentHandle
        synchronized(this) {
            val handle = handles[key]?.takeIf { it.isValid }
                ?: return LocalFileBatchOutcome.NOT_FOUND
            if (registration != null && (registration.infoHash != key || !registrationStillStopped(registration))) return LocalFileBatchOutcome.STALE_REVIEW
            val actual = readNativeFiles(key, handle, TorrentMetainfoReader.MAX_FILES,
                selectedIndices = setOf(reviewed.index))?.files?.singleOrNull()
                ?: return LocalFileBatchOutcome.STALE_REVIEW
            if (owner != actual.registration ||
                !reviewed.wanted || !actual.wanted ||
                actual.path != reviewed.path ||
                actual.sizeBytes != reviewed.sizeBytes ||
                actual.priority != reviewed.priority)
                return LocalFileBatchOutcome.STALE_REVIEW
            if (actual.priority == requestedPriority)
                return LocalFileBatchOutcome.UNCHANGED
            if (checkedPriorityMutationProblem(key, handle) != null || shareModeHeld(key, handle))
                return LocalFileBatchOutcome.STALE_REVIEW
            dispatched = handle
            val priority = when (requestedPriority) {
                1 -> org.libtorrent4j.Priority.LOW
                4 -> org.libtorrent4j.Priority.DEFAULT
                else -> org.libtorrent4j.Priority.TOP_PRIORITY
            }
            try {
                if (checkpoint) {
                    // set_file_priority can persist only a prefix ending at this index.
                    // Submit the complete vector so every later default is explicit on disk.
                    val values = reviewedPriorities(key, handle, owner) ?: return LocalFileBatchOutcome.STALE_REVIEW
                    if (values.getOrNull(reviewed.index)?.swig()?.toInt() != actual.priority)
                        return LocalFileBatchOutcome.STALE_REVIEW
                    values[reviewed.index] = priority
                    handle.prioritizeFiles(values)
                } else handle.filePriority(reviewed.index, priority)
            }
            catch (_: Exception) { return LocalFileBatchOutcome.UNCERTAIN }
        }
        return settleManualPriorities(key, dispatched, owner, readbackTimeoutMs, checkpoint) { priorities ->
            priorities.getOrNull(reviewed.index)?.swig()?.toInt() == requestedPriority
        }
    }

    /**
     * One Finish in Order observation. Completion counts only pieces that
     * passed their hash check (piece granularity), never written-but-unverified
     * blocks. A file is [FinishInOrderPlanner.Observed.blocked] only on positive
     * evidence: the torrent is running with a non-empty peer availability map
     * and some still-missing piece of that file is held by no connected peer.
     */
    internal fun observeFinishInOrder(infoHash: String): List<FinishInOrderPlanner.Observed>? {
        val key = normal(infoHash)
        synchronized(this) {
            val handle = handles[key]?.takeIf { it.isValid } ?: return null
            val current = readNativeFiles(key, handle, TorrentMetainfoReader.MAX_FILES)?.files ?: return null
            val info = handle.torrentFile() ?: return null
            val storage = info.files()
            val verified = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
            val status = handle.status()
            // With no connected peer every missing piece reads as zero: that is
            // "no peers", not evidence that one particular file is starved.
            val evidence = !status.flags().hasNativeFlag(org.libtorrent4j.TorrentFlags.PAUSED) &&
                status.numPeers() > 0
            val availability = if (evidence) handle.pieceAvailability() else IntArray(0)
            val pieceLength = info.pieceLength().toLong()
            return current.map { file ->
                val done = verified.getOrElse(file.index) { 0L }
                val blocked = availability.isNotEmpty() && pieceLength > 0 &&
                    file.sizeBytes > 0 && done < file.sizeBytes && run {
                        val offset = storage.fileOffset(file.index)
                        val first = (offset / pieceLength).toInt()
                        val last = ((offset + file.sizeBytes - 1) / pieceLength).toInt()
                        (first..last).any { piece ->
                            piece < availability.size && availability[piece] == 0 &&
                                !handle.havePiece(piece)
                        }
                    }
                FinishInOrderPlanner.Observed(file, done, blocked)
            }
        }
    }

    /** Reconcile an already visible journal without dispatching another priority change. */
    internal fun confirmRecoveredOrder(row: LocalTransferStatus, observed: List<LocalTransferFile>): Boolean {
        val key = row.infoHash
        val owner = observed.firstOrNull()?.registration ?: return false
        val handle: TorrentHandle
        val priorities: Array<Priority>
        synchronized(this) {
            if (!registrationCurrent(row) || row.selectionHeld || magnetSelectOnly.containsKey(key) ||
                deferredStartNotices[key]?.selection == true) return false
            handle = handles[key] ?: return false
            val current = readNativeFiles(key, handle, TorrentMetainfoReader.MAX_FILES) ?: return false
            if (!current.files.samePriorityRoster(observed)) return false
            priorities = current.values
        }
        return confirmManualPriorities(key, handle, owner, priorities, true) == LocalFileBatchOutcome.VERIFIED
    }

    /**
     * Apply one rolling Finish in Order batch. Every change's file identity
     * (as reviewed in [record]), selection and *expected* current priority
     * must match a fresh observation before the first JNI write. Skipped files
     * are never targeted. Partial readback is UNCERTAIN and never retried.
     */
    internal fun applyFinishInOrder(
        infoHash: String,
        record: FinishInOrderRecord,
        changes: List<FinishInOrderPlanner.Change>,
        readbackTimeoutMs: Long = 5_000L,
        registration: LocalTransferStatus? = null
    ): LocalFileBatchOutcome =
        recorded(infoHash, TransferActionKind.FILE_PRIORITY, LocalFileBatchOutcome::recorded) {
            applyFinishInOrderNow(infoHash, record, changes, readbackTimeoutMs, registration)
        }

    private fun applyFinishInOrderNow(
        infoHash: String, record: FinishInOrderRecord, changes: List<FinishInOrderPlanner.Change>,
        readbackTimeoutMs: Long, registration: LocalTransferStatus?
    ): LocalFileBatchOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        if (changes.isEmpty()) return LocalFileBatchOutcome.UNCHANGED
        val key = normal(infoHash)
        val reviewed = record.policy.order.associateBy { it.index }
        fun matches(rows: List<LocalTransferFile>, byIndex: Map<Int, LocalTransferFile>): Boolean =
            rows.size == byIndex.size && reviewed.values.all { expected ->
                val file = byIndex[expected.index]
                file != null && file.path == expected.path && file.sizeBytes == expected.sizeBytes
            }
        val submitted: TorrentHandle
        val desired: Array<Priority>
        val owner: LocalFolderOwner
        val contentIndices: IntArray
        synchronized(this) {
            if (magnetSelectOnly.containsKey(key) || deferredStartNotices[key]?.selection == true)
                return LocalFileBatchOutcome.STALE_REVIEW
            if (registration != null && (registration.infoHash != key || !registrationCurrent(registration)))
                return LocalFileBatchOutcome.STALE_REVIEW
            val handle = handles[key]?.takeIf { it.isValid }
                ?: return LocalFileBatchOutcome.NOT_FOUND
            val current = readNativeFiles(key, handle, TorrentMetainfoReader.MAX_FILES)?.files
                ?: return LocalFileBatchOutcome.STALE_REVIEW
            val byIndex = current.associateBy { it.index }
            if (!matches(current, byIndex) || changes.size > FinishInOrderPlanner.MAX_FILES ||
                changes.map { it.index }.toSet().size != changes.size ||
                changes.any { change ->
                    val fresh = byIndex[change.index]
                    val identity = reviewed[change.index]
                    fresh == null || identity == null || !fresh.wanted ||
                        fresh.path != identity.path || fresh.sizeBytes != identity.sizeBytes ||
                        fresh.priority != change.expectedPriority ||
                        change.requestedPriority !in setOf(FinishInOrderPlanner.LOW,
                            FinishInOrderPlanner.NORMAL, FinishInOrderPlanner.HIGH)
                }) return LocalFileBatchOutcome.STALE_REVIEW
            // Finish in Order is an independent native filePriority writer.
            // Recheck destination path containment before priority-driven writes;
            // a completed read-only planner is not authorization to escape it.
            if (checkedPriorityMutationProblem(key, handle) != null || shareModeHeld(key, handle))
                return LocalFileBatchOutcome.STALE_REVIEW
            submitted = handle
            owner = fileRegistration(key, handle) ?: return LocalFileBatchOutcome.STALE_REVIEW
            contentIndices = IntArray(current.size) { current[it].index }
            try {
                desired = handle.filePriorities()
                if (current.any { desired.getOrNull(it.index)?.swig()?.toInt() != it.priority })
                    return LocalFileBatchOutcome.STALE_REVIEW
                for (change in changes) desired[change.index] = when (change.requestedPriority) {
                    FinishInOrderPlanner.LOW -> Priority.LOW
                    FinishInOrderPlanner.NORMAL -> Priority.DEFAULT
                    else -> Priority.TOP_PRIORITY
                }
                handle.prioritizeFiles(desired)
            } catch (_: Exception) { return LocalFileBatchOutcome.UNCERTAIN }
        }
        fun expectedPriorities(actual: Array<Priority>) =
            actual.size == desired.size && contentIndices.all { actual[it] == desired[it] }

        // Wait for the small native priority vector. Rebuild the complete path
        // roster only at the settlement boundary, before the durable witness.
        return settleManualPriorities(key, submitted, owner, readbackTimeoutMs, checkpoint = true, verifyLayout = {
            try {
                synchronized(this) {
                    val observed = readNativeFiles(key, submitted, TorrentMetainfoReader.MAX_FILES)
                        ?: return@synchronized false
                    observed.files.firstOrNull()?.registration == owner &&
                        (registration == null || registrationCurrent(registration)) &&
                        observed.values.size == desired.size &&
                        observed.files.size == contentIndices.size &&
                        observed.files.all { observed.values[it.index] == desired[it.index] } &&
                        matches(observed.files, observed.files.associateBy { it.index })
                }
            } catch (_: Exception) { false }
        }, matches = ::expectedPriorities)
    }

    /** Read only the exact current registration. A calendar change invalidates an open review. */
    @Synchronized
    internal fun transferCap(owner: LocalFolderOwner, upload: Boolean = false): LocalTransferCap? {
        val key = owner.identity.legacyLocator()
        val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
        if (owner.token.isBlank() || owner.place.isBlank() || fileRegistration(key, handle) != owner ||
            readVerifiedInfohashes(key) != LocalVerifiedInfohashes(owner.identity, owner.token)) return null
        if (upload) return LocalTransferCap(owner, handle.uploadLimit.coerceAtLeast(0),
            rateLimits().uploadBytesPerSecond, upload = true)
        return LocalTransferCap(owner, handle.downloadLimit.coerceAtLeast(0), rateLimits().downloadBytesPerSecond)
    }

    internal fun applyTransferCap(reviewed: LocalTransferCap, target: Int, current: () -> Boolean): LocalCapResult =
        recorded(reviewed.owner.identity.legacyLocator(), TransferActionKind.LIMIT, LocalCapResult::recorded) {
            applyTransferCapNow(reviewed, target, current)
        }

    private fun applyTransferCapNow(reviewed: LocalTransferCap, target: Int, current: () -> Boolean): LocalCapResult {
        if (target !in 0..LocalTransferCap.MAX || target % 1024 != 0) return LocalCapResult.REFUSED
        val owner = reviewed.owner
        val key = owner.identity.legacyLocator()
        val dispatched = synchronized(this) {
            if (transferCap(owner, reviewed.upload) != reviewed || !current()) return LocalCapResult.REFUSED
            if (target == reviewed.bytes) return LocalCapResult.UNCHANGED
            val handle = handles[key] ?: return LocalCapResult.REFUSED
            if (reviewed.upload) handle.uploadLimit = target else handle.downloadLimit = target
            // The synchronous getter follows the setter on libtorrent’s session thread.
            if (transferCap(owner, reviewed.upload)?.bytes != target) return LocalCapResult.UNKNOWN
            handle
        }
        val saved = saveResumeDataFor(key, 3000L, dispatched)
        return synchronized(this) {
            if (handles[key] !== dispatched || transferCap(owner, reviewed.upload)?.bytes != target) return LocalCapResult.UNKNOWN
            val persisted = saved && withStoredResume(key) { record ->
                (if (reviewed.upload) record.uploadLimit else record.downloadLimit).coerceAtLeast(0) == target &&
                    LocalResumeIdentity.read(record.infoHashes) == owner.identity && File(record.savePath) == File(owner.place)
            } == true
            if (persisted) LocalCapResult.SAVED else LocalCapResult.LIVE
        }
    }

    /** This transfer's own upload cap in bytes per second; 0 = no per-transfer cap. Null when unknown. */
    internal fun uploadLimit(infoHash: String): Int? = try {
        synchronized(this) { handles[normal(infoHash)]?.takeIf { it.isValid }?.uploadLimit?.coerceAtLeast(0) }
    } catch (_: Exception) { null }

    /**
     * Smart Seeding per-transfer upload cap: null or 0 removes it. True only
     * after a readback shows exactly the requested value. Never pauses, removes
     * or reprioritises anything.
     */
    internal fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean =
        recorded(infoHash, TransferActionKind.LIMIT, ::recordedFlag) { setUploadLimitNow(infoHash, bytesPerSecond) }

    private fun setUploadLimitNow(infoHash: String, bytesPerSecond: Long?): Boolean {
        val wanted = (bytesPerSecond ?: 0L).also { require(it in 0..Int.MAX_VALUE) }.toInt()
        try {
            synchronized(this) {
                val handle = handles[normal(infoHash)]?.takeIf { it.isValid } ?: return false
                handle.uploadLimit = wanted
            }
        } catch (_: Exception) { return false }
        return uploadLimit(infoHash) == wanted
    }

    /** Look up private flag and trackers only for one reviewed seed-policy candidate. */
    @Synchronized
    internal fun seedingDetails(reviewed: LocalTransferStatus): io.github.gamesbyian.chunks.seeding.SeedingController.Facts? {
        val owner = reviewed.seedingIdentity() ?: return null
        return try {
            val handle = handles[reviewed.infoHash] ?: return null
            if (!registrationCurrent(reviewed)) return null
            val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
            val isPrivate = info.isPrivate
            val trackers = handle.withTrackers { list ->
                list.mapNotNull { it.url().takeIf(::nativeTrackerUrlAdmitted) }
            }
            if (handles[reviewed.infoHash] !== handle || !registrationCurrent(reviewed)) return null
            reviewed.seedingFacts(owner).copy(trackerUrls = trackers, isPrivate = isPrivate)
        } catch (_: Exception) { null }
    }

    /** Keep the reviewed handle pinned across the cap write and independent observation. */
    @Synchronized
    internal fun <T> withSeedingRegistration(row: LocalTransferStatus, work: (String) -> T): T? =
        synchronized(handles) {
            val owner = row.seedingIdentity() ?: return@synchronized null
            if (!registrationCurrent(row) || status(row.infoHash)?.seedingIdentity() != owner) return@synchronized null
            val result = work(row.infoHash)
            result.takeIf { registrationCurrent(row) && status(row.infoHash)?.seedingIdentity() == owner }
        }

    /** Counters for Smart Seeding decisions, read from one status snapshot. */
    internal fun seedingObservation(infoHash: String): io.github.gamesbyian.chunks.seeding.SeedingObservation? = try {
        synchronized(this) {
            val status = handles[normal(infoHash)]?.takeIf { it.isValid }?.status() ?: return null
            io.github.gamesbyian.chunks.seeding.SeedingObservation(
                uploadedBytes = status.allTimeUpload(), downloadedBytes = status.allTimeDownload(),
                seedingSeconds = status.seedingDuration(), seeding = status.isSeeding)
        }
    } catch (_: Exception) { null }

    /** Fresh read of the transfer's in-order piece picking flag, or null. */
    internal fun sequentialDownload(infoHash: String): Boolean? = try {
        synchronized(this) {
            handles[normal(infoHash)]?.takeIf { it.isValid }?.withBasicNativeStatus {
                it.flags().hasNativeFlag(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            }
        }
    } catch (_: Exception) { null }

    /**
     * Turn in-order piece picking on or off for one transfer (Finish in Order
     * Sequential Playback). True only once a fresh status readback shows the
     * requested state; touches no file priority, selection or payload.
     */
    internal fun setSequentialDownload(
        registration: LocalTransferStatus, on: Boolean, readbackTimeoutMs: Long = 5_000L
    ): Boolean = recorded(registration.infoHash, TransferActionKind.OPTION, ::recordedFlag) {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = registration.infoHash
        val flag = org.libtorrent4j.TorrentFlags.SEQUENTIAL_DOWNLOAD
        val (handle, owner) = try {
            synchronized(this) {
                if (!registrationCurrent(registration)) return@recorded false
                val handle = handles[key]?.takeIf { it.isValid } ?: return@recorded false
                val owner = sourceRegistration(key, handle) ?: return@recorded false
                if (on && checkedPriorityMutationProblem(key, handle) != null) return@recorded false
                if (on) handle.setFlags(flag) else handle.unsetFlags(flag)
                handle to owner
            }
        } catch (_: Exception) { return@recorded false }
        awaitSourceReadback(key, handle, owner, readbackTimeoutMs) {
            it.withBasicNativeStatus { status -> status.flags().hasNativeFlag(flag) == on }
        }
    }

    /** Finish in Order must not forget a managed flag that could reappear on cold restore. */
    internal fun saveOrderState(row: LocalTransferStatus, sequential: Boolean? = null): Boolean {
        val key = row.infoHash
        val exact = synchronized(this) {
            if (row.identityUnresolved || !registrationCurrent(row)) return false
            handles[key] ?: return false
        }
        return try {
            if (!saveResumeDataFor(key, 3_000, exact)) return false
            synchronized(this) {
                if (handles[key] !== exact || !registrationCurrent(row)) return false
                withStoredResume(key) { saved ->
                    val full = row.verifiedV2Identity ?: TorrentIdentity(key, null)
                    LocalResumeIdentity.read(saved.infoHashes) == full && File(saved.savePath) == File(row.savePath) &&
                        (sequential == null || sequentialDownload(key) == sequential &&
                            saved.flags.hasNativeFlag(TorrentFlags.SEQUENTIAL_DOWNLOAD) == sequential)
                } == true
            }
        } catch (_: Exception) { false }
    }

    /** O215: fresh read of this transfer's native super-seeding (BEP 16) flag, or null when unknown. */
    internal fun superSeeding(infoHash: String): Boolean? = try {
        synchronized(this) {
            handles[normal(infoHash)]?.takeIf { it.isValid }?.withBasicNativeStatus {
                it.flags().hasNativeFlag(TorrentFlags.SUPER_SEEDING)
            }
        }
    } catch (_: Exception) { null }

    /**
     * O215: turn super-seeding on or off for one exact transfer. Turning it on is refused
     * unless a fresh native status shows a verified complete seed (every piece hash-checked,
     * not checking, no error), so it never applies to a download. The change counts only after
     * a fresh readback shows the requested flag; it is then persisted through the exact-handle
     * resume save, whose failure is reported as unknown durability, never retried. Touches no
     * payload, file priority, queue position, rate limit or Start/Stop state.
     */
    internal fun setSuperSeeding(infoHash: String, on: Boolean, readbackTimeoutMs: Long = 5_000L,
        reviewed: LocalTransferStatus? = null): LocalSuperSeedingOutcome =
        recorded(infoHash, TransferActionKind.OPTION, LocalSuperSeedingOutcome::recorded) {
            setSuperSeedingNow(infoHash, on, readbackTimeoutMs, reviewed)
        }

    private fun setSuperSeedingNow(
        infoHash: String, on: Boolean, readbackTimeoutMs: Long, reviewed: LocalTransferStatus?
    ): LocalSuperSeedingOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val owner: SourceRegistration
        val dispatched = try {
            synchronized(this) {
                if (!started) return LocalSuperSeedingOutcome.NOT_FOUND
                val handle = handles[key]?.takeIf { it.isValid } ?: return LocalSuperSeedingOutcome.NOT_FOUND
                owner = sourceRegistration(key, handle) ?: return LocalSuperSeedingOutcome.NOT_VERIFIED_SEED
                if (reviewed != null || on) handle.withBasicNativeStatus { status ->
                    if (reviewed != null) {
                        val current = observedStatusIdentity(key, status)
                        if (reviewed.infoHash != key || reviewed.nativeReviewToken.isBlank() ||
                            reviewed.nativeReviewToken != owner.native.token ||
                            reviewed.savePath != owner.native.place || reviewed.identityUnresolved ||
                            current != owner.native.identity ||
                            reviewed.verifiedV2Identity != current?.takeIf { it.v2 != null })
                            return LocalSuperSeedingOutcome.UNCONFIRMED
                    }
                    if (on) {
                        val state = status.state()
                        val checking = state == TorrentStatus.State.CHECKING_FILES || state == TorrentStatus.State.CHECKING_RESUME_DATA
                        if (!status.hasMetadata() || !status.isSeeding || checking ||
                            status.errorCode()?.isError != false || checkedStartProblems.containsKey(key))
                            return LocalSuperSeedingOutcome.NOT_VERIFIED_SEED
                    }
                }
                if (on) handle.setFlags(TorrentFlags.SUPER_SEEDING)
                else handle.unsetFlags(TorrentFlags.SUPER_SEEDING)
                handle
            }
        } catch (_: Exception) { return LocalSuperSeedingOutcome.UNCONFIRMED }
        val flag = org.libtorrent4j.TorrentFlags.SUPER_SEEDING
        if (!awaitSourceReadback(key, dispatched, owner, readbackTimeoutMs) {
            it.withBasicNativeStatus { status -> status.flags().hasNativeFlag(flag) == on }
        }) return LocalSuperSeedingOutcome.UNCONFIRMED
        if (config.stateDirectory == null) return LocalSuperSeedingOutcome.APPLIED
        val confirmed = saveAndVerifySources(dispatched, owner) { saved ->
            val info = saved.torrentInfo?.takeIf { it.isValid } ?: return@saveAndVerifySources false
            LocalResumeIdentity.read(info) == owner.native.identity &&
                saved.flags.hasNativeFlag(TorrentFlags.SUPER_SEEDING) == on &&
                superSeeding(key) == on
        }
        return if (confirmed) LocalSuperSeedingOutcome.APPLIED
        else LocalSuperSeedingOutcome.APPLIED_NOT_SAVED
    }

    /** O218: this transfer's own DHT and peer-exchange allowance with the engine-wide facts; null when unknown. */
    internal fun discovery(infoHash: String): LocalTransferDiscovery? = try {
        val key = normal(infoHash)
        synchronized(this) {
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
            handle.withBasicNativeStatus { observeDiscovery(key, handle, it.flags()) }
        }
    } catch (_: Exception) { null }

    /** Caller holds the engine monitor and already observed the exact transfer's native flags. */
    private fun observeDiscovery(
        key: String, handle: TorrentHandle, flags: org.libtorrent4j.swig.torrent_flags_t
    ): LocalTransferDiscovery {
        val info = handle.torrentFile()?.takeIf { it.isValid }
        return LocalTransferDiscovery(
            dhtAllowed = flags.allows(org.libtorrent4j.TorrentFlags.DISABLE_DHT),
            pexAllowed = flags.allows(org.libtorrent4j.TorrentFlags.DISABLE_PEX),
            privateTorrent = info?.isPrivate,
            engineBlocksPex = blocksPeerExchange,
            engineDht = session.isDhtRunning, fallbackOnly = announcePolicy()?.dhtFallback,
            lsdAllowed = flags.allows(org.libtorrent4j.TorrentFlags.DISABLE_LSD),
            engineLsd = session.settings()?.getBoolean(settings_pack.bool_types.enable_lsd.swigValue()),
            registration = nativeReviewTokens[key], place = handle.savePath(),
            identity = info?.let(LocalResumeIdentity::read))
    }

    private fun org.libtorrent4j.swig.torrent_flags_t.allows(mask: org.libtorrent4j.swig.torrent_flags_t): Boolean =
        !hasNativeFlag(mask)

    private fun org.libtorrent4j.swig.torrent_flags_t.matchesDiscovery(wanted: LocalTransferDiscovery): Boolean =
        allows(org.libtorrent4j.TorrentFlags.DISABLE_DHT) == wanted.dhtAllowed &&
            allows(org.libtorrent4j.TorrentFlags.DISABLE_PEX) == wanted.pexAllowed &&
            allows(org.libtorrent4j.TorrentFlags.DISABLE_LSD) == wanted.lsdAllowed

    internal val blocksPeerExchange get() = config.blockPeerExchange

    /** Narrow before registration, including metadata fetches. Never clear a retained restriction. */
    internal fun constrainPeerExchange(params: AddTorrentParams) {
        if (!blocksPeerExchange) return
        val blocked = org.libtorrent4j.TorrentFlags.DISABLE_PEX
        params.setFlags(params.flags.or_(blocked))
        check(params.flags.hasNativeFlag(blocked))
    }

    /** Apply one reviewed mask. Never change session settings or another registration's resume data. */
    internal fun setDiscovery(
        infoHash: String, dht: Boolean, pex: Boolean, readbackTimeoutMs: Long = 5_000L,
        lsd: Boolean? = null, expected: LocalTransferDiscovery? = null
    ): LocalDiscoveryOutcome = recorded(infoHash, TransferActionKind.OPTION, LocalDiscoveryOutcome::recorded) {
        setDiscoveryNow(infoHash, dht, pex, readbackTimeoutMs, lsd, expected)
    }

    private fun setDiscoveryNow(
        infoHash: String, dht: Boolean, pex: Boolean, readbackTimeoutMs: Long,
        lsd: Boolean?, expected: LocalTransferDiscovery?
    ): LocalDiscoveryOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val owner: SourceRegistration?
        val applied = try {
            synchronized(this) {
                if (!started) return LocalDiscoveryOutcome.NOT_FOUND
                val handle = handles[key]?.takeIf { it.isValid } ?: return LocalDiscoveryOutcome.NOT_FOUND
                val current = discovery(key) ?: return LocalDiscoveryOutcome.UNCONFIRMED
                if (expected != null && (expected.registration.isNullOrBlank() || expected != current))
                    return LocalDiscoveryOutcome.UNCONFIRMED
                if (pex && blocksPeerExchange) return LocalDiscoveryOutcome.ENGINE_BLOCK
                val local = lsd ?: current.lsdAllowed
                // A reviewed edit may narrow one flag even when another remains set on private metadata.
                if (current.privateTorrent != false &&
                    ((dht && expected?.dhtAllowed != true) || (pex && expected?.pexAllowed != true) ||
                        (lsd == true && expected?.lsdAllowed != true))) return LocalDiscoveryOutcome.PRIVATE
                owner = sourceRegistration(key, handle)
                if ((current.identity != null && owner == null) || !currentMagnetRequest(key, handle))
                    return LocalDiscoveryOutcome.UNCONFIRMED
                var mask = org.libtorrent4j.swig.torrent_flags_t()
                var disabled = org.libtorrent4j.swig.torrent_flags_t()
                fun change(flag: org.libtorrent4j.swig.torrent_flags_t, old: Boolean, next: Boolean) {
                    if (old == next) return
                    val combined = mask.or_(flag)
                    mask.delete()
                    mask = combined
                    if (!next) {
                        val combinedDisabled = disabled.or_(flag)
                        disabled.delete()
                        disabled = combinedDisabled
                    }
                }
                try {
                    change(TorrentFlags.DISABLE_DHT, current.dhtAllowed, dht)
                    change(TorrentFlags.DISABLE_PEX, current.pexAllowed, pex)
                    change(TorrentFlags.DISABLE_LSD, current.lsdAllowed, local)
                    if (mask.non_zero()) handle.setFlags(disabled, mask)
                } finally {
                    disabled.delete()
                    mask.delete()
                }
                handle to current.copy(dhtAllowed = dht, pexAllowed = pex, lsdAllowed = local)
            }
        } catch (_: Exception) { return LocalDiscoveryOutcome.UNCONFIRMED }
        val (dispatched, wanted) = applied
        val matched = awaitNativeReadback(readbackTimeoutMs) {
            try {
                synchronized(this) {
                    if (!started || handles[key] !== dispatched || !dispatched.isValid ||
                        nativeReviewTokens[key] != wanted.registration) return LocalDiscoveryOutcome.UNCONFIRMED
                    dispatched.withBasicNativeStatus { status ->
                        val flags = status.flags()
                        flags.matchesDiscovery(wanted) && observeDiscovery(key, dispatched, flags) == wanted
                    }
                }
            } catch (_: Exception) { return LocalDiscoveryOutcome.UNCONFIRMED }
        }
        if (!matched) return LocalDiscoveryOutcome.UNCONFIRMED
        if (config.stateDirectory == null) return LocalDiscoveryOutcome.APPLIED
        // A pending request can be narrowed live, but has no metadata checkpoint yet.
        val verified = owner != null && saveAndVerifySources(dispatched, owner) { record ->
            val info = record.torrentInfo?.takeIf { it.isValid } ?: return@saveAndVerifySources false
            LocalResumeIdentity.read(info) == wanted.identity &&
                record.flags.matchesDiscovery(wanted) &&
                discovery(key) == wanted
        }
        return if (verified) LocalDiscoveryOutcome.APPLIED
        else LocalDiscoveryOutcome.APPLIED_NOT_SAVED
    }

    private fun LocalTransferStatus.uploadOwner(): TorrentIdentity? =
        if (!metadataKnown || identityUnresolved || nativeReviewToken.isBlank()) null
        else verifiedV2Identity ?: TorrentIdentity(infoHash, null)

    /** O216: the native upload-only flag (any owner) and the person's own choice; null when unknown. */
    internal fun uploadOnlyFlags(infoHash: String): Pair<Boolean, Boolean>? = try {
        val key = normal(infoHash)
        synchronized(this) {
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
            handle.withBasicNativeStatus { status ->
                val owner = if (nativeReviewTokens[key].isNullOrBlank()) null else observedStatusIdentity(key, status)
                val chosen = if (owner == null) {
                    if (status.hasMetadata() || uploadOnlyIntents.present(key)) return null
                    false
                } else uploadOnlyIntents.chosen(owner) ?: return null
                status.runFlags().uploadOnly to chosen
            }
        }
    } catch (_: Exception) { null }

    /**
     * O216: the person's own upload-only choice for one exact transfer: libtorrent keeps
     * uploading verified pieces but requests no new ones, so no payload is written.
     *
     * On: needs known metadata. The choice is recorded durably first (refused, unchanged, if that
     * fails), then the native flag is set and read back, then saved through the exact-handle resume
     * save. Start and metadata arrival keep the flag while the choice stands.
     *
     * Off: the record is removed first (refused, still on, if that fails). The flag is cleared only
     * for a running transfer with no engine hold of its own: no pending path check, collision
     * refusal, Start refusal, metadata wait, write error or native error. Otherwise the flag stays
     * ([LocalUploadOnlyOutcome.OFF_HELD]) and the existing Start admission decides, so this never
     * bypasses a safety hold. Touches no file priority, queue position, rate limit or Start/Stop.
     */
    internal fun setUploadOnly(
        infoHash: String, on: Boolean, readbackTimeoutMs: Long = 5_000L, reviewed: LocalTransferStatus? = null
    ): LocalUploadOnlyOutcome =
        recorded(infoHash, TransferActionKind.OPTION, LocalUploadOnlyOutcome::recorded) {
            setUploadOnlyNow(infoHash, on, readbackTimeoutMs, reviewed)
        }

    private fun setUploadOnlyNow(
        infoHash: String, on: Boolean, readbackTimeoutMs: Long, reviewed: LocalTransferStatus?
    ): LocalUploadOnlyOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        var expectFlag = on
        val original: LocalTransferStatus
        val expected: TorrentHandle
        try {
            synchronized(this) {
                if (!started) return LocalUploadOnlyOutcome.NOT_FOUND
                val handle = handles[key]?.takeIf { it.isValid } ?: return LocalUploadOnlyOutcome.NOT_FOUND
                val status = handle.status(TorrentHandle.QUERY_NAME)
                if (!status.hasMetadata()) return LocalUploadOnlyOutcome.NO_METADATA
                expected = handle
                original = projectTransferStatus(key, handle, status, readTrackers = false, readAvailability = false)
                if (reviewed != null && (!reviewed.matchesRegistration(original) ||
                        reviewed.uploadOwner() != original.uploadOwner() || reviewed.uploadOnlyChosen != original.uploadOnlyChosen))
                    return LocalUploadOnlyOutcome.NOT_SAVED
                val owner = original.uploadOwner() ?: return LocalUploadOnlyOutcome.NOT_SAVED
                if (!registrationCurrent(original)) return LocalUploadOnlyOutcome.NOT_SAVED
                if (on) {
                    if (!uploadOnlyIntents.record(owner)) return LocalUploadOnlyOutcome.UNCONFIRMED
                    handle.setFlags(org.libtorrent4j.TorrentFlags.UPLOAD_MODE)
                } else {
                    if (!uploadOnlyIntents.clear(owner)) return LocalUploadOnlyOutcome.UNCONFIRMED
                    val paused = status.flags().hasNativeFlag(org.libtorrent4j.TorrentFlags.PAUSED)
                    val checking = status.state() == TorrentStatus.State.CHECKING_FILES ||
                        status.state() == TorrentStatus.State.CHECKING_RESUME_DATA
                    val engineHold = paused || checking || !status.hasMetadata() ||
                        status.errorCode()?.isError != false || awaitingMetadata.contains(key) ||
                        magnetCollisionProblems.containsKey(key) || checkedStartProblems.containsKey(key) ||
                        storageFileErrors.containsKey(key) || stopAfterMagnetCheck.containsKey(key) ||
                        checkedFirstStarts.containsKey(key)
                    if (engineHold) {
                        expectFlag = status.flags().hasNativeFlag(org.libtorrent4j.TorrentFlags.UPLOAD_MODE)
                        if (expectFlag) return LocalUploadOnlyOutcome.OFF_HELD
                    } else handle.unsetFlags(org.libtorrent4j.TorrentFlags.UPLOAD_MODE)
                }
            }
        } catch (_: Exception) { return LocalUploadOnlyOutcome.UNCONFIRMED }
        val matched = awaitNativeReadback(readbackTimeoutMs) {
            val flagsMatch = uploadOnlyFlags(infoHash) == (expectFlag to on)
            if (!registrationCurrent(original)) return LocalUploadOnlyOutcome.UNCONFIRMED
            flagsMatch
        }
        if (!matched) return LocalUploadOnlyOutcome.UNCONFIRMED
        if (config.stateDirectory == null) return LocalUploadOnlyOutcome.APPLIED
        val saved = saveResumeDataFor(infoHash, 3_000L, expected)
        if (!registrationCurrent(original) || uploadOnlyFlags(infoHash) != (expectFlag to on))
            return LocalUploadOnlyOutcome.UNCONFIRMED
        return if (saved) LocalUploadOnlyOutcome.APPLIED
        else LocalUploadOnlyOutcome.APPLIED_NOT_SAVED
    }

    /**
     * Apply a single explicitly confirmed episode-first rolling-window plan.
     * Validate ALL original file identities and priorities before the first
     * JNI write, then confirm complete readback. A partially applied batch is
     * UNCERTAIN, never automatically rerun, since a prefix may have landed.
     * Existing skipped files and downloaded payload are never touched.
     */
    internal fun focusEpisodesOnce(
        infoHash: String,
        reviewedPlan: LocalEpisodeFocusPlanner.Plan,
        readbackTimeoutMs: Long = 5_000L,
        registration: LocalTransferStatus? = null,
        checkpoint: Boolean = false
    ): LocalFileBatchOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val changes = reviewedPlan.changes
        if (changes.isEmpty()) return LocalFileBatchOutcome.UNCHANGED
        val owner: LocalFolderOwner
        val handle: TorrentHandle
        synchronized(this) {
            handle = handles[key]?.takeIf { it.isValid }
                ?: return LocalFileBatchOutcome.NOT_FOUND
            if (registration != null) {
                val fresh = snapshot(key, handle) ?: return LocalFileBatchOutcome.STALE_REVIEW
                if (!registration.sameLifecycleOwner(fresh) || !fresh.stopped || fresh.automaticallyManaged ||
                    fresh.waitingForSlot || fresh.identityUnresolved || fresh.stopsAfterCheck ||
                    fresh.error != null || !registrationCurrent(registration)) return LocalFileBatchOutcome.STALE_REVIEW
            }
            val current = files(key) ?: return LocalFileBatchOutcome.STALE_REVIEW
            val planned = LocalEpisodeFocusPlanner.plan(current)
                ?: return LocalFileBatchOutcome.STALE_REVIEW
            owner = planned.firstEpisode.registration ?: return LocalFileBatchOutcome.STALE_REVIEW
            if (reviewedPlan.orderedEpisodes.any { it.registration != owner } ||
                changes.any { it.reviewed.registration != owner } ||
                planned.firstEpisode.index != reviewedPlan.firstEpisode.index ||
                planned.orderedEpisodes.map { it.index } !=
                    reviewedPlan.orderedEpisodes.map { it.index } ||
                planned.changes.map { it.reviewed.index to it.requestedPriority } !=
                    changes.map { it.reviewed.index to it.requestedPriority })
                return LocalFileBatchOutcome.STALE_REVIEW
            // One full immutable snapshot of every proposed native mutation
            // closes the stale-review boundary before any single change.
            val byIndex = current.associateBy { it.index }
            if (changes.size > 256 || changes.map { it.reviewed.index }.toSet().size != changes.size ||
                changes.any { change ->
                    val fresh = byIndex[change.reviewed.index]
                    fresh == null || !fresh.wanted ||
                        fresh.path != change.reviewed.path ||
                        fresh.sizeBytes != change.reviewed.sizeBytes ||
                        fresh.priority != change.reviewed.priority
                }) return LocalFileBatchOutcome.STALE_REVIEW
            if (checkedPriorityMutationProblem(key, handle) != null || shareModeHeld(key, handle))
                return LocalFileBatchOutcome.STALE_REVIEW
            try {
                val values = if (checkpoint) reviewedPriorities(key, handle, owner)
                    ?: return LocalFileBatchOutcome.STALE_REVIEW else null
                changes.forEach { change ->
                    val priority = when (change.requestedPriority) {
                        1 -> org.libtorrent4j.Priority.LOW
                        4 -> org.libtorrent4j.Priority.DEFAULT
                        7 -> org.libtorrent4j.Priority.TOP_PRIORITY
                        else -> return LocalFileBatchOutcome.STALE_REVIEW
                    }
                    if (values == null) handle.filePriority(change.reviewed.index, priority)
                    else values[change.reviewed.index] = priority
                }
                if (values != null) handle.prioritizeFiles(values)
            } catch (_: Exception) { return LocalFileBatchOutcome.UNCERTAIN }
        }
        return settleManualPriorities(key, handle, owner, readbackTimeoutMs, checkpoint) { actual ->
            changes.all { change ->
                actual.getOrNull(change.reviewed.index)?.swig()?.toInt() == change.requestedPriority
            }
        }
    }

    /**
     * Apply a reviewed page-level file selection without deleting any bytes.
     * The entire preflight is validated against a fresh JNI file observation
     * before the first priority change. If any command/readback later fails,
     * report UNCERTAIN: never retry the batch automatically, because a prefix
     * of native writes could already have landed.
     */
    internal fun setFilesWantedBatch(
        infoHash: String,
        reviewed: List<LocalTransferFile>,
        wanted: Boolean,
        readbackTimeoutMs: Long = 5_000L,
        registration: LocalTransferStatus? = null,
        checkpoint: Boolean = false
    ): LocalFileBatchOutcome =
        recorded(infoHash, TransferActionKind.FILE_PRIORITY, LocalFileBatchOutcome::recorded) {
            setFilesWantedBatchNow(infoHash, reviewed, wanted, readbackTimeoutMs, registration, checkpoint)
        }

    private fun setFilesWantedBatchNow(
        infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean, readbackTimeoutMs: Long,
        registration: LocalTransferStatus?, checkpoint: Boolean
    ): LocalFileBatchOutcome {
        require(readbackTimeoutMs in 0L..60_000L)
        val key = normal(infoHash)
        val owner: LocalFolderOwner
        val selected: List<Int>
        val dispatched: TorrentHandle
        synchronized(this) {
            val handle = handles[key] ?: return LocalFileBatchOutcome.NOT_FOUND
            if (registration != null && (registration.infoHash != key || !registrationStillStopped(registration))) return LocalFileBatchOutcome.STALE_REVIEW
            if (reviewed.size !in 1..LocalFileBatchPlanner.MAX_BATCH) return LocalFileBatchOutcome.STALE_REVIEW
            val indices = reviewed.mapTo(HashSet(reviewed.size)) { it.index }
            val current = readNativeFiles(key, handle, TorrentMetainfoReader.MAX_FILES,
                selectedIndices = indices)?.files ?: return LocalFileBatchOutcome.NOT_FOUND
            owner = current.firstOrNull()?.registration ?: return LocalFileBatchOutcome.STALE_REVIEW
            val plan = LocalFileBatchPlanner.prepare(current, reviewed, wanted)
                ?: return LocalFileBatchOutcome.STALE_REVIEW
            selected = plan.indicesToChange
            if (selected.isEmpty()) return LocalFileBatchOutcome.UNCHANGED
            if (checkedPayloadReservations.isRebinding(key) || shareModeHeld(key, handle) ||
                (if (wanted) checkedPriorityMutationProblem(key, handle) else layoutPriorityHold(key, handle)) != null)
                return LocalFileBatchOutcome.STALE_REVIEW
            dispatched = handle
            val priority = if (wanted) org.libtorrent4j.Priority.DEFAULT
                else org.libtorrent4j.Priority.IGNORE
            try {
                if (checkpoint || registration != null) {
                    val values = reviewedPriorities(key, handle, owner) ?: return LocalFileBatchOutcome.STALE_REVIEW
                    for (index in selected) values[index] = priority
                    handle.prioritizeFiles(values)
                } else for (index in selected) handle.filePriority(index, priority)
            } catch (_: Exception) {
                // A partial prefix may have applied. Do not roll back blindly.
                return LocalFileBatchOutcome.UNCERTAIN
            }
        }
        return settleManualPriorities(key, dispatched, owner, readbackTimeoutMs, checkpoint) { priorities ->
            selected.all { index -> priorities.getOrNull(index)?.let { (it != Priority.IGNORE) == wanted } == true }
        }
    }

    /** Diagnostics only (#2114): raw native peer-list counters for one torrent. */
    @Synchronized
    internal fun nativePeerDiagnostics(infoHash: String): String {
        val handle = handles[normal(infoHash)] ?: return "no handle"
        val st = handle.swig().status()
        return "num_peers=${st.num_peers} list_peers=${st.list_peers} " +
            "connect_candidates=${st.connect_candidates} num_connections=${st.num_connections} " +
            "flags=${handle.swig().flags().to_int()} errc=${st.errc.message()} " +
            "peers=" + org.libtorrent4j.swig.peer_info_vector().also { handle.swig().get_peer_info(it) }
                .joinToString(",", "[", "]") {
                    val seed = it.flags.to_int() and org.libtorrent4j.swig.peer_info.seed.to_int() != 0
                    "flags=${it.flags.to_int()} seed=$seed src=${it.source.to_int()}"
                }
    }

    /** Ask libtorrent to connect to one explicit peer (tests and user-supplied peers). */
    @Synchronized
    internal fun connectPeer(infoHash: String, peer: InetSocketAddress): Boolean {
        if (pendingPeerNetworkReadback != null || proxyReadbackHeld) return false
        val handle = handles[normal(infoHash)] ?: return false
        handle.swig().connect_peer(TcpEndpoint(requireNotNull(peer.address?.hostAddress), peer.port).swig())
        return true
    }

    /** Read the exact retired native handle without releasing its saved path claim. */
    @Synchronized
    internal fun retiredNativeHandleDrained(infoHash: String): Boolean = confirmRetiredHandle(normal(infoHash))

    private fun confirmRetiredHandle(key: String): Boolean {
        val handle = retiredNativeHandles[key] ?: return key in retiredNativeHandles
        if (!retirementDrained(handle)) return false
        retiredNativeHandles[key] = null
        return true
    }

    private fun hasUndrainedNativeRetirement(): Boolean {
        for (retired in retiredNativeHandles.entries) {
            val handle = retired.value ?: continue
            if (!retirementDrained(handle)) return true
            retired.setValue(null)
        }
        return false
    }

    private fun retirementDrained(handle: TorrentHandle): Boolean =
        try { !handle.isValid } catch (_: Exception) { false }

    /** Drain the exact handle during a monitored, journaled native replacement. */
    private fun removeAndAwaitNativeRetirement(key: String, handle: TorrentHandle, timeoutMs: Long): Boolean {
        try { session.remove(handle) } catch (_: Exception) { return false }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!retirementDrained(handle)) {
            if (System.nanoTime() >= deadline) return false
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        synchronized(this) {
            val removed = synchronized(handles) {
                browserSessions[key]?.takeIf { it.handle == handle }?.let { browserSessions.remove(key) }
            }
            if (removed?.address != null) clearUnusedBrowserStun()
        }
        return true
    }

    /**
     * Reap completed native removals without guessing a timeout. libtorrent's
     * remove_torrent is non-blocking; the old handle stays valid while native
     * tasks retain it. The handle becoming invalid is the upstream completion
     * boundary, so we may release only that exact retired handle's path claim.
     *
     * A thrown/unknown getter is NOT completion. Existing saved REMOVE_INTENT
     * still independently blocks an unsafe Add through canRegister().
     * Must be called under the engine monitor before any new path admission.
     */
    private fun releaseDrainedNativeRetirement(requestedHash: String) {
        // Only a deliberate exact-same-infohash re-Add may reclaim its old
        // paths. An unrelated torrent is NOT licensed to reuse that old
        // filename merely because the retired engine handle has drained.
        if (pendingNativeDeletions.containsKey(requestedHash) || !confirmRetiredHandle(requestedHash)) return
        retiredNativeHandles.remove(requestedHash)
        checkedPayloadReservations.release(requestedHash)
    }

    /**
     * Remove only the exact native identity that the user reviewed. A hash is
     * insufficient authorization: after an earlier Remove another instance
     * may have added the same hash under a different name or save folder.
     * Check against the live handle while holding the engine's mutation lock,
     * then issue a single session-only Remove under that same lock.
     *
     * False also includes unavailable native snapshots. It never retries,
     * writes payload files or claims persistence after an uncertain result.
     */
    @Synchronized
    fun removeKeepingDataIfMatching(
        infoHash: String, expectedName: String, expectedSavePath: String,
        expectedReviewToken: String
    ): Boolean {
        // A magnet link without a name has none until its metadata arrives. The token still proves the job.
        if (!expectedSavePath.startsWith("/") || expectedReviewToken.isBlank()) return false
        val key = normal(infoHash)
        val current = try {
            val handle = handles[key] ?: return false
            snapshot(key, handle)
        } catch (_: Exception) { null } ?: return false
        if (current.infoHash != key ||
            current.name != expectedName ||
            current.savePath != expectedSavePath ||
            current.nativeReviewToken != expectedReviewToken) return false
        return removeKeepingData(key)
    }

    /**
     * Reviewed delete-data request. Existing files are valid user-authorized
     * targets, regardless of who created them. No directory-wide deletion and
     * no native mutation before the full per-file + competing-job survey.
     *
     * The returned REQUESTED is a dispatch receipt, NEVER a deletion success.
     * Call payloadReadback() after asynchronous native removal; a pending or
     * failed readback remains visibly incomplete, without blind retry.
     */
    @Synchronized
    fun removeWithDataIfMatching(
        infoHash: String, expectedName: String, expectedSavePath: String,
        expectedReviewToken: String
    ): LocalDeleteDataReceipt = dispatchDelete(
        prepareDelete(infoHash, expectedName, expectedSavePath, expectedReviewToken), null)

    /** The same request for the whole reviewed row. A pure v2 transfer needs its full identity: its short hash is not enough. */
    @Synchronized
    internal fun removeReviewedPayload(review: LocalTransferStatus): LocalDeleteDataReceipt =
        dispatchDelete(prepareReviewedDelete(review), null)

    private fun prepareReviewedDelete(review: LocalTransferStatus): DeletePreparation {
        val full = review.verifiedV2Identity?.takeIf { it.v1 == null }
        if (full != null && !deletionOwnershipSettled())
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.another_removal_restore_or_folder_change_is",
                "Another removal, restore or folder change is not finished"))
        return prepareDelete(review.infoHash, review.name, review.savePath, review.nativeReviewToken, full, running = true)
    }

    @Synchronized
    internal fun removeQueuePayload(review: LocalTransferStatus, scope: LocalQueueDeletion.Scope): LocalDeleteDataReceipt {
        val prepared = prepareQueueDelete(review)
        if (prepared !is DeletePreparation.Ready || prepared.owner != scope.owner ||
            review.nativeReviewToken != scope.registration)
            return LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = tr("engine.local_torrent_engine.the_queue_owner_changed",
                "The queue owner changed"))
        // The dispatch check independently recaptures every file identity and size.
        return dispatchDelete(prepared, scope.copy(owner = null, registration = null))
    }

    private fun prepareQueueDelete(review: LocalTransferStatus): DeletePreparation {
        val blocked = DeletePreparation.Blocked(tr("engine.local_torrent_engine.cannot_verify_the_reviewed_queue_owner",
            "Cannot verify the reviewed queue owner"))
        if (!review.metadataKnown || review.identityUnresolved || review.nativeReviewToken.isBlank()) return blocked
        val live = readVerifiedInfohashes(review.infoHash) ?: return blocked
        val owner = live.identity
        if (owner.legacyLocator() != review.infoHash || live.nativeRegistration != review.nativeReviewToken ||
            owner.takeIf { it.v2 != null } != review.verifiedV2Identity) return blocked
        val ready = prepareReviewedDelete(review)
        return if (ready is DeletePreparation.Ready && ready.owner != owner) blocked else ready
    }

    private fun dispatchDelete(prepared: DeletePreparation, scope: LocalQueueDeletion.Scope?): LocalDeleteDataReceipt {
        return when (prepared) {
            is DeletePreparation.Blocked -> LocalDeleteDataReceipt(prepared.dispatch, reason = prepared.reason)
            is DeletePreparation.Ready -> {
                if (scope != null && LocalQueueDeletion.capture(prepared.targets) != scope)
                    return LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = tr("engine.local_torrent_engine.reviewed_files_changed",
                        "Reviewed files changed"))
                if (prepared.padParent?.let { !Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) } == true ||
                    prepared.auxiliary.any { !LocalExclusiveRename.absent(it.toPath()) })
                    return LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = tr("engine.local_torrent_engine.a_padding_or_part_file_appeared",
                        "A padding or part file appeared"))
                val completion = CompletableDeferred<Boolean?>()
                val pending = PendingDelete(prepared.owner, completion)
                if (pendingNativeDeletions.putIfAbsent(prepared.key, pending) != null)
                    return LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = tr("engine.local_torrent_engine.a_prior_deletion_is_still_unresolved",
                        "A prior deletion is still unresolved"))
                val before = io.github.gamesbyian.chunks.LocalDeleteSpace.volume(prepared.targets)
                val dispatch = retireNativeTransfer(prepared.key, prepared.handle, deletePayload = true)
                if (dispatch == LocalDeleteDataDispatch.REFUSED || dispatch == LocalDeleteDataDispatch.NOT_FOUND)
                    pendingNativeDeletions.remove(prepared.key, pending)
                LocalDeleteDataReceipt(dispatch, prepared.targets, nativeCompletion = completion).also { it.volumeBefore = before }
            }
        }
    }

    @Synchronized
    internal fun previewDeleteWithData(review: LocalTransferStatus): LocalDeleteDataPreview =
        when (val result = prepareReviewedDelete(review)) {
            is DeletePreparation.Ready -> LocalDeleteDataPreview.Reviewed(result.targets.size,
                io.github.gamesbyian.chunks.LocalDeleteSpace.allocated(result.targets))
            is DeletePreparation.Blocked -> LocalDeleteDataPreview.Blocked(result.reason)
        }

    /** Only unchanged ordinary files with independently comparable filesystem identities. */
    @Synchronized
    internal fun queueDeletionScope(review: LocalTransferStatus): LocalQueueDeletion =
        when (val ready = prepareQueueDelete(review)) {
            is DeletePreparation.Blocked -> LocalQueueDeletion.Blocked(ready.reason)
            is DeletePreparation.Ready -> when (val files = LocalQueueDeletion.capture(ready.targets)) {
                is LocalQueueDeletion.Blocked -> files
                is LocalQueueDeletion.Scope -> files.copy(owner = ready.owner, registration = review.nativeReviewToken)
            }
        }

    private fun deletionOwnershipSettled(): Boolean = restoreProblems.isEmpty() && pendingNativeDeletions.isEmpty() &&
        !hasUndrainedNativeRetirement() && layouts.allSettled && completeIdentityInventory() != null

    private fun fullDeleteTargets(review: LocalTransferStatus): DeletePreparation.Ready? {
        val owner = review.verifiedV2Identity ?: return null
        if (owner.v1 != null || owner.v2 == null || review.infoHash != owner.legacyLocator() || !deletionOwnershipSettled())
            return null
        return prepareDelete(review.infoHash, review.name, review.savePath, review.nativeReviewToken,
            owner) as? DeletePreparation.Ready
    }

    @Synchronized
    internal fun reviewVerifiedDeletion(review: LocalTransferStatus): LocalVerifiedDeletion? {
        return try {
            val targets = fullDeleteTargets(review)?.targets ?: return null
            LocalVerifiedDeletion.check(this, review, targets)
        } catch (_: Exception) { null }
    }

    @Synchronized
    internal fun removeVerifiedPayload(review: LocalTransferStatus, approval: LocalVerifiedDeletion): LocalDeleteDataReceipt {
        val refused = LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = tr("engine.local_torrent_engine.the_verified_file_or_its_owner_changed",
            "The verified file or its owner changed"))
        if (reviewVerifiedDeletion(review) != approval) return refused
        val fresh = try { fullDeleteTargets(review) } catch (_: Exception) { null } ?: return refused
        return dispatchDelete(fresh, approval.scope)
    }

    private sealed interface DeletePreparation {
        data class Ready(val key: String, val handle: TorrentHandle, val targets: List<File>, val owner: TorrentIdentity,
                         val auxiliary: List<File>, val padParent: File?) : DeletePreparation
        data class Blocked(val reason: String, val dispatch: LocalDeleteDataDispatch = LocalDeleteDataDispatch.REFUSED) :
            DeletePreparation
    }

    /** Read-only admission shared by the preview and the fresh dispatch check, under the engine monitor. */
    private fun prepareDelete(infoHash: String, expectedName: String, expectedSavePath: String,
        expectedReviewToken: String, full: TorrentIdentity? = null, running: Boolean = false): DeletePreparation {
        if (expectedName.isBlank() || !expectedSavePath.startsWith("/") ||
            expectedReviewToken.isBlank())
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.invalid_reviewed_identity", "Invalid reviewed identity"))
        val key = normal(infoHash)
        if (key.length != 40)
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.only_exact_v1_deletion_alerts_are_supported",
                "Only exact v1 deletion alerts are supported"))
        val handle = handles[key] ?: return DeletePreparation.Blocked(tr("engine.local_torrent_engine.the_transfer_was_not_found",
            "The transfer was not found"), LocalDeleteDataDispatch.NOT_FOUND)
        if (pendingNativeDeletions.containsKey(key))
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.a_prior_deletion_is_still_unresolved",
                "A prior deletion is still unresolved"))
        if (checkedPayloadReservations.isRebinding(key))
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.the_transfer_has_an_unconfirmed_folder_change",
                "The transfer has an unconfirmed folder change"))
        // libtorrent deletes the mapped paths but reports directory cleanup as a failure,
        // and declared-name canaries need their own proof. Not offered for reattached files.
        if (layouts[key] != null)
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.delete_files_is_not_available_for_reattached",
                "Delete files is not available for reattached files. Remove and keep files instead."))
        val current = try { snapshot(key, handle) } catch (_: Exception) { null }
            ?: return DeletePreparation.Blocked(tr("engine.local_torrent_engine.native_identity_unavailable", "Native identity unavailable"))
        if (current.infoHash != key || current.name != expectedName ||
            current.savePath != expectedSavePath ||
            current.nativeReviewToken != expectedReviewToken)
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.review_is_stale", "Review is stale"))
        val (owner, storage) = try {
            val info = handle.torrentFile() ?: return DeletePreparation.Blocked(tr("engine.local_torrent_engine.payload_metadata_unavailable",
                "Payload metadata unavailable"))
            val native = LocalResumeIdentity.read(info)
            if (full == null && native.v1 != key)
                return DeletePreparation.Blocked(tr("engine.local_torrent_engine.only_exact_v1_deletion_alerts_are_supported",
                    "Only exact v1 deletion alerts are supported"))
            if (full != null && (full != native || full.legacyLocator() != key || full != current.verifiedV2Identity ||
                    !current.stopped && !running || !registrationCurrent(current)))
                return DeletePreparation.Blocked(tr("engine.local_torrent_engine.the_verified_transfer_changed",
                    "The verified transfer changed"))
            native to info.files()
        } catch (_: Exception) { return DeletePreparation.Blocked(tr("engine.local_torrent_engine.payload_metadata_unavailable",
            "Payload metadata unavailable")) }
        if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(storage.numFiles()))
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.unsupported_file_count", "Unsupported file count"))
        // The pinned delete_files implementation also unlinks virtual pads and the
        // part file. These names are never included in the user's payload approval.
        val nativeExtras = try {
            buildSet {
                for (i in 0 until storage.numFiles()) if (storage.padFileAt(i)) add(storage.filePath(i))
                owner.v1?.let { add(".$it.parts") }
                owner.v2?.let { add(".${it.take(40)}.parts") }
            }.toList()
        } catch (_: Exception) { return DeletePreparation.Blocked(tr("engine.local_torrent_engine.padding_paths_unavailable",
            "Padding paths unavailable")) }
        val relatives = try {
            (0 until storage.numFiles()).asSequence().filterNot { storage.padFileAt(it) }
                .map { storage.filePath(it) }.toList()
        } catch (_: Exception) {
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.payload_file_list_unavailable",
                "Payload file list unavailable"))
        }
        if (relatives.isEmpty()) return DeletePreparation.Blocked(tr("engine.local_torrent_engine.no_payload_files", "No payload files"))
        val root = File(expectedSavePath)
        val selected = when (val observation = LocalPayloadCollisionSurvey.ownership(root, relatives, requireSingleLinks = true)) {
            is LocalPayloadCollisionSurvey.Ownership.Known -> observation.keys
            is LocalPayloadCollisionSurvey.Ownership.Unknown -> return DeletePreparation.Blocked(observation.problem)
        }
        // libtorrent synthesizes name/.pad/N even when name itself is the only
        // payload file. Its lstat returns ENOTDIR. Require the surveyed ordinary
        // file at both observations before excluding that unreachable child.
        val sole = relatives.singleOrNull()?.takeIf { owner.v2 != null && '/' !in it }
        val auxiliary = nativeExtras.filterNot { path ->
            sole != null && path.startsWith("$sole/.pad/") &&
                path.removePrefix("$sole/.pad/").toLongOrNull()?.let { it > 0L } == true
        }
        val padParent = if (auxiliary.size != nativeExtras.size) File(root, requireNotNull(sole)) else null
        if (padParent != null && !Files.isRegularFile(padParent.toPath(), LinkOption.NOFOLLOW_LINKS))
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.cannot_confirm_the_single_payload_file_above",
                "Cannot confirm the single payload file above the virtual pad"))
        if (LocalPayloadCollisionSurvey.inspect(root, auxiliary) !is LocalPayloadCollisionSurvey.Result.ClearAtObservation)
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.a_padding_or_part_file_is_present",
                "A padding or part file is present or could not be checked. Remove and keep files instead."))
        val extra = LocalPayloadCollisionSurvey.ownershipKeys(root, auxiliary)
            ?: return DeletePreparation.Blocked(tr("engine.local_torrent_engine.cannot_confirm_padding_and_part_file_ownership",
                "Cannot confirm padding and part file ownership"))
        if (extra.any { it in selected } || checkedPayloadReservations.claimedByOthers(key, extra))
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.padding_or_part_file_overlaps_a_download",
                "Padding or part file overlaps a download"))
        val touched = selected + extra
        if (checkedPayloadReservations.overlapsPendingRebind(key, touched))
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.payload_reserved_by_a_pending_folder_change",
                "Payload reserved by a pending folder change"))
        competingBackingProblem(key, touched)?.let { return DeletePreparation.Blocked(it) }
        if (full != null && (!checkedPayloadReservations.matches(key, root, relatives) ||
                checkedPayloadReservations.claimedByOthers(key, selected)))
            return DeletePreparation.Blocked(tr("engine.local_torrent_engine.cannot_confirm_exclusive_ownership",
                "Cannot confirm exclusive ownership"))
        return DeletePreparation.Ready(key, handle, relatives.map { File(root, it) }, owner, auxiliary.map { File(root, it) }, padParent)
    }

    /** Called under the engine monitor for reviewed payload mutations. */
    internal fun unclaimedPublishedCopies(paths: List<File>): Boolean {
        check(Thread.holdsLock(this))
        if (paths.isEmpty() || restoreProblems.isNotEmpty() || completeIdentityInventory() == null ||
            hasUndrainedNativeRetirement() || pendingNativeDeletions.isNotEmpty() ||
            !layouts.allSettled) return false
        val keys = paths.mapTo(HashSet()) { LocalPayloadCollisionSurvey.aliasKey(it.absolutePath) }
        return !checkedPayloadReservations.claimedByAnyone(keys) && competingBackingProblem("", keys) == null
    }

    private fun competingBackingProblem(key: String, selected: Set<String>,
                                        layerTarget: LocalPendingDefinition.Target? = null): String? {
        if (unresolvedVerifiedRestores.isNotEmpty()) return UNRESOLVED_VERIFIED_BACKING
        pendingVerifiedBackingProblem(key, selected)?.let { return it }
        // Other registered native jobs could reference the same backing
        // namespace through an OS-managed root alias or case/Unicode alias.
        // An unreadable competing inventory is not proof of disjointness.
        for ((otherKey, otherHandle) in synchronized(handles) { handles.toList() }) {
            if (otherKey == key) continue
            if (layerTarget != null && otherKey == layerTarget.key) {
                if (handles[otherKey] !== otherHandle ||
                    stoppedRequestDigest(otherKey, layerTarget.token, layerTarget.place) == null)
                    return tr("engine.local_torrent_engine.pending_metadata_request_changed", "Pending metadata request changed")
                continue
            }
            val otherInfo = try { otherHandle.torrentFile()?.files() } catch (_: Exception) { null }
                ?: return tr("engine.local_torrent_engine.other_transfer_inventory_unavailable", "Other transfer inventory unavailable")
            if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(otherInfo.numFiles()))
                return tr("engine.local_torrent_engine.other_transfer_inventory_unsupported", "Other transfer inventory unsupported")
            val otherSave = try { otherHandle.savePath() } catch (_: Exception) { null }
                ?: return tr("engine.local_torrent_engine.other_transfer_destination_unknown", "Other transfer destination unknown")
            val otherPaths = try {
                (0 until otherInfo.numFiles()).asSequence().filterNot { otherInfo.padFileAt(it) }
                    .map { backingPath(otherKey, otherInfo, it) }.toList()
            } catch (_: Exception) {
                return tr("engine.local_torrent_engine.other_transfer_file_list_unavailable", "Other transfer file list unavailable")
            }
            val otherKeys = LocalPayloadCollisionSurvey.ownershipKeys(File(otherSave), otherPaths)
                ?: return tr("engine.local_torrent_engine.other_transfer_backing_paths_unavailable",
                    "Other transfer backing paths unavailable")
            if (otherKeys.any { it in selected })
                return tr("engine.local_torrent_engine.payload_shared_by_another_transfer", "Payload shared by another transfer")
        }
        return null
    }

    private fun pendingVerifiedBackingProblem(key: String, selected: Set<String>): String? {
        for ((otherKey, admission) in pendingVerifiedAdds) {
            if (otherKey == key) continue
            val reserved = LocalPayloadCollisionSurvey.ownershipKeys(admission.saveDirectory, admission.paths)
                ?: return VERIFIED_ADD_UNCERTAIN
            if (reserved.any { it in selected }) return tr("engine.local_torrent_engine.download_paths_are_held_by_an_unconfirmed",
                "Download paths are held by an unconfirmed Local registration")
        }
        return null
    }

    /** Remove from the session only. Payload files are never deleted here. */
    @Synchronized
    fun removeKeepingData(infoHash: String): Boolean {
        val key = normal(infoHash)
        val handle = handles[key] ?: return false
        return retireNativeTransfer(key, handle, deletePayload = false) ==
            LocalDeleteDataDispatch.REQUESTED
    }

    /**
     * A single mutation point for both confirmed Remove choices. Native delete
     * uses libtorrent's own per-torrent file mapping, never a custom unlinker.
     * The filesystem operation is asynchronous, so dispatch != completion.
     */
    private fun retireNativeTransfer(
        key: String, handle: TorrentHandle, deletePayload: Boolean
    ): LocalDeleteDataDispatch =
        recorded(key, if (deletePayload) TransferActionKind.REMOVE_DATA else TransferActionKind.REMOVE, LocalDeleteDataDispatch::recorded) {
            retireNativeTransferNow(key, handle, deletePayload)
        }

    private fun retireNativeTransferNow(
        key: String, handle: TorrentHandle, deletePayload: Boolean
    ): LocalDeleteDataDispatch {
        val store = resumeEvents
        if (config.stateDirectory != null && store == null)
            return LocalDeleteDataDispatch.REFUSED
        if (layouts.isUnsettled(key) || store?.uncertain == true) return LocalDeleteDataDispatch.REFUSED
        // First, so that no crash after this point can bring a removed magnet back at restart.
        if (!currentMagnetRequest(key, handle)) return LocalDeleteDataDispatch.REFUSED
        if (pendingMagnets.present(key)) {
            val cleared = try {
                pendingMagnets.clearMatching(key, LocalResumeIdentity.read(handle.status(TorrentHandle.QUERY_NAME).infoHashes),
                    File(handle.savePath()), pendingRequestWitnesses[key])
            } catch (_: Exception) { false }
            if (!cleared) return LocalDeleteDataDispatch.REFUSED
        }
        val uploadOwner = try {
            if (uploadOnlyIntents.present(key)) snapshot(key, handle)?.uploadOwner() else null
        } catch (_: Exception) { null }
        try { store?.removeIntent(key) } catch (_: Exception) {
            return LocalDeleteDataDispatch.REFUSED
        }
        try {
            if (deletePayload) session.remove(handle, session_handle.delete_files)
            else session.remove(handle)
        } catch (_: Exception) { return LocalDeleteDataDispatch.UNCERTAIN }
        retiredNativeHandles[key] = handle
        val browser = synchronized(handles) {
            handles.remove(key)
            browserSessions.remove(key)
        }
        if (browser?.address != null) clearUnusedBrowserStun()
        if (awaitingMetadata.remove(key)) keepMetadataPeers()
        registrations.retireJob(key)
        // Removing keeps every file where it is; a pending rename intent no longer applies.
        renameJournal?.delete(key)
        uploadOwner?.let { uploadOnlyIntents.clear(it) }
        pendingFlushes.cancel(key, handle)
        pendingSaves.cancel(key, handle)
        return try {
            store?.removeCommit(key)
            LocalDeleteDataDispatch.REQUESTED
        } catch (_: Exception) {
            // Native removal may already have removed files. Reconcile by
            // exact paths and the durable intent; never blindly resubmit.
            LocalDeleteDataDispatch.UNCERTAIN
        }
    }

    fun status(infoHash: String): LocalTransferStatus? = status(infoHash, readAvailability = true)

    @Synchronized
    internal fun status(infoHash: String, readAvailability: Boolean, readTrackers: Boolean = true): LocalTransferStatus? {
        val key = normal(infoHash)
        return snapshot(key, handles[key] ?: return null, readTrackers = readTrackers, readAvailability = readAvailability)
    }

    private fun transferState(state: TorrentStatus.State?): LocalTransferState = when (state) {
        TorrentStatus.State.CHECKING_FILES, TorrentStatus.State.CHECKING_RESUME_DATA -> LocalTransferState.CHECKING
        TorrentStatus.State.DOWNLOADING_METADATA -> LocalTransferState.DOWNLOADING_METADATA
        TorrentStatus.State.DOWNLOADING -> LocalTransferState.DOWNLOADING
        TorrentStatus.State.FINISHED -> LocalTransferState.FINISHED
        TorrentStatus.State.SEEDING -> LocalTransferState.SEEDING
        else -> LocalTransferState.UNKNOWN
    }

    @Synchronized
    internal fun peerTuning(): LocalPeerTuning? {
        if (!started) return null
        val settings = session.settings()?.let(LocalPeerTuning::read) ?: return null
        val filter = session.swig().get_peer_class_filter()
        val global = try { LocalPeerClasses.globalForLan(filter) } finally { filter.delete() }
        return settings.copy(limitLan = global ?: return null)
    }

    @Synchronized
    internal fun queuePolicy(): LocalQueuePolicy? =
        if (started) session.settings()?.let(LocalQueuePolicy::read) else null

    /** Aggregate only. A paused flag alone cannot distinguish a manual hold from a queue wait. */
    @Synchronized
    internal fun queueActivity(): LocalQueueActivity? = synchronized(handles) {
        if (!started || pendingVerifiedAdds.isNotEmpty() || unresolvedVerifiedRestores.isNotEmpty() ||
            hasUndrainedNativeRetirement()) return@synchronized null
        val settings = session.settings()
        val held = session.isPaused
        val rows = handles.map { (hash, handle) ->
            if (!handle.isValid) return@synchronized null
            handle.withOwnedStatus(TorrentHandle.QUERY_NAME) { status ->
                val flags = status.runFlags()
                val identity = if (flags.automaticallyManaged) verifiedInfohashes(hash, handle, status)?.identity else null
                LocalQueueActivity.Job(transferState(status.state()), flags.paused, flags.automaticallyManaged,
                    status.errorCode()?.isError == true,
                    nativeReviewTokens[hash]?.takeIf { it.isNotBlank() } ?: return@synchronized null,
                    if (identity != null) status.name().orEmpty() else "", if (identity != null) hash else "",
                    identity?.takeIf { it.v2 != null }, handle.queuePosition())
            }
        }
        if (held != session.isPaused) return@synchronized null
        LocalQueueActivity(settings.activeDownloads(), settings.activeSeeds(), settings.activeLimit(),
            settings.activeChecking(), settings.getBoolean(settings_pack.bool_types.dont_count_slow_torrents.swigValue()),
            held, rows, queueSession)
    }

    /** One reviewed native field. No Start, pause or change of management flags. */
    @Synchronized
    internal fun setQueueLimit(reviewed: LocalQueueActivity, field: LocalSlot, count: Int): Boolean {
        check(started && field.accepts(count))
        if (reviewed.managedImpact() == null || queueActivity() != reviewed) return false
        if (reviewed.jobs.any { it.managed } && !capacityStartAllowed()) return false
        val settings = SettingsPack()
        field.put(settings, count)
        session.applySettings(settings)
        check(field.read(session.settings()) == count) { tr("engine.local_torrent_engine.native_queue_limit_not_confirmed",
            "Native queue limit not confirmed") }
        return true
    }

    @Synchronized
    internal fun restoreQueueLimits(saved: Map<LocalSlot, Int>) {
        if (saved.isEmpty()) return
        val settings = SettingsPack()
        saved.forEach { (field, count) ->
            require(field.accepts(count))
            field.put(settings, count)
        }
        session.applySettings(settings)
        val observed = session.settings()
        check(saved.all { (field, count) -> field.read(observed) == count })
    }

    /** Native download order plus a separate equality witness for unranked seeds. */
    @Synchronized
    internal fun reviewedNativeQueue(): ReviewedQueueRoster = synchronized(handles) {
        if (handles.size > ReviewedQueueRoster.MAX_ROWS ||
            hasUndrainedNativeRetirement() || completeIdentityInventory() == null)
            throw java.io.IOException(tr("engine.local_torrent_engine.this_device_could_not_confirm_the_full",
                "This device could not confirm the full native queue"))
        val rows = handles.map { (hash, handle) ->
            val metadata = handle.torrentFile()?.takeIf { it.isValid }
                ?: throw java.io.IOException(tr("engine.local_torrent_engine.one_local_transfer_has_no_verified_definition",
                    "One Local transfer has no verified definition"))
            val observed = snapshot(hash, handle, readTrackers = false, readAvailability = false)
                ?: throw java.io.IOException(tr("engine.local_torrent_engine.one_local_transfer_was_not_observable",
                    "One Local transfer was not observable"))
            val identity = LocalResumeIdentity.read(metadata)
            val position = handle.queuePosition()
            val seed = position == -1 && observed.state == LocalTransferState.SEEDING &&
                observed.progressPpm == 1_000_000 && observed.doneBytes == observed.wantedBytes
            if (identity.legacyLocator() != hash || observed.identityUnresolved ||
                observed.verifiedV2Identity != identity.takeIf { it.v2 != null } ||
                observed.uploadOnly || observed.stopsAfterCheck || observed.error != null ||
                !seed && (position < 0 || observed.state != LocalTransferState.DOWNLOADING) ||
                checkedPayloadReservations.isRebinding(hash) || observed.nativeReviewToken.isBlank() ||
                !observed.savePath.startsWith("/") || observed.doneBytes < 0)
                throw java.io.IOException(tr("engine.local_torrent_engine.this_devices_queue_needs_verified_downloads_or",
                    "This device's queue needs verified downloads or complete seeds"))
            ReviewedQueueRoster.LocalRow(position, hash, observed.nativeReviewToken,
                observed.state.name, observed.savePath, observed.doneBytes, observed.stopped, identity)
        }
        ReviewedQueueRoster.local(this, rows)
    }

    /** Hold the same native command monitor used by Start/Stop and registration through the one dispatch. */
    @Synchronized
    internal fun moveReviewedNativeQueue(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderTarget,
        local: LocalFolderOwner? = null, authorize: () -> Unit
    ) = synchronized(handles) {
        if (reviewed.move(hash, direction, local) == null || reviewedNativeQueue() != reviewed)
            throw java.io.IOException(tr("engine.local_torrent_engine.this_devices_queue_changed_review_it_again",
                "This device's queue changed. Review it again."))
        val handle = handles[hash] ?: throw java.io.IOException(tr("engine.local_torrent_engine.the_transfer_left_the_queue",
            "The transfer left the queue"))
        authorize()
        when (direction) {
            is QueuePositionTarget -> handle.queuePositionSet(direction.position - 1)
            QueueOrderMove.FRONT -> handle.queuePositionTop()
            QueueOrderMove.EARLIER -> handle.queuePositionUp()
            QueueOrderMove.LATER -> handle.queuePositionDown()
            QueueOrderMove.BACK -> handle.queuePositionBottom()
        }
    }

    /** A missing native snapshot for a registered hash cannot prove absence. */
    @Synchronized
    internal fun exactStatus(infoHash: String): LocalTransferStatus? {
        if (!started) throw java.io.IOException(tr("common.the_local_engine_is_not_running", "The local engine is not running"))
        val key = normal(infoHash)
        if (key in pendingVerifiedAdds || key in unresolvedVerifiedRestores)
            throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
        val handle = synchronized(handles) { handles[key] } ?: return null
        val row = snapshot(key, handle) ?: throw java.io.IOException(tr("engine.local_torrent_engine.the_local_transfer_is_not_observable",
            "The local transfer is not observable"))
        val info = handle.torrentFile()
        if (info != null && identity(info) != key)
            throw java.io.IOException(tr("engine.local_torrent_engine.the_local_transfer_identity_changed",
                "The local transfer identity changed"))
        return row
    }

    /** Read a full BEP 52 identity after its native registration and resume binding agree. */
    @Synchronized
    internal fun exactStatus(
        reviewed: TorrentIdentity, readAvailability: Boolean = true, readTrackers: Boolean = true
    ): LocalTransferStatus? {
        val fullV2 = requireNotNull(reviewed.v2) { tr("engine.local_torrent_engine.a_full_v2_digest_is_required",
            "A full v2 digest is required") }
        if (!started) throw java.io.IOException(tr("common.the_local_engine_is_not_running", "The local engine is not running"))
        val store = resumeEvents as? LocalResumeDatabase
            ?: throw java.io.IOException(tr("engine.local_torrent_engine.verified_resume_storage_is_unavailable",
                "Verified resume storage is unavailable"))
        val key = reviewed.legacyLocator()
        if (key in pendingVerifiedAdds || key in unresolvedVerifiedRestores)
            throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
        val handle = synchronized(handles) { handles[key] }
        if (handle == null) {
            // A hidden registration or unresolved cold record prevents an
            // authoritative negative, even with a valid requested digest.
            if (pendingVerifiedAdds.isNotEmpty() || unresolvedVerifiedRestores.isNotEmpty() || !store.canRegister(key))
                throw java.io.IOException(VERIFIED_ADD_UNCERTAIN)
            // A hybrid may be indexed under v1 even when a v2 lookup finds
            // it. A colliding v2 prefix can also hit here. Neither proves
            // the proposed full identity nor absence of a related job.
            val locator = sha256_hash.from_hex(fullV2)
            try {
                val candidate = session.swig().find_torrent(locator)
                try {
                    if (candidate.is_valid) throw java.io.IOException(tr("engine.local_torrent_engine.the_local_identity_has_a_conflicting_native",
                        "The Local identity has a conflicting native locator"))
                } finally { candidate.delete() }
            } finally { locator.delete() }
            return null
        }
        requireRetainedIdentity(store, key, reviewed)
        requireReviewedNativeIdentity(handle, reviewed)
        return snapshot(key, handle, readTrackers = readTrackers, readAvailability = readAvailability)
            ?: throw java.io.IOException(tr("engine.local_torrent_engine.the_local_transfer_is_not_observable",
                "The local transfer is not observable"))
    }

    private fun requireRetainedIdentity(store: LocalResumeDatabase, key: String, reviewed: TorrentIdentity) {
        if (store.boundIdentity(key) != reviewed || store.retainedMetainfo(key) == null)
            throw java.io.IOException(tr("engine.local_torrent_engine.the_local_transfer_does_not_have_the",
                "The local transfer does not have the reviewed resume identity"))
    }

    private fun requireReviewedNativeIdentity(handle: TorrentHandle, reviewed: TorrentIdentity) {
        val actual = handle.torrentFile()?.takeIf { it.isValid }?.let(LocalResumeIdentity::read)
        if (actual != reviewed) throw java.io.IOException(tr("engine.local_torrent_engine.the_local_transfer_identity_differs_from_review",
            "The local transfer identity differs from review"))
    }

    /** Return a detached, untrusted info section. Never hold a native handle during file hashing. */
    @Synchronized
    internal fun stoppedLayerInput(row: LocalTransferStatus, lengths: List<Long>): LocalPeerLayers? {
        if (!LocalDefinitionBinding.eligible(row) || !registrationCurrent(row)) return null
        val handle = handles[row.infoHash]?.takeIf { it.isValid } ?: return null
        val live = snapshot(row.infoHash, handle) ?: return null
        if (!row.matchesRegistration(live) || !LocalDefinitionBinding.eligible(live) || row.name != live.name) return null
        val info = handle.torrentFile()?.takeIf { it.isValid && !it.isPrivate } ?: return null
        val identity = LocalResumeIdentity.read(info)
        if (identity.v1 != row.infoHash) return null
        return LocalPeerLayers.capture(info, identity.v2 ?: return null, lengths)
    }

    private fun stoppedPeerBindingIdentity(row: LocalTransferStatus, viaTracker: Boolean = false): TorrentIdentity? {
        if (!LocalDefinitionBinding.eligible(row) || !registrationCurrent(row) || effectiveStartHold() != null ||
            pendingVerifiedAdds.isNotEmpty() || unresolvedVerifiedRestores.isNotEmpty()) return null
        val handle = handles[row.infoHash]?.takeIf { it.isValid } ?: return null
        val live = snapshot(row.infoHash, handle) ?: return null
        if (!row.matchesRegistration(live) || !LocalDefinitionBinding.eligible(live) || row.name != live.name ||
            (!viaTracker && handle.flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.DISABLE_DHT))) return null
        val info = handle.torrentFile()?.takeIf { it.isValid && !it.isPrivate } ?: return null
        return LocalResumeIdentity.read(info).takeIf { it.v2 != null && it.legacyLocator() == row.infoHash }
    }

    @Synchronized
    internal fun canReviewStoppedPeerBinding(row: LocalTransferStatus): Boolean =
        started && session.isDhtRunning && stoppedPeerBindingIdentity(row) != null

    internal data class BindingTracker(val scheme: String, val host: String, val token: String,
                                      val index: Int, val tier: Int)

    // Bind even an individually chosen endpoint to the full, ordered roster. Only
    // that endpoint enters the scratch session. The UI receives no announce paths.
    private fun bindingTrackers(row: LocalTransferStatus, only: Int? = null): List<Pair<BindingTracker, LocalPeerDefinition>> {
        val identity = stoppedPeerBindingIdentity(row, viaTracker = true) ?: return emptyList()
        val entries = handles[row.infoHash]?.trackerRoster()?.takeIf { it.size in 1..16 } ?: return emptyList()
        val roster = entries.mapIndexed { index, (url, tier) -> trackerToken(index, tier, url) }
        val witness = trackerToken(-5, -1, row.nativeReviewToken + "\u0000" + identity.encode() +
            "\u0000" + row.savePath + "\u0000" + roster.joinToString())
        return entries.mapIndexedNotNull { index, (url, tier) ->
            if (only != null && index != only) return@mapIndexedNotNull null
            if (!nativeTrackerUrlAdmitted(url)) return@mapIndexedNotNull null
            val (scheme, host) = redactedTracker(url)
            if (scheme.isBlank()) return@mapIndexedNotNull null
            val address = "magnet:?xt=urn:btmh:1220${identity.v2}" + (identity.v1?.let { "&xt=urn:btih:$it" } ?: "") +
                "&tr=" + java.net.URLEncoder.encode(url, "UTF-8")
            val request = LocalPeerDefinition.forLocalReview(address) ?: return@mapIndexedNotNull null
            val token = trackerToken(index, tier, witness)
            BindingTracker(scheme, host, token, index, tier) to request
        }
    }

    @Synchronized
    internal fun stoppedBindingTrackers(row: LocalTransferStatus) = bindingTrackers(row).map { it.first }

    @Synchronized
    private fun matchingTracker(row: LocalTransferStatus, tracker: BindingTracker) =
        bindingTrackers(row, tracker.index).singleOrNull()?.takeIf { it.first == tracker }?.second

    internal fun reviewStoppedTrackerBinding(row: LocalTransferStatus, cache: File, tracker: BindingTracker,
                                            current: () -> Boolean): LocalDefinitionBinding? {
        val (owner, request) = synchronized(this) {
            val identity = stoppedPeerBindingIdentity(row, viaTracker = true) ?: return null
            identity to (matchingTracker(row, tracker) ?: return null)
        }
        val bytes = peerReview.fetch(request, cache, emptyList(), null, binding = owner) {
            current() && matchingTracker(row, tracker) != null
        } ?: return null
        if (!current() || matchingTracker(row, tracker) == null) return null
        return LocalDefinitionBinding.review(this, row, bytes)
    }

    /** Recover layer bytes against a stopped exact owner. The selectable review
     * still requires separate durable binding and never admits another job. */
    internal fun reviewStoppedPeerBinding(row: LocalTransferStatus, cache: File,
                                          peers: List<InetSocketAddress> = emptyList(),
                                          current: () -> Boolean): LocalDefinitionBinding? {
        val owner = synchronized(this) { stoppedPeerBindingIdentity(row) } ?: return null
        val address = "magnet:?xt=urn:btmh:1220${owner.v2}" + (owner.v1?.let { "&xt=urn:btih:$it" } ?: "")
        val request = LocalPeerDefinition.forLocalReview(address) ?: return null
        val bytes = peerReview.fetch(request, cache, peers, null, binding = owner) {
            current() && stoppedPeerBindingIdentity(row) == owner
        } ?: return null
        if (!current()) return null
        return LocalDefinitionBinding.review(this, row, bytes)
    }

    /** No native mutation. Require the same live and durable no-payload registration at both boundaries. */
    private fun bindingSnapshot(review: LocalDefinitionBinding, store: LocalResumeDatabase, bytes: ByteArray): ByteArray? {
        val row = review.original
        val key = row.infoHash
        if (review.engine !== this || !LocalDefinitionBinding.eligible(row) || !registrationCurrent(row) ||
            layouts.isUnsettled(key) || layouts[key] != null ||
            layouts.isUnresolved(key) || pendingNativeDeletions.containsKey(key) || checkedPayloadReservations.isRebinding(key) ||
            pendingMagnets.present(key) || store.boundIdentity(key) != null || store.retainedMetainfo(key) != null) return null
        val handle = handles[key]?.takeIf { it.isValid } ?: return null
        val current = snapshot(key, handle) ?: return null
        if (!row.matchesRegistration(current) || !LocalDefinitionBinding.eligible(current) || row.name != current.name) return null
        val info = handle.torrentFile()?.takeIf { it.isValid && !it.isPrivate } ?: return null
        if (LocalResumeIdentity.verifyV2Definition(bytes, info)?.identity != review.identity) return null
        val saved = store.current(key) ?: return null
        return saved.takeIf {
            LocalResumeIdentity.verifyInitialV2Snapshot(saved, bytes, File(row.savePath)) == review.identity
        }
    }

    @Synchronized
    internal fun canBindStoppedDefinition(review: LocalDefinitionBinding): Boolean {
        val store = resumeEvents as? LocalResumeDatabase ?: return false
        return synchronized(handles) { bindingSnapshot(review, store, review.bytes()) != null }
    }

    @Synchronized
    internal fun bindStoppedDefinition(review: LocalDefinitionBinding): LocalDefinitionBinding.Outcome {
        val store = resumeEvents as? LocalResumeDatabase ?: return LocalDefinitionBinding.Outcome.BLOCKED
        val key = review.original.infoHash
        val bytes = review.bytes()
        var attempted = false
        return try {
            synchronized(handles) {
                val saved = bindingSnapshot(review, store, bytes) ?: return LocalDefinitionBinding.Outcome.BLOCKED
                attempted = true
                if (!store.bindVerifiedIdentity(key, saved, review.identity, bytes))
                    return LocalDefinitionBinding.Outcome.UNKNOWN
                val current = exactStatus(review.identity) ?: return LocalDefinitionBinding.Outcome.UNKNOWN
                if (current.nativeReviewToken == review.original.nativeReviewToken && current.savePath == review.original.savePath &&
                    current.stopped && current.doneBytes == 0L && current.payloadDownloadedBytes == 0L &&
                    current.verifiedV2Identity == review.identity && store.current(key)?.contentEquals(saved) == true &&
                    store.retainedMetainfo(key)?.contentEquals(bytes) == true) LocalDefinitionBinding.Outcome.VERIFIED
                else LocalDefinitionBinding.Outcome.UNKNOWN
            }
        } catch (_: Exception) {
            if (attempted) LocalDefinitionBinding.Outcome.UNKNOWN else LocalDefinitionBinding.Outcome.BLOCKED
        }
    }

    /** Current native full digests. A v2 or hybrid also needs the independently bound durable identity. */
    @Synchronized
    internal fun readVerifiedInfohashes(infoHash: String): LocalVerifiedInfohashes? = synchronized(handles) {
        val key = normal(infoHash)
        val handle = handles[key] ?: return@synchronized null
        verifiedInfohashes(key, handle)
    }

    /** Called with the engine and its handle roster held. Queue review already owns the native status read. */
    private fun verifiedInfohashes(key: String, handle: TorrentHandle, status: TorrentStatus? = null): LocalVerifiedInfohashes? {
        if (!started || key in pendingVerifiedAdds || key in unresolvedVerifiedRestores) return null
        return try {
            if (!handle.isValid) return null
            val token = nativeReviewTokens[key]?.takeIf(String::isNotBlank) ?: return null
            val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
            val observed = LocalResumeIdentity.read(info)
            if (observed.legacyLocator() != key) return null
            if (observed.v2 == null) {
                val bound = resumeEvents?.boundIdentity(key)
                if (bound != null && bound != observed) return null
            } else {
                val store = resumeEvents as? LocalResumeDatabase ?: return null
                requireRetainedIdentity(store, key, observed)
                // The native definition and retained resume own full topics. A lightweight status can
                // omit one of them during restore, but must be readable for this same live handle.
                requireReviewedNativeIdentity(handle, observed)
                if (!handle.isValid) return null
                if (status == null) handle.withBasicNativeStatus { Unit }
            }
            LocalVerifiedInfohashes(observed, token)
        } catch (_: Exception) { null }
    }

    /** Keep the Local owner current through one reviewed, app-private record operation. */
    @Synchronized
    internal fun <T> withEarlierLocalOwner(
        reviewed: LocalVerifiedInfohashes, current: () -> Boolean, work: () -> T?
    ): T? = synchronized(handles) {
        val key = reviewed.earlierV1 ?: return@synchronized null
        if (!current() || readVerifiedInfohashes(key) != reviewed || !current()) return@synchronized null
        work()
    }

    /** Stop all needs every readable job, even when a neighbour cannot be observed.
     * A null slot withholds a complete count without discarding the readable registrations. */
    @Synchronized
    internal fun serviceStopInventory(): List<LocalTransferStatus?> {
        if (!started) return listOf(null)
        val roster = synchronized(handles) { handles.toList() }
        return buildList {
            if (pendingVerifiedAdds.isNotEmpty() || unresolvedVerifiedRestores.isNotEmpty()) add(null)
            for ((key, handle) in roster) {
                val row = try { snapshot(key, handle, readTrackers = false, readAvailability = false) } catch (_: Exception) { null }
                add(row?.takeIf { it.infoHash == key && it.nativeReviewToken.isNotBlank() })
            }
        }
    }

    fun list(): List<LocalTransferStatus> =
        readInventory(LocalInventoryDetailDemand(allTrackers = true, allAvailability = true))

    internal fun screenInventory(details: LocalInventoryDetailDemand): List<LocalTransferStatus> = readInventory(details)

    /** Base inventory retains exact registration, activity and progress and skips optional tracker and availability fields. */
    internal fun baseInventory(): List<LocalTransferStatus> = readInventory(LocalInventoryDetailDemand())

    @Synchronized
    private fun readInventory(details: LocalInventoryDetailDemand): List<LocalTransferStatus> {
        val uploadChoices = uploadOnlyIntents.recorded()
        return synchronized(handles) { handles.toList() }.mapNotNull { (hash, handle) ->
            val trackers = details.allTrackers ||
                (details.trackerRegistrations.isNotEmpty() &&
                    (hash to nativeReviewTokens[hash].orEmpty()) in details.trackerRegistrations)
            snapshot(hash, handle, trackers, details.allAvailability || hash in details.availabilityLocators, uploadChoices)
        }
    }

    /** Sample only the running payload rates. Connection tuning needs no display rows or path lookups. */
    @Synchronized
    internal fun payloadRates(): LocalPayloadRates? {
        if (!started) return null
        val roster = synchronized(handles) { handles.values.toList() }
        val fields = org.libtorrent4j.swig.status_flags_t()
        var download = 0L
        var upload = 0L
        try {
            for (handle in roster) {
                if (!handle.isValid) continue
                handle.withOwnedStatus(fields) { status ->
                    if (!status.runFlags().stopped) {
                        download += status.downloadPayloadRate().coerceAtLeast(0)
                        upload += status.uploadPayloadRate().coerceAtLeast(0)
                    }
                }
            }
        } finally {
            fields.delete()
        }
        return LocalPayloadRates(download, upload)
    }

    /** Read-only summary with no names, paths, hashes or row projections crossing the engine boundary. */
    @Synchronized
    internal fun diagnosticCounts(): LocalDiagnosticCounts {
        val states = IntArray(LocalTransferState.entries.size)
        var stopped = 0
        var errors = 0
        val roster = synchronized(handles) { handles.toList() }
        val fields = org.libtorrent4j.swig.status_flags_t()
        try {
            for ((hash, handle) in roster) {
                if (!handle.isValid) continue
                handle.withOwnedStatus(fields) { status ->
                    val flags = status.runFlags()
                    if (flags.stopped) stopped++
                    val hold = transferCompletionHold(hash, status, flags)
                    val state = if (hold == null) transferState(status.state()) else LocalTransferState.UNKNOWN
                    states[state.ordinal]++
                    if (transferError(hash, handle, status, nativeStatusError(status), hold) != null) errors++
                }
            }
        } finally {
            fields.delete()
        }
        return LocalDiagnosticCounts(LocalTransferState.entries.associateWith { states[it.ordinal] }, stopped, errors)
    }

    /** A fresh native activity proof for service keep-alive and peer proxy admission. */
    @Synchronized
    internal fun hasRunningOrQueuedTransfers(): Boolean {
        val current = synchronized(handles) { handles.values.toList() }
        val statusQueries = org.libtorrent4j.swig.status_flags_t()
        try {
            return current.any { handle ->
                if (!handle.isValid) return@any false
                handle.withOwnedStatus(statusQueries) { !it.runFlags().stopped }
            }
        } finally {
            statusQueries.delete()
        }
    }

    /**
     * Snapshot-restore *absence* gate. Unlike list(), a failed or unobservable
     * native handle or an unresolved verified registration cannot be silently
     * dropped and mistaken for a missing torrent. Legacy cold admissions keep
     * their existing per-record refusal and independent diagnostic.
     */
    fun completeIdentityInventory(): List<String>? = completeRegistry { key, _ -> key }

    /** Published-copy reviews need the save folders, without a full transfer status. */
    internal fun completeSavePathInventory(): List<String>? = completeRegistry { _, handle -> handle.savePath() }

    /** The complete inventory for whole-device decisions, with optional tracker facts for display. */
    internal fun completePolicyInventory(readTrackers: Boolean = false): List<LocalTransferStatus>? {
        val uploadChoices = uploadOnlyIntents.recorded()
        return completeRegistry { key, handle ->
            snapshot(key, handle, readTrackers, readAvailability = false, uploadChoices = uploadChoices) }
    }

    internal data class StoragePaths(val status: LocalTransferStatus, val paths: List<String>, val complete: Boolean)

    /** Complete registrations with only the backing paths needed for allocated-space observation. */
    internal fun completeStoragePaths(limit: Int, active: () -> Boolean): List<StoragePaths>? {
        require(limit > 0)
        var remaining = limit
        return completeRegistry { key, handle ->
            if (!active()) return null
            val status = snapshot(key, handle, readTrackers = false, readAvailability = false) ?: return null
            if (!status.metadataKnown || !status.savePath.startsWith("/"))
                return@completeRegistry StoragePaths(status, emptyList(), complete = false)
            val storage = handle.torrentFile()?.files() ?: return null
            val paths = ArrayList<String>()
            var complete = true
            for (index in 0 until storage.numFiles()) {
                if (!active()) return null
                if (storage.padFileAt(index)) continue
                if (remaining == 0) {
                    complete = false
                    break
                }
                paths.add(backingPath(key, storage, index))
                remaining--
            }
            StoragePaths(status, paths, complete)
        }?.filter { it.status.metadataKnown && it.status.savePath.startsWith("/") }
    }

    private inline fun <T : Any> completeRegistry(read: (String, TorrentHandle) -> T?): List<T>? = synchronized(this) {
        if (!started || pendingVerifiedAdds.isNotEmpty() || unresolvedVerifiedRestores.isNotEmpty()) return null
        val entries = synchronized(handles) { handles.toList() }
        return entries.map { (key, handle) ->
            try {
                if (handle.isValid) read(key, handle) else null
            } catch (_: Exception) {
                null
            } ?: return null
        }
    }

    internal class SearchSample(val have: List<Boolean>, val inProgress: java.util.BitSet?)

    internal fun swarmSearchPieces(identity: TorrentIdentity, registration: String, place: String): List<Boolean>? =
        swarmSearchSample(identity, registration, place, false)?.have

    @Synchronized
    internal fun requestingPayload(owner: LocalFolderOwner): Boolean {
        val key = owner.identity.legacyLocator()
        val handle = handles[key] ?: return false
        if (!started || session.isPaused || fileRegistration(key, handle) != owner ||
            checkedPayloadReservations.isRebinding(key)) return false
        val status = handle.status(TorrentHandle.QUERY_NAME)
        val blocks = LocalNativePieceEvidence.blocks(handle, status) ?: return false
        return blocks.any { it.requested > 0 } && blocks.none { it.writing != 0 }
    }

    /** O044: hand this download's slot to a waiting one. Only this job moves; libtorrent decides who runs next. */
    @Synchronized
    internal fun requeueStalled(reviewed: LocalTransferStatus, authorize: () -> Boolean): LocalCommandOutcome =
        recorded(reviewed.infoHash, TransferActionKind.QUEUE, LocalCommandOutcome::recorded) {
            requeueStalledNow(reviewed, authorize)
        }

    @Synchronized
    private fun requeueStalledNow(reviewed: LocalTransferStatus, authorize: () -> Boolean): LocalCommandOutcome =
        synchronized(handles) {
            val key = reviewed.infoHash
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return@synchronized LocalCommandOutcome.NOT_FOUND
            val row = snapshot(key, handle) ?: return@synchronized LocalCommandOutcome.REFUSED
            val before = handle.queuePosition()
            if (reviewed.nativeReviewToken.isBlank() || row.nativeReviewToken != reviewed.nativeReviewToken ||
                row.savePath != reviewed.savePath || !row.automaticallyManaged || row.stopped || before < 0 ||
                handles.any { (other, it) -> other != key && !it.isValid } || !authorize())
                return@synchronized LocalCommandOutcome.REFUSED
            val last = handles.values.maxOf { it.queuePosition() }
            if (before == last) return@synchronized LocalCommandOutcome.REFUSED
            handle.queuePositionBottom()
            // The synchronous getter follows the move on libtorrent's session thread.
            if (handle.queuePosition() == last) LocalCommandOutcome.VERIFIED else LocalCommandOutcome.UNCERTAIN
        }

    /** O044: the ordinary spaced announce, bound to the exact watched registration. */
    @Synchronized
    internal fun reannounceStalled(reviewed: LocalTransferStatus, authorize: () -> Boolean): LocalTrackerRequestOutcome {
        val row = exactStatus(reviewed.infoHash) ?: return LocalTrackerRequestOutcome.NOT_FOUND
        if (reviewed.nativeReviewToken.isBlank() || row.nativeReviewToken != reviewed.nativeReviewToken ||
            row.savePath != reviewed.savePath || row.stopped || session.isPaused || effectiveStartHold() != null ||
            !authorize()) return LocalTrackerRequestOutcome.STOPPED
        return requestReannounce(row.infoHash)
    }

    /** One native bitfield per job. Optional block evidence is advisory and can change immediately. */
    @Synchronized
    internal fun swarmSearchSample(identity: TorrentIdentity, registration: String, place: String,
                                   observeQueue: Boolean): SearchSample? {
        val key = identity.legacyLocator()
        val owner = LocalVerifiedInfohashes(identity, registration)
        if (registration.isBlank() || place.isBlank() || readVerifiedInfohashes(key) != owner) return null
        return try {
            val handle = handles[key] ?: return null
            if (handle.savePath() != place) return null
            val count = handle.torrentFile()?.numPieces() ?: return null
            if (count !in 1..StoppedPieceComparison.SEARCH_PIECES) return null
            val observed = handle.withVerifiedPieceStatus(count) { status, bits ->
                val sampled = List(count) { bits.getBit(it) }
                val busy = if (observeQueue) LocalVerifiedPieceMap.inProgress(count,
                    LocalNativePieceEvidence.blocks(handle, status)) else null
                SearchSample(sampled, busy)
            }
            observed?.takeIf { handles[key] === handle && handle.savePath() == place && readVerifiedInfohashes(key) == owner }
        } catch (_: Exception) { null }
    }

    /**
     * Read-only diagnostic: libtorrent's own have-bit for one piece of the exact
     * job (true only after its hash was verified). Null when the job, its metadata
     * or the piece index is unknown. Never a substitute for independent byte readback.
     */
    fun hasVerifiedPiece(infoHash: String, piece: Int): Boolean? = try {
        val handle = synchronized(handles) { handles[normal(infoHash)] }
            ?.takeIf { started && it.isValid } ?: return null
        val pieces = handle.torrentFile()?.numPieces() ?: return null
        if (piece !in 0 until pieces) null else handle.havePiece(piece)
    } catch (_: Exception) { null }

    /** F09.02 preview demands: per preview id, the pieces it hurried and each piece's priority before. */
    private class PreviewDemand(val key: String, val handle: TorrentHandle, val token: String, val binding: LocalPreviewSource) {
        val priorities = LinkedHashMap<Int, Priority>()
    }
    private val previewDemands = LinkedHashMap<Long, PreviewDemand>()
    private var nextPreviewId = 1L

    /**
     * F09.02: the exact layout for previewing one wanted file of a running transfer, or null. A stopped
     * or paused-for-check transfer, a skipped file, an unbound BEP 52 torrent, or an inconsistent layout is refused,
     * so a preview never starts a download or reaches into a skipped file.
     */
    @Synchronized
    internal fun previewSource(infoHash: String, fileIndex: Int, binding: LocalPreviewSource? = null): LocalPreviewSource? = try {
        synchronized(handles) {
            val key = normal(infoHash)
            val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
            // Only opening a preview needs all-file completion counters. Bound reads verify their own
            // pieces and still need a fresh selection and layout because skipped neighbors can change.
            val opening = if (binding == null) readVerifiedFileInventory(key) ?: return null else null
            fun active() = snapshot(key, handle, readTrackers = false, readAvailability = false)
                ?.takeIf { it.usableVerifiedFileStatus(key) && !it.stopped }
            val row = opening?.status ?: active() ?: return null
            if (row.stopped) return null
            val files = opening?.files ?: readNativeFiles(key, handle, TorrentMetainfoReader.MAX_FILES)
                ?.files?.takeIf { observed -> observed.all { it.sizeBytes >= 0 && it.priority in 0..7 } &&
                    observed.mapTo(HashSet()) { it.path }.size == observed.size }
                ?: return null
            val file = files.find { it.index == fileIndex }?.takeIf { it.wanted && it.priority > 0 }
                ?: return null
            val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
            val owner = row.verifiedV2Identity
            if (binding != null && (binding.token != row.nativeReviewToken || binding.place != row.savePath ||
                    binding.definition?.identity != owner || binding.file.index != file.index ||
                    binding.file.path != file.path || binding.file.sizeBytes != file.sizeBytes)) return null
            if (LocalResumeIdentity.read(info) != (owner ?: TorrentIdentity(key, null)) ||
                !registrationCurrent(row)) return null
            val definition = if (owner == null) null else {
                if (owner.legacyLocator() != key) return null
                binding?.definition ?: run {
                    val bytes = (resumeEvents as? LocalResumeDatabase)?.retainedMetainfo(key) ?: return null
                    LocalResumeIdentity.verifyV2Definition(bytes, info)?.takeIf { it.identity == owner } ?: return null
                }
            }
            val storage = info.files()
            val content = files.iterator()
            // BEP 47 pad files hold no bytes on disk: they become zero-filled virtual spans (negative index).
            val spans = (0 until storage.numFiles()).map { native ->
                if (storage.padFileAt(native)) LocalArchivePiecePlan.Span(LocalTransferFile(-1 - native, "",
                    storage.fileSize(native), storage.fileSize(native), wanted = true), storage.fileOffset(native))
                else {
                    val observed = content.takeIf { it.hasNext() }?.next()?.takeIf { it.index == native } ?: return null
                    LocalArchivePiecePlan.Span(observed, storage.fileOffset(native))
                }
            }
            if (content.hasNext() || binding != null && !row.matchesRegistration(active())) return null
            if (!LocalPreviewSource.valid(info.totalSize(), info.pieceLength(), info.numPieces(), spans)) return null
            val count = info.numPieces()
            LocalPreviewSource(row.nativeReviewToken, file, info.totalSize(), info.pieceLength(), count, spans, { piece ->
                if (piece !in 0 until count) null else try {
                    info.hashForPiece(piece).toHex().lowercase(Locale.ROOT).takeIf { it.length == 40 }
                } catch (_: Exception) { null }
            }, row.savePath, definition)
        }
    } catch (_: Exception) { null }

    /** F09.02: a preview id that owns its own piece demand until [releasePreview]. */
    @Synchronized
    internal fun openPreview(infoHash: String, token: String, binding: LocalPreviewSource): Long? = try {
        val key = normal(infoHash)
        val handle = synchronized(handles) { handles[key] }?.takeIf { started && it.isValid } ?: return null
        val id = nextPreviewId++
        previewDemands[id] = PreviewDemand(key, handle, token, binding)
        id
    } catch (_: Exception) { null }

    /**
     * F09.02: hurry the missing pieces of [needed] (soonest first) and then [ahead], each by a piece deadline, and
     * return the pieces of [needed] still missing. Pieces already verified are never touched, and nothing is asked
     * of a piece libtorrent would not download anyway (priority 0). Null when the preview was released, the
     * transfer changed or stopped.
     */
    @Synchronized
    internal fun previewDemand(id: Long, needed: List<Int>, ahead: List<Int>): Set<Int>? = try {
        val demand = previewDemands[id] ?: return null
        synchronized(handles) {
            val handle = handles[demand.key]?.takeIf { started && it.isValid && it === demand.handle } ?: return null
            val status = snapshot(demand.key, handle, readTrackers = false, readAvailability = false) ?: return null
            if (status.stopped || status.nativeReviewToken != demand.token || status.error != null) return null
            val binding = demand.binding
            if (status.savePath != binding.place || status.verifiedV2Identity != binding.definition?.identity ||
                binding.token != demand.token || handle.filePriority(binding.file.index) == Priority.IGNORE ||
                shareModeHeld(demand.key, handle)) return null
            val count = handle.torrentFile()?.numPieces() ?: return null
            // A seek moves the demand: pieces this reader hurried for an earlier read and no longer needs get their
            // deadline reset and their priority back (unless another open preview still holds them), so an old
            // read-ahead never outranks the place being read now, nor keeps downloading out of order.
            val current = (needed + ahead).toSet()
            val heldElsewhere = previewDemands.filter { (other, d) -> other != id && d.key == demand.key }
                .flatMap { it.value.priorities.keys }.toSet()
            demand.priorities.keys.filter { it !in current }.forEach { piece ->
                val before = demand.priorities.remove(piece) ?: return@forEach
                if (piece in heldElsewhere) return@forEach
                handle.resetPieceDeadline(piece)
                if (handle.piecePriority(piece) != before) handle.piecePriority(piece, before)
            }
            val missing = LinkedHashSet<Int>()
            (needed + ahead).forEachIndexed { order, piece ->
                if (piece !in 0 until count) return null
                if (handle.havePiece(piece)) return@forEachIndexed
                if (order < needed.size) missing += piece
                if (piece in demand.priorities) return@forEachIndexed
                // Another open preview may already have changed this piece: keep the priority read before it.
                val priority = previewDemands.values.firstNotNullOfOrNull { if (it.key == demand.key) it.priorities[piece] else null }
                    ?: handle.piecePriority(piece)
                if (priority == Priority.IGNORE) return@forEachIndexed
                demand.priorities[piece] = priority
                handle.setPieceDeadline(piece, PREVIEW_FIRST_DEADLINE_MS + order * PREVIEW_DEADLINE_STEP_MS)
            }
            missing
        }
    } catch (_: Exception) { null }

    /**
     * F09.02: end one preview's demand. Its own deadlines are reset, and any piece priority that changed while it
     * ran is put back to the value read before its first deadline. True only when a fresh read of every touched
     * piece shows its recorded priority again.
     */
    @Synchronized
    internal fun releasePreview(id: Long): Boolean {
        val demand = previewDemands.remove(id) ?: return true
        return try {
            synchronized(handles) {
                val handle = handles[demand.key]?.takeIf { it.isValid && it === demand.handle } ?: return true
                val stillHeld = previewDemands.values.filter { it.key == demand.key }.flatMap { it.priorities.keys }.toSet()
                var restored = true
                for ((piece, before) in demand.priorities) {
                    if (piece in stillHeld) continue
                    handle.resetPieceDeadline(piece)
                    if (handle.piecePriority(piece) != before) handle.piecePriority(piece, before)
                    if (handle.piecePriority(piece) != before) restored = false
                }
                restored
            }
        } catch (_: Exception) { false }
    }

    /** F09.02 read-only diagnostic: libtorrent's current priority for every piece, or null. */
    @Synchronized
    internal fun piecePriorityValues(infoHash: String): List<Int>? = try {
        val handle = synchronized(handles) { handles[normal(infoHash)] }?.takeIf { started && it.isValid } ?: return null
        handle.piecePriorities().map { it.swig().toInt() }
    } catch (_: Exception) { null }

    /** F09.02 diagnostic: pieces some open preview is hurrying now. */
    @Synchronized
    internal fun previewDemandedPieces(infoHash: String): Set<Int> {
        val key = normal(infoHash)
        return previewDemands.values.filter { it.key == key }.flatMap { it.priorities.keys }.toSet()
    }

    /**
     * F03.14: which real files share a boundary piece, read from the exact registered
     * torrent's layout, its current file priorities and one QUERY_PIECES bitfield. Read
     * only; null on any doubt (no metadata, changed handle, oversized vectors).
     */
    @Synchronized
    internal fun readSharedPieces(infoHash: String): Map<Int, LocalSharedPieces.Note>? {
        val key = normal(infoHash)
        return try {
            synchronized(handles) {
                val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
                val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
                if (identity(info) != key) return null
                val pieces = info.numPieces()
                if (pieces !in 1..LocalVerifiedPieceMap.MAX_PIECES) return null
                val layout = LocalNativePieceEvidence.fileLayout(info, pieces) ?: return null
                val priorities = handle.filePriorities()
                if (priorities.size != layout.fileSizes.size) return null
                val notes = handle.withOwnedPieceStatus { _, bits ->
                    if (bits.size() != pieces) return null
                    LocalSharedPieces.notes(layout, { priorities[it] != org.libtorrent4j.Priority.IGNORE }, bits::getBit)
                }
                if (handles[key] !== handle) null else notes
            }
        } catch (_: Exception) { null }
    }

    /**
     * Bounded F04.14 diagnosis. Review the exact registration and Place on both
     * sides. Optional reads are point-in-time native picker/layout evidence.
     * No network requests, writes, disk reads or automatic polling.
     */
    @Synchronized
    internal fun readVerifiedPieceMap(infoHash: String, expectedToken: String,
                                      expectedPlace: String, expectedV2: TorrentIdentity? = null): LocalVerifiedPieceMap? {
        val key = normal(infoHash)
        if (expectedToken.isBlank() || expectedPlace.isBlank()) return null
        return try {
            synchronized(handles) {
                val handle = handles[key]?.takeIf { started && it.isValid } ?: return null
                fun matchesRegistration() = handle.isValid && nativeReviewTokens[key] == expectedToken &&
                    handle.savePath() == expectedPlace
                if (!matchesRegistration()) return null
                fun admits(status: TorrentStatus): Boolean {
                    when (status.state()) {
                        TorrentStatus.State.DOWNLOADING, TorrentStatus.State.FINISHED, TorrentStatus.State.SEEDING -> Unit
                        else -> return false
                    }
                    val identity = observedStatusIdentity(key, status) ?: return false
                    if (identity.takeIf { it.v2 != null } != expectedV2) return false
                    val flags = status.runFlags()
                    return (flags.paused || !flags.stopWhenReady) &&
                        transferError(key, handle, status, nativeStatusError(status), transferCompletionHold(key, status, flags)) == null
                }
                val info = handle.torrentFile()?.takeIf { it.isValid } ?: return null
                val full = LocalResumeIdentity.read(info)
                if (full.legacyLocator() != key || full.v2 != null && full != expectedV2) return null
                val count = info.numPieces()
                if (count !in 1..LocalVerifiedPieceMap.MAX_PIECES) return null
                val observed = handle.withOwnedPieceStatus { native, bits ->
                    if (bits.size() != count || !admits(native)) return null
                    val blocks = LocalNativePieceEvidence.blocks(handle, native)
                    val available = LocalNativePieceEvidence.availability(handle, native)
                    val layout = LocalNativePieceEvidence.layout(handle, info, count)
                    LocalVerifiedPieceMap.observe(count, blocks, available, layout, bits::getBit)
                } ?: return null
                if (handles[key] !== handle || !matchesRegistration() || !handle.withBasicNativeStatus(::admits)) null
                else observed
            }
        } catch (_: Exception) { null }
    }

    /**
     * Completion status alone does not mean libtorrent's asynchronous disk
     * cache has been flushed. Before an independent SAF library publication,
     * wait for the native cache_flushed_alert for THIS exact infohash.
     *
     * A timeout, missing callback, incomplete transfer or any other error
     * blocks publication. The method never pauses/changes sharing or deletes
     * source bytes. It must be called off the Android UI thread.
     */
    fun flushCompletedForLibraryRead(infoHash: String, timeoutMs: Long = 20_000L): Boolean {
        val key = normal(infoHash)
        return pendingFlushes.flush(
            key, timeoutMs,
            currentHandle = { if (started) handles[key] else null },
            isComplete = { handle -> completedForCacheFlush(key, handle) },
            invokeNative = { it.flushCache() }
        )
    }

    private fun completedForCacheFlush(key: String, handle: TorrentHandle): Boolean = try {
        if (!handle.isValid) false else handle.withBasicNativeStatus { status ->
            val state = status.state()
            // Keep the same errors and completion holds as the full transfer row.
            // A verified-piece bitmap can outlive a failed write or a held selection.
            status.hasMetadata() && status.progressPpm() == 1_000_000 &&
                (state == TorrentStatus.State.SEEDING || state == TorrentStatus.State.FINISHED) &&
                transferError(key, handle, status, nativeStatusError(status), transferCompletionHold(key, status)) == null
        }
    } catch (_: Exception) { false }

    /** Keep libtorrent as the sole writer. The user's durable upload-only choice must
     * already exclude peer requests. Never set or clear that choice on their behalf. */
    internal fun importActivePieces(
        reviewed: LocalTransferStatus, plan: StoppedPieceComparison, missing: List<Int>,
        /** Reads one donor piece. It is verified here before every native write, never trusted. */
        donor: (Int) -> ByteArray, authorize: (Int) -> Boolean,
        beforePiece: (Int) -> Boolean = { true }, recordIntent: () -> Unit
    ): LocalCommandOutcome = recorded(reviewed.infoHash, TransferActionKind.PIECES, LocalCommandOutcome::recorded) {
        importActivePiecesNow(reviewed, plan, missing, donor, authorize, beforePiece, recordIntent)
    }

    private fun importActivePiecesNow(
        reviewed: LocalTransferStatus, plan: StoppedPieceComparison, missing: List<Int>,
        donor: (Int) -> ByteArray, authorize: (Int) -> Boolean, beforePiece: (Int) -> Boolean, recordIntent: () -> Unit
    ): LocalCommandOutcome {
        val refused = LocalCommandOutcome.REFUSED
        val uncertain = LocalCommandOutcome.UNCERTAIN
        val key = reviewed.infoHash
        if (config.stateDirectory == null || plan.identity.legacyLocator() != key ||
            plan.firstNativePiece != 0 || !plan.reconstructible || missing.size !in 1..plan.count) return refused
        val gaps = missing.toList()
        if (gaps.any { it !in 0 until plan.count } || gaps.zipWithNext().any { (a, b) -> a >= b }) return refused
        // Every piece must verify before the first one can be written.
        if (gaps.any { !plan.verifiesPiece(donor(it), it) }) return refused
        val expected = MutableList(plan.count) { true }
        gaps.forEach { expected[it] = false }
        val handle = synchronized(this) { handles[key] } ?: return refused
        val baseline = handle.status(TorrentHandle.QUERY_NAME).totalPayloadDownload()
        fun current() = if (started && handles[key] === handle && handle.isValid) handle else null
        fun eligible(): Boolean {
            val remaining = plan.missingBytes(expected) ?: return false
            if (current() == null || session.isPaused || !registrationCurrent(reviewed)) return false
            val row = snapshot(key, handle) ?: return false
            val status = handle.status(TorrentHandle.QUERY_NAME)
            if (!reviewed.matchesRegistration(row) || row.error != null || row.identityUnresolved ||
                row.stopped || row.automaticallyManaged || row.waitingForSlot || row.selectionHeld ||
                row.stopsAfterCheck || !row.uploadOnly || !row.uploadOnlyChosen ||
                row.payloadDownloadedBytes != reviewed.payloadDownloadedBytes ||
                status.totalPayloadDownload() != baseline || row.wantedBytes != plan.size.toLong() ||
                row.doneBytes != row.wantedBytes - remaining ||
                !independentBacking(row, donor = false)) return false
            if (remaining > 0 && (row.state != LocalTransferState.DOWNLOADING ||
                    LocalNativePieceEvidence.blocks(handle, status)?.isEmpty() != true)) return false
            val pieces = swarmSearchPieces(plan.identity, reviewed.nativeReviewToken, reviewed.savePath) ?: return false
            return pieces == expected
        }
        fun flush() = pendingFlushes.flush(key, 20_000L, currentHandle = ::current,
            isComplete = { eligible() }, requireFresh = true, invokeNative = { it.flushCache() })
        if (!flush()) return refused
        // A flush and a resume save after every piece would take hours for a large file. One flush still has to fit its time.
        val checkpoint = minOf(plan.size / 128, 64L * 1024 * 1024)
        var unsaved = 0L
        try {
            for ((index, piece) in gaps.withIndex()) {
                // Pause only between native writes, outside the engine monitor. Revalidate on return.
                if (!beforePiece(index)) return if (index == 0) refused else uncertain
                val payload = donor(piece)
                if (!plan.verifiesPiece(payload, piece)) return if (index == 0) refused else uncertain
                synchronized(this) {
                    if (index == 0) {
                        if (!eligible() || !authorize(0)) return refused
                        recordIntent()
                    }
                    if (!eligible() || !authorize(index) || handle.havePiece(piece))
                        return if (index == 0) refused else uncertain
                    // No overwrite_existing. Never repeat a request after JNI entry.
                    handle.addPiece(piece, payload)
                }
                val deadline = System.nanoTime() + 20_000_000_000L
                while (!synchronized(this) { current() != null && handle.havePiece(piece) }) {
                    if (System.nanoTime() >= deadline || synchronized(this) { current() == null }) return uncertain
                    Thread.sleep(30)
                }
                expected[piece] = true
                unsaved += payload.size
                if (unsaved < checkpoint && index < gaps.lastIndex) continue
                // The next piece cannot inherit an earlier asynchronous cache acknowledgment.
                if (!flush() || !saveResumeDataFor(key, 5_000L, handle)) return uncertain
                unsaved = 0
            }
        } finally {
            // However this ends, keep what was already verified, so a later start does not need it again.
            if (unsaved > 0 && pendingFlushes.flush(key, 20_000L, currentHandle = ::current,
                    isComplete = { current() != null && registrationCurrent(reviewed) }, requireFresh = true,
                    invokeNative = { it.flushCache() })) saveResumeDataFor(key, 5_000L, handle)
        }
        return synchronized(this) {
            if (eligible()) LocalCommandOutcome.VERIFIED else uncertain
        }
    }

    /** A partial reconstruction has its own exact bitmap. It grants no complete-file read permission. */
    internal fun checkpointStoppedReconstruction(reviewed: LocalTransferStatus, pieces: List<Boolean>): Boolean =
        pieces.any { it } && checkpointStoppedSwarm(reviewed, pieces)

    /** A Stop before the first piece can prove a zero map, never reconstruction success. */
    internal fun checkpointStoppedSwarm(reviewed: LocalTransferStatus, pieces: List<Boolean>): Boolean {
        val key = reviewed.infoHash
        if (pieces.isEmpty() || pieces.size > StoppedPieceComparison.SEARCH_PIECES ||
            pieces.none { it } && reviewed.doneBytes != 0L) return false
        val owner = reviewed.verifiedV2Identity ?: TorrentIdentity(key, null)
        fun matches(): Boolean {
            val row = status(key) ?: return false
            return reviewed.matchesRegistration(row) && row.stopped && row.error == null && !row.automaticallyManaged &&
                !row.waitingForSlot && row.savePath == reviewed.savePath && row.doneBytes == reviewed.doneBytes &&
                row.wantedBytes == reviewed.wantedBytes && row.state == reviewed.state &&
                swarmSearchPieces(owner, reviewed.nativeReviewToken, reviewed.savePath) == pieces &&
                registrationStillStopped(reviewed)
        }
        val handle = synchronized(this) {
            if (!registrationCurrent(reviewed) || !matches()) return false
            handles[key] ?: return false
        }
        if (!pendingFlushes.flush(key, 20_000L,
                currentHandle = { if (started) handles[key]?.takeIf { it == handle } else null },
                isComplete = { matches() }, requireFresh = true, invokeNative = { it.flushCache() })) return false
        if (!matches() || !saveResumeDataFor(key, 5_000L, handle)) return false
        return synchronized(this) {
            if (handles[key] !== handle || !registrationCurrent(reviewed)) return false
            withStoredResume(key) { saved ->
                val info = saved.torrentInfo?.takeIf { it.isValid } ?: return@withStoredResume false
                val have = saved.swig().get_have_pieces()
                try {
                    LocalResumeIdentity.read(info) == owner && LocalResumeIdentity.read(saved.infoHashes) == owner &&
                        File(saved.savePath) == File(reviewed.savePath) &&
                        saved.flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.PAUSED) &&
                        !saved.flags.hasNativeFlag(org.libtorrent4j.TorrentFlags.AUTO_MANAGED) &&
                        info.numPieces() == pieces.size && savedPieceWidth(pieces.size, have.size(), have::get_bit) &&
                        pieces.indices.all { have.get_bit(it) == pieces[it] } && matches()
                } finally {
                    have.delete()
                }
            } == true
        }
    }

    /**
     * A fresh native cache witness for a bounded, exact subset of wanted,
     * nonempty, fully piece-verified files. May be used on an unfinished
     * torrent, but does not grant byte access, extraction, or publication.
     * Reject an old pending flush, changed registration/root/file rows and
     * any file that loses verification before the callback's readback.
     * Call off main; no native engine monitor held while waiting.
     */
    internal fun flushVerifiedFilesForRead(
        infoHash: String,
        expectedNativeToken: String,
        expectedSavePath: String,
        expectedFiles: List<LocalTransferFile>,
        timeoutMs: Long = 20_000L
    ): Boolean {
        val reviewed = expectedFiles.toList()
        if (timeoutMs !in 1L..30_000L || expectedNativeToken.isBlank() ||
            !File(expectedSavePath).isAbsolute || reviewed.size !in 1..512 ||
            reviewed.map { it.index }.toSet().size != reviewed.size ||
            reviewed.map { it.path }.toSet().size != reviewed.size ||
            reviewed.any { !it.wanted || it.sizeBytes <= 0 || it.doneBytes != it.sizeBytes })
            return false
        val key = normal(infoHash)
        return pendingFlushes.flush(
            key, timeoutMs,
            currentHandle = { if (started) handles[key] else null },
            isComplete = {
                val inventory = readVerifiedFileInventory(key)
                if (inventory == null || inventory.status.nativeReviewToken != expectedNativeToken ||
                    inventory.status.savePath != expectedSavePath) false
                else inventory.containsReviewedFiles(reviewed)
            },
            requireFresh = true,
            invokeNative = { it.flushCache() }
        )
    }

    private fun TorrentHandle.saveFlushedResume() {
        val flags = TorrentHandle.SAVE_INFO_DICT.or_(TorrentHandle.FLUSH_DISK_CACHE)
        try {
            saveResumeData(flags)
        } finally {
            flags.delete()
        }
    }

    /**
     * Persist the exact current job after a user-confirmed Stop, before the UI
     * offers crash/relaunch recovery as settled. Unlike the periodic bulk save,
     * this never waits for unrelated torrents and cannot acknowledge a replaced
     * native handle. A callback counts only after the resume-store commit succeeds.
     *
     * This must run off the Android UI thread. Failure or timeout is UNKNOWN
     * durability, never permission to retry Start/Stop or delete any payload.
     */
    fun saveResumeDataFor(infoHash: String, timeoutMs: Long = 3_000): Boolean =
        saveResumeDataFor(infoHash, timeoutMs, expectedHandle = null)

    private fun saveResumeDataFor(
        infoHash: String, timeoutMs: Long, expectedHandle: TorrentHandle?,
        promotion: LocalRetainedFileMap.Record? = null,
        expectedStop: LocalTransferStatus? = null,
        beforeSave: (() -> Boolean)? = null
    ): Boolean {
        require(timeoutMs in 0L..30_000L)
        val key = normal(infoHash)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0L)
        val (handle, prior) = synchronized(this) {
            if (config.stateDirectory == null || !started) return false
            synchronized(handles) {
                val exact = handles[key]?.takeIf { runCatching { it.isValid }.getOrDefault(false) }
                    ?: return false
                if (expectedHandle != null && exact != expectedHandle) return false
                exact to pendingSaves.pendingFor(key, exact)
            }
        }
        // A metadata-triggered save may have been requested BEFORE the Stop.
        // Joining it is not evidence of the stopped state; wait until it
        // settles, then ask libtorrent for a *new* post-Stop snapshot.
        if (prior != null) {
            try {
                if (!prior.awaitSettled(remaining())) return false
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        // Register under the Remove / Close monitor, but NEVER await an
        // asynchronous JNI alert while holding the engine or handles lock.
        val request = synchronized(this) {
            if (config.stateDirectory == null || !started) return false
            // A prior save can settle while waiting outside the engine monitor.
            if (beforeSave != null && !beforeSave()) return false
            synchronized(handles) {
                if (handles[key] != handle ||
                    !runCatching { handle.isValid }.getOrDefault(false)) return false
                if (layouts.staged(key) !== promotion || layouts.isIndeterminate(key) ||
                    magnetSelectOnly.containsKey(key)) return false
                if (expectedStop != null) {
                    val current = snapshot(key, handle)
                    if (!expectedStop.sameLifecycleOwner(current) || current?.stopped != true) return false
                }
                pendingSaves.acquire(key, handle, promotion) {
                    // libtorrent's documented cache-flush flag prevents a
                    // post-Stop fast-resume snapshot from racing disk writes
                    // and retaining inconsistent payload modification times.
                    handle.saveFlushedResume()
                }
            }
        }
        return try {
            request.awaitConfirmed(remaining()) && (expectedStop == null || synchronized(this) {
                val current = status(key)
                handles[key] == handle && expectedStop.sameLifecycleOwner(current) && current?.stopped == true
            })
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * Ask libtorrent for fresh resume data for every transfer and write each
     * atomically. Returns how many were confirmed before the timeout.
     */
    fun saveResumeData(timeoutMs: Long = 5_000): Int {
        // Register under the same engine monitor as Remove/Close so a save
        // cannot be issued on a handle already retired from the session.
        // Release the monitor before awaiting native alerts.
        val requests = synchronized(this) {
            if (config.stateDirectory == null || !started) return 0
            val targets = synchronized(handles) {
                handles.toList().filterNot { layouts.isStaged(it.first) || magnetSelectOnly.containsKey(it.first) }
            }
            targets.map { (key, handle) ->
                pendingSaves.acquire(key, handle) {
                    handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                }
            }
        }
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000
        return requests.count {
            try {
                it.awaitConfirmed(maxOf(0, deadline - System.nanoTime()))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!started) return
        pendingPeerNetworkReadback = null
        dhtReadbackGeneration++
        peerReview.invalidate()
        val previousStatistics = sessionStatistics
        sessionStatistics = null
        previousStatistics?.close()
        // Never join: a timer blocked on the handles monitor sees !started or no handles.
        checkpointTimer?.shutdownNow()
        checkpointTimer = null
        if (resumeEvents?.uncertain == true) recoverSaving()
        saveResumeData()
        pendingSaves.cancelAll()
        pendingFlushes.cancelAll()
        synchronized(handles) {
            handles.clear()
            browserSessions.clear()
        }
        unopenedMagnets.clear()
        registrations.closing()
        nativeStopping = true
        session.stop()
        appliedRoute = null
        appliedPeerProxy = null
        proxyReadbackHeld = false
        // The old alert thread is joined. An unresolved receipt stays unknown
        // forever and cannot consume an alert belonging to a later session.
        pendingNativeDeletions.values.forEach { it.completion.complete(null) }
        pendingNativeDeletions.clear()
        pendingVerifiedAdds.clear()
        unconfirmedVerifiedAdds.clear()
        unresolvedVerifiedRestores.clear()
        resumeEvents?.close()
        resumeEvents = null
        resumeRecovery.clear()
        retiredNativeHandles.clear()
        synchronized(webSeedFailures) { webSeedFailures.clear() }
        registrations.closed()
        // The native session has stopped before its in-process path claims
        // are discarded. This does not grant ownership to any restored job.
        checkedPayloadReservations.clear()
        started = false
    }

    /** Restore verified current snapshots, including migrated pre-upgrade state. */
    /**
     * Re-admit, stopped, each magnet that was still fetching metadata when the engine last stopped.
     * A record whose job the resume store already restored (metadata was saved, then the process
     * ended before the record was cleared) is retired. A record that cannot be read or admitted is
     * kept on disk and shown as a restore problem; it is never deleted here.
     */
    private fun restorePendingMagnets() {
        val pending = pendingMagnets.inventory()
        if (pending == null) {
            restoreProblems = restoreProblems + tr("engine.local_torrent_engine.saved_pending_magnets_could_not_be_inspected",
                "Saved pending magnets could not be inspected. Their records were kept.")
            return
        }
        if (pending.isEmpty()) return
        val problems = restoreProblems.toMutableList()
        for ((key, entry) in pending) {
            val label = tr("engine.local_torrent_engine.magnet_still_fetching_details",
                "Magnet still fetching details ({key}…)",
                key.take(12))
            if (entry == null || magnetIdentity(entry.magnet) != key) {
                val problem = tr("engine.local_torrent_engine.its_saved_record_could_not_be_verified",
                    "{label}: its saved record could not be verified",
                    label)
                problems += problem
                if (entry == null && !handles.containsKey(key)) {
                    pendingMagnets.unopenedDigest(key)?.let { unopenedMagnets[key] = UnopenedMagnet(it, problem) }
                }
                continue
            }
            val existing = handles[key]
            if (existing != null) {
                val cleared = try {
                    val info = requireNotNull(existing.torrentFile())
                    val digest = requireNotNull(pendingMagnets.witness(entry))
                    val checkpoint = requireNotNull(resumeEvents?.current(key))
                    // Older snapshots can only reconcile a bare v1 request. Extra fields
                    // (especially a file subset) need proof of the exact original intent.
                    LocalRetainedFileMap.Fields(checkpoint).matchesMagnetRequest(digest,
                        bareLegacy = entry.orderId == null && entry.magnet == "magnet:?xt=urn:btih:$key") &&
                        pendingMagnets.clearMatching(key, LocalResumeIdentity.read(info), File(existing.savePath()), digest)
                } catch (_: Exception) { false }
                if (!cleared) problems += tr("engine.local_torrent_engine.saved_magnet_conflicts_with_a_restored_registration",
                    "{label}: saved magnet conflicts with a restored registration",
                    label)
                continue
            }
            val result = try {
                admitMagnet(entry.magnet, entry.saveDirectory, emptyList(), autoStartAfterMetadata = false, restoring = true, orderId = entry.orderId)
            } catch (failure: Exception) { LocalAddResult.Refused(failure.message ?: tr("engine.local_torrent_engine.could_not_be_added",
                "could not be added")) }
            if (result is LocalAddResult.Refused) problems += "$label: ${result.reason}"
        }
        restoreProblems = problems
    }

    internal class ReturningMagnet internal constructor(val request: LocalPendingRequest, val place: File,
                                                        internal val attempt: Any)

    private fun returnedEntry(key: String, record: UnopenedMagnet): LocalPendingMagnets.Entry? {
        if (!started || handles.containsKey(key) || resumeEvents?.canRegister(key) != true) return null
        return pendingMagnets.returned(key, record.digest)
    }

    /** No native admission, contact, or record change during review. Only the original
     * folder-bound record can match the digest of a missed cold registration. */
    @Synchronized
    internal fun returningMagnets(): List<ReturningMagnet> = unopenedMagnets.mapNotNull { (key, record) ->
        val entry = returnedEntry(key, record) ?: return@mapNotNull null
        val selected = LocalMagnetSelection.parse(entry.magnet) ?: return@mapNotNull null
        val request = LocalPendingRequest(key, TorrentMagnetTopics.parse(entry.magnet).btmh,
            LocalMagnetSelection.describe(selected), false)
        ReturningMagnet(request, entry.saveDirectory, record)
    }

    @Synchronized
    internal fun registerReturnedMagnet(review: ReturningMagnet): LocalCommandOutcome {
        val key = review.request.v1
        val record = unopenedMagnets[key]?.takeIf { it === review.attempt } ?: return LocalCommandOutcome.REFUSED
        val entry = returnedEntry(key, record) ?: return LocalCommandOutcome.REFUSED
        if (entry.saveDirectory != review.place) return LocalCommandOutcome.REFUSED
        // Consume before JNI. An uncertain outcome never enables a second dispatch.
        unopenedMagnets.remove(key)
        val result = admitMagnet(entry.magnet, entry.saveDirectory, emptyList(),
            autoStartAfterMetadata = false, restoring = true, reviewedDigest = record.digest, orderId = entry.orderId)
        if (result is LocalAddResult.Refused) return LocalCommandOutcome.REFUSED
        if (result !is LocalAddResult.FetchingMetadata || !result.status.stopped) return LocalCommandOutcome.UNCERTAIN
        val actual = pendingRequest(key, result.status.nativeReviewToken, entry.saveDirectory.path)
            ?: return LocalCommandOutcome.UNCERTAIN
        if (actual.startRequested || actual.proposedV2 != review.request.proposedV2 ||
            actual.indices != review.request.indices) return LocalCommandOutcome.UNCERTAIN
        restoreProblems = restoreProblems.filterNot { it === record.problem }
        return LocalCommandOutcome.VERIFIED
    }

    private fun restore(store: LocalResumeStore) {
        val problems = ArrayList<String>(store.problems())
        if (store is LocalResumeDatabase) unresolvedVerifiedRestores.addAll(store.savedV2Keys())
        // The engine owns the store while starting. Each owned payload can
        // be released after its admission.
        for (key in store.restorableKeys()) {
            val bytes = store.current(key)
            val problem = if (bytes == null) store.savedSourceName(key) else admitStoredRecord(store, key, bytes)
            if (problem != null) problems += problem
        }
        restoreProblems = problems
    }

    /**
     * Admit one saved snapshot as a stopped native registration; null on success, else the
     * problem to show. Shared by cold restore and the reviewed per-file relink so that a
     * mapped layout has exactly one admission path. A single invalid native record must not
     * abort restoration of unrelated, valid transfers; every failed input is preserved on disk.
     */
    private fun admitStoredRecord(store: LocalResumeStore, key: String, bytes: ByteArray): String? {
        readNativeResume<Unit>(bytes) { raw ->
            return admitDecodedRecord(store, key, bytes, AddTorrentParams(raw))
        }
        return store.savedSourceName(key)
    }

    private fun admitDecodedRecord(store: LocalResumeStore, key: String, bytes: ByteArray, params: AddTorrentParams): String? {
        // libtorrent can restore renamed backing files while torrentFile()
        // continues to report the declared paths, and its own export loses the
        // torrent-folder component of a mapped path. Admit a native map only when
        // Chunks' retained exact record covers it; that record, not the native
        // export, becomes the effective layout. Anything else stays refused.
        val fields = LocalRetainedFileMap.Fields(bytes)
        val retained = try { retainedLayout(fields, params) } catch (failure: Exception) { Result.failure(failure) }
        if (retained.isFailure) return tr("engine.local_torrent_engine.native_file_layout_is_unsupported",
            "{savedSourceName} (native file layout is unsupported)",
            store.savedSourceName(key))
        val record = retained.getOrNull()
        var unresolvedRename: String? = null
        record?.let { params.swig().replaceRenamedFiles(it.nativeOverrides) }
        // The saved verified-piece claim, read from the record itself rather
        // than from asynchronous post-add native state.
        val claimed = try { org.libtorrent4j.PieceIndexBitfield(params.swig().get_have_pieces()) }
            catch (_: Exception) { null }
        val restored: TorrentHandle
        val admission: Result<LocalEffectivePayloadRoster>
        try {
            restored = try {
                val expected = params.torrentInfo?.takeIf { it.isValid }?.let { info ->
                    confirmedRestoredIdentity(store, key, bytes, params, info)
                }
                if (expected == null) null
                else {
                    unresolvedRename = reconcileRename(key, params, record, expected)
                    // A native lookup can alias different full v2 digests at
                    // the same 20-byte prefix. Do not adopt an existing handle.
                    params.setFlags(params.flags.or_(org.libtorrent4j.TorrentFlags.PAUSED)
                        .or_(org.libtorrent4j.TorrentFlags.DUPLICATE_IS_ERROR)
                        .or_(org.libtorrent4j.TorrentFlags.APPLY_IP_FILTER)
                        .and_(org.libtorrent4j.TorrentFlags.AUTO_MANAGED.inv()))
                    // Resume data written by an earlier build may still carry
                    // a ws:// or wss:// tracker from a magnet.
                    admitNativeTrackersOnly(params)
                    constrainPeerExchange(params)
                    val addError = error_code()
                    val handle = session.swig().add_torrent(params.swig(), addError)
                    if (addError.value() != 0 || !handle.is_valid) null
                    else {
                        val candidate = TorrentHandle(handle)
                        val actual = candidate.torrentFile()?.takeIf { it.isValid }?.let(LocalResumeIdentity::read)
                        candidate.takeIf { actual == expected }
                    }
                }
            } catch (_: Exception) { null } ?: return store.savedSourceName(key)
            nativeReviewTokens[key] = mintReviewToken()
            fields.orderId()?.let { magnetOrderIds[key] = it }
            layouts.admit(key, record)
            if (fields.needsSelectionReview) {
                val requested = fields.heldSelection()
                val detail = requested?.let { bits ->
                    runCatching {
                        val info = requireNotNull(params.torrentInfo)
                        val files = info.files()
                        val count = files.numFiles()
                        require(LocalPayloadCollisionSurvey.supportsNativeFileCount(count))
                        val wanted = BooleanArray(count) { bits[it] && !files.padFileAt(it) }
                        if (wanted.count { it } == bits.cardinality()) null else LocalMagnetSelection.mismatch(bits, wanted, restored = true)
                    }.getOrNull()
                }
                deferredStartNotices[key] = StartNotice(detail ?: (tr("engine.local_torrent_engine.the_magnets_file_selection_could_not_be",
                    "The magnet’s file selection could not be confirmed. Starting could download all files. Review files in Details " +
                    "before starting.")), true, requested)
            }
            // Install the recovery hold before publishing the handle, including when the
            // private directory is inaccessible or replaced by a link.
            shareModeRecords?.let { records ->
                if (records.present(key)) shareRecovery[key] = records.read(key)?.added ?: 0L
            }
            handles[key] = restored
            unresolvedVerifiedRestores.remove(key)
            restoredNativeJobs.add(key)
            // O216: a choice recorded before its flag reached resume data still holds after restart.
            if (uploadOnlyIntents.present(key)) restored.setFlags(org.libtorrent4j.TorrentFlags.UPLOAD_MODE)
            // Reserve before subsequent fresh checked Adds register native
            // handles. A failed reservation leaves this restored job stopped
            // and visible, with a refusal until the conflict is resolved.
            admission = reserveRestoredJobPaths(key, restored)
            if (admission.isFailure) {
                checkedStartProblems.refuseRestoredPath(key, tr("engine.local_torrent_engine.restored_path_admission_2",
                    "Restored path admission: {exceptionOrNullMessage}",
                    admission.exceptionOrNull()?.message))
            }
            // An unverified reviewed map carries no trusted pieces and Start stays refused
            // until an explicit stopped Recheck files promotes it (promoteCheckedMap).
            else if (record != null && !record.verified) layouts.holdForCheck(key)
            // Only paths the admission survey just accepted inside the Place are stat'ed.
            else if (claimed != null && restoredPayloadIsShort(restored, claimed, admission.getOrThrow())) {
                armRestoredRecheck(key, restored)
            }
        } finally {
            claimed?.swig()?.delete()
        }
        // Every reviewed layout is bound to the reviewed files, not to whatever now holds their names.
        layouts.forgetUnresolved(key)
        if (record != null) {
            val root = File(restored.savePath())
            if (record.folderCheck || !backingMatches(root, record)) {
                layouts.unresolve(key)
            } else if (record.verified && record.prior != null && admission.isSuccess) {
                // A durably promoted layout whose exact files match again. The prior layout's claim
                // goes only once the confirmed record is itself durable and read back, and the files
                // still match afterwards; anything else keeps both claims and Start refused.
                val declared = runCatching { declaredFiles(restored.torrentFile()!!.files()) }.getOrNull()
                val confirmed = record.confirmed()
                if (declared == null || !confirmedOnRestore(store, key, restored, bytes, confirmed)) {
                    layouts.holdForCheck(key)
                } else if (!backingMatches(root, confirmed)) {
                    // As on the live path: durable but no longer bound, so unresolved, both claims kept.
                    layouts.commitUnresolved(key, confirmed)
                } else if (checkedPayloadReservations.narrowTo(key, root, layoutPaths(declared, confirmed.map))) {
                    layouts.admit(key, confirmed)
                } else {
                    layouts.holdForCheck(key)
                }
            }
        }
        unresolvedRename?.let { checkedStartProblems[key] = it }
        return null
    }

    /**
     * Rewrites the exact validated restore snapshot with its confirmed record, through the same
     * exact-handle write fence as native saves, and reads it back. Cold admission runs under
     * startup ordering, so this does not wait for an asynchronous native resume alert.
     */
    private fun confirmedOnRestore(
        store: LocalResumeStore, key: String, handle: TorrentHandle, snapshot: ByteArray,
        confirmed: LocalRetainedFileMap.Record
    ): Boolean {
        if (config.stateDirectory == null || layouts.isIndeterminate(key)) return false
        val bytes = runCatching { LocalRetainedFileMap.embed(snapshot, confirmed) }.getOrNull() ?: return false
        return runCatching {
            promotionSaveFault?.invoke(key)
            var written = false
            LocalResumeWriteFence.writeIfCurrent(handles, key, handle) {
                store.save(key, bytes)
                written = true
            }
            written && store.current(key)?.let(LocalRetainedFileMap::read) == confirmed
        }.getOrDefault(false)
    }

    /**
     * The retained exact layout for a snapshot: success(null) for a declared layout,
     * success(record) when Chunks' record covers the native map, failure otherwise.
     * The native map may be absent (a snapshot written before native admission), the
     * exact record, or the pinned dependency's lossy export of that record.
     */
    private fun retainedLayout(fields: LocalRetainedFileMap.Fields, params: AddTorrentParams): Result<LocalRetainedFileMap.Record?> {
        val native = params.swig().get_renamed_files().entries.associate { (k, v) -> k as Int to v as String }
        val record = fields.readMap()
        if (record == null) {
            return if (native.isEmpty() && !fields.hasRetainedMap) Result.success(null)
                else Result.failure(IllegalStateException(tr("engine.local_torrent_engine.unreviewed_native_file_layout",
                    "Unreviewed native file layout")))
        }
        if (!params.swig().getPart_file_dir().isEmpty())
            return Result.failure(IllegalStateException(tr("engine.local_torrent_engine.mapped_layout_with_a_part_file_folder",
                "Mapped layout with a part-file folder")))
        val info = params.torrentInfo?.takeIf { it.isValid }
            ?: return Result.failure(IllegalStateException(tr("engine.local_torrent_engine.mapped_layout_without_metadata",
                "Mapped layout without metadata")))
        val declared = declaredFiles(info.files())
        LocalRetainedFileMap.problem(record.map, declared, record.returned)?.let { return Result.failure(IllegalStateException(it)) }
        val folder = LocalRetainedFileMap.torrentFolder(declared)
        return if (native.isEmpty() || native == record.nativeOverrides ||
            native == LocalRetainedFileMap.nativeExportForm(record.nativeOverrides, folder)) Result.success(record)
            else Result.failure(IllegalStateException(tr("engine.local_torrent_engine.native_file_layout_differs_from_the_reviewed",
                "Native file layout differs from the reviewed record")))
    }

    private fun declaredFiles(files: org.libtorrent4j.FileStorage): List<LocalEffectivePayloadRoster.DeclaredFile> {
        val count = files.numFiles()
        require(LocalPayloadCollisionSurvey.supportsNativeFileCount(count)) { tr("engine.local_torrent_engine.torrent_file_count_is_unsupported",
            "Torrent file count is unsupported") }
        return List(count) { index ->
            LocalEffectivePayloadRoster.DeclaredFile(
                files.filePath(index), files.fileOffset(index), files.fileSize(index), files.padFileAt(index),
                files.fileFlags(index).and_(org.libtorrent4j.FileStorage.FLAG_SYMLINK).non_zero()
            )
        }
    }

    private fun confirmedRestoredIdentity(
        store: LocalResumeStore, key: String, bytes: ByteArray, params: AddTorrentParams, info: TorrentInfo
    ): TorrentIdentity? {
        val observed = LocalResumeIdentity.read(info)
        if (observed.legacyLocator() != key) return null
        val bound = store.boundIdentity(key)
        if (bound != null && bound != observed) return null
        if (store !is LocalResumeDatabase || bound != null && observed.v2 == null) return observed
        if (observed.v2 != null) {
            val retained = store.retainedMetainfo(key)
            if (retained != null) {
                val verified = LocalResumeIdentity.verifyV2Definition(retained, info)?.identity ?: return null
                return verified.takeIf { LocalResumeIdentity.restoreInitialPieceLayers(params, retained, verified) }
            }
        }
        val metainfo = LocalResumeIdentity.exportNativeMetainfo(params)
            ?: (if (observed.v2 != null) LocalResumeIdentity.verifiedInfoSection(info) else null)
            ?: return observed
        // Keep legacy resume bytes that cannot be independently rebound. A valid
        // native export may carry the exact info and layer bytes needed at the next cold restore.
        val boundNow = if (observed.v2 == null) {
            val verified = LocalResumeIdentity.verifyLegacyV1Definition(metainfo, observed) ?: return observed
            store.bindVerifiedIdentity(key, bytes, verified)
        } else {
            val verified = LocalResumeIdentity.verifyV2Definition(metainfo, info) ?: return observed
            store.bindVerifiedIdentity(key, bytes, verified.identity, metainfo)
        }
        return observed.takeIf { boundNow }
    }

    /** Diagnostic: Starts that found saved pieces missing on disk and re-hashed first. */
    internal val startPayloadRechecks: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Diagnostic: restored jobs whose saved pieces were missing on disk and were re-hashed. */
    internal val restoredPayloadRechecks: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun restoredPayloadIsShort(
        handle: TorrentHandle,
        pieces: org.libtorrent4j.PieceIndexBitfield,
        roster: LocalEffectivePayloadRoster? = null,
        key: String? = null,
        refuseUnknown: Boolean = false
    ): Boolean = try {
        val info = handle.torrentFile()
        val savedPieceCount = pieces.size()
        if (info == null || !info.isValid) refuseUnknown
        else if (refuseUnknown && savedPieceCount != info.numPieces()) true
        else if (pieces.isNoneSet()) false
        else {
            val files = info.files()
            val count = files.numFiles()
            check(roster == null || roster.files.size >= count)
            val root = File(handle.savePath())
            LocalRestoredPayloadShortfall.firstShortFile(
                pieceLength = files.pieceLength().toLong(),
                claimedPieceCount = minOf(savedPieceCount, files.numPieces()),
                fileCount = count,
                isPad = { roster?.files?.get(it)?.declared?.padding ?: files.padFileAt(it) },
                sizeAt = { roster?.files?.get(it)?.declared?.size ?: files.fileSize(it) },
                offsetAt = { roster?.files?.get(it)?.declared?.offset ?: files.fileOffset(it) },
                havePiece = { pieces.getBit(it) }
            ) { index ->
                try {
                    val relative = if (roster != null) requireNotNull(roster.files[index].backingPath)
                        else if (key != null) backingPath(key, files, index) else files.filePath(index)
                    val path = File(root, relative).toPath()
                    val attributes = Files.readAttributes(path,
                        java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (attributes.isRegularFile) attributes.size() else null
                } catch (_: Exception) { null }
            } != null
        }
    } catch (_: Exception) { refuseUnknown }

    /**
     * libtorrent's own stopped recheck, as Recheck files does: it re-hashes
     * what is really on disk and pauses itself when the check ends, with no
     * peer or payload traffic. Progress then reflects only verified bytes.
     */
    private fun armRestoredRecheck(key: String, handle: TorrentHandle) {
        if (StoppedCheck.begin(handle.stoppedCheck(), queueCheck = true)) restoredPayloadRechecks += key
        else checkedStartProblems[key] = tr("engine.local_torrent_engine.restored_files_are_shorter_than_their_saved",
            "Restored files are shorter than their saved progress and could not be rechecked")
    }

    /** Append through an exclusive original descriptor; never replace a known path. */
    /**
     * A magnet whose metadata is hybrid or v2 gains its durable full identity as soon as
     * the native definition is complete. That needs its piece layers, which a magnet may only
     * have after downloading. Until then the row stays unbound, and the next save or cold
     * restore retries. Binding never changes the saved bytes; a failed proof binds nothing.
     */
    private fun bindMetadataIdentity(key: String, bytes: ByteArray, params: AddTorrentParams, info: TorrentInfo) {
        val store = resumeEvents as? LocalResumeDatabase ?: return
        try {
            val observed = LocalResumeIdentity.read(info)
            if (observed.v2 == null || observed.legacyLocator() != key || store.boundIdentity(key) != null) return
            val metainfo = LocalResumeIdentity.exportNativeMetainfo(params)
                ?: LocalResumeIdentity.verifiedInfoSection(info) ?: return
            val verified = LocalResumeIdentity.verifyV2Definition(metainfo, info) ?: return
            store.bindVerifiedIdentity(key, bytes, verified.identity, metainfo)
        } catch (_: java.io.IOException) {
            // The saved resume is unchanged; an uncertain binding is reconciled at the next open.
        }
    }

    /** Resume snapshots refused because they stay above the store limit without leaf hashes. */
    private val oversizedResumeRefusals = java.util.concurrent.atomic.AtomicInteger()
    internal val oversizedResumeRefusalCount: Int get() = oversizedResumeRefusals.get()
    /** Snapshots that were saved without their v2 Merkle leaf hashes to fit the store. */
    private val trimmedResumeSaves = java.util.concurrent.atomic.AtomicInteger()
    internal val trimmedResumeSaveCount: Int get() = trimmedResumeSaves.get()

    /**
     * libtorrent#8012: libtorrent persists every verified 16 KiB block hash of a v2 or hybrid
     * torrent (about 2 KiB of resume data per MiB of payload), so a fully verified torrent of
     * roughly 8 GiB or more exceeds the resume store's snapshot limit and could not be saved.
     * When, and only when, a snapshot is over [LocalEngineConfig.resumeSnapshotLimitBytes], drop
     * the stored Merkle hashes of files whose every piece is already verified. Their piece-level
     * verification ("pieces") stays; incomplete files keep theirs, so pieces still to download
     * are verified exactly as before. A restored seed is not rechecked and still serves v2 peers
     * (proven by LocalLargeV2ResumeTest). Returns null when the snapshot still does not fit; the
     * caller then keeps the previous verified snapshot.
     */
    internal fun persistableResume(params: AddTorrentParams): ByteArray? {
        val limit = config.resumeSnapshotLimitBytes
        params.nativeResumeBytes(limit)?.let { return it }
        if (!params.trimVerifiedResumeTrees()) return null
        return params.nativeResumeBytes(limit)?.also { trimmedResumeSaves.incrementAndGet() }
    }

    private fun writeResume(key: String, bytes: ByteArray) {
        if (config.stateDirectory == null) return
        // The durable record may already hold a different layout than this handle's.
        if (layouts.isIndeterminate(key)) return
        checkNotNull(resumeEvents) { tr("engine.local_torrent_engine.resume_store_is_not_initialized", "Resume store is not initialized") }.save(key, bytes)
    }

    private fun observedIdentity(hash: String, hashes: org.libtorrent4j.InfoHash): TorrentIdentity? = try {
        val native = LocalResumeIdentity.read(hashes)
        val bound = resumeEvents?.boundIdentity(hash)
        native.takeIf {
            it.legacyLocator() == hash && (it == bound || it.v2 == null && bound == null)
        }
    } catch (_: Exception) { null }

    private fun observedStatusIdentity(hash: String, status: TorrentStatus): TorrentIdentity? =
        if (status.hasMetadata()) observedIdentity(hash, status.infoHashes) else null

    private fun snapshot(
        hash: String,
        handle: TorrentHandle,
        readTrackers: Boolean = true,
        readAvailability: Boolean = true,
        uploadChoices: Set<String>? = null
    ): LocalTransferStatus? {
        if (!handle.isValid) return null
        // TorrentHandle.savePath() is another whole status query, so the list asks for the path with the rest.
        val row = TorrentHandle.QUERY_NAME.or_(TorrentHandle.QUERY_SAVE_PATH)
        return try {
            val fields = if (readAvailability) row.or_(TorrentHandle.QUERY_DISTRIBUTED_COPIES) else row
            try {
                handle.withOwnedStatus(fields) {
                    projectTransferStatus(hash, handle, it, readTrackers, readAvailability, savePath = it.swig().save_path,
                        uploadChoices = uploadChoices)
                }
            } finally {
                if (fields !== row) fields.delete()
            }
        } finally {
            row.delete()
        }
    }

    private fun nativeStatusError(status: TorrentStatus): String? =
        status.errorCode()?.takeIf { it.isError }?.message

    private fun transferCompletionHold(
        hash: String, status: TorrentStatus, flags: NativeObservedRunFlags = status.runFlags()
    ): String? =
        LocalCompletionEvidence.hold(status, flags.shareMode) ?: if (shareRecoveryPending(hash, status))
            tr("engine.local_torrent_engine.share_mode_recovery_is_pending_check_the",
                "Share mode recovery is pending. Check the recorded file choices before starting.") else null

    private fun transferError(
        hash: String, handle: TorrentHandle, status: TorrentStatus, nativeError: String?, completionHold: String?
    ): String? = checkedStartProblems[hash] ?: magnetCollisionProblems[hash] ?: nativeError
        ?: storageFileErrors[hash]?.takeIf { it.first == handle }?.second
        ?: completionHold
        ?: if (!status.hasMetadata() && hash in rejectedMetadata)
            tr("engine.local_torrent_engine.peer_metadata_failed_verification_waiting_for_matching",
                "Peer metadata failed verification. Waiting for matching metadata before downloading.") else null

    private fun projectTransferStatus(
        hash: String,
        handle: TorrentHandle,
        status: TorrentStatus,
        readTrackers: Boolean,
        readAvailability: Boolean,
        flags: NativeObservedRunFlags = status.runFlags(),
        savePath: String = handle.savePath(),
        uploadChoices: Set<String>? = null
    ): LocalTransferStatus {
        val error = nativeStatusError(status)
        // boundIdentity reads the in-memory resume index. Never reparse a definition or
        // reread its BLOB on a list tick. A locator alone cannot confirm a BEP 52 job.
        val observed = observedStatusIdentity(hash, status)
        val completionHold = transferCompletionHold(hash, status, flags)
        return LocalTransferStatus(
            infoHash = hash,
            verifiedV2Identity = observed?.takeIf { it.v2 != null },
            identityUnresolved = observed == null,
            deferredStartNotice = deferredStartNotices[hash]?.message,
            selectionHeld = deferredStartNotices[hash]?.selection == true,
            name = status.name(),
            state = if (completionHold == null) transferState(status.state()) else LocalTransferState.UNKNOWN,
            stopped = flags.stopped,
            automaticallyManaged = flags.automaticallyManaged,
            waitingForSlot = flags.paused && flags.automaticallyManaged,
            progressPpm = if (completionHold == null) truthfulProgressPpm(status, error) else 0,
            wantedBytes = status.totalWanted(),
            doneBytes = status.totalWantedDone(),
            payloadDownloadedBytes = status.allTimeDownload(),
            payloadUploadedBytes = status.allTimeUpload(),
            peers = status.numPeers(),
            metadataKnown = status.hasMetadata(),
            uploadOnly = flags.uploadOnly,
            savePath = savePath,
            error = transferError(hash, handle, status, error, completionHold),
            retryableError = checkedStartProblems[hash] == null && magnetCollisionProblems[hash] == null &&
                (error != null || storageFileErrors[hash]?.first == handle),
            uploadOnlyChosen = observed != null && (uploadChoices == null || hash in uploadChoices) &&
                uploadOnlyIntents.chosen(observed) == true,
            trackers = if (readTrackers) trackerSummary(handle) else null,
            swarm = try {
                io.github.gamesbyian.chunks.model.SwarmHealthFacts.libtorrent(status.numPeers(), status.numSeeds(),
                    status.numComplete(), status.numIncomplete(), status.listPeers(),
                    if (readAvailability) status.distributedCopies() else -1f)
            } catch (_: RuntimeException) { null },
            downloadPayloadRateBytesPerSecond = status.downloadPayloadRate().coerceAtLeast(0),
            uploadPayloadRateBytesPerSecond = status.uploadPayloadRate().coerceAtLeast(0),
            addedAtEpochMillis = status.addedTime().takeIf { it > 0 },
            finishedAtEpochMillis = status.completedTime().takeIf { it > 0 },
            nativeReviewToken = nativeReviewTokens[hash].orEmpty(),
            stopsAfterCheck = !flags.paused && flags.stopWhenReady
        )
    }

    /**
     * libtorrent's progress is the current task's: a check that ends in a native error (for example a
     * hybrid whose v1 and v2 hashes describe different data) stays in the checking state reading 100%
     * with no verified piece. Report verified wanted bytes instead, so no consumer reads that as complete.
     */
    private fun truthfulProgressPpm(status: TorrentStatus, nativeError: String?): Int {
        val checking = status.state() == TorrentStatus.State.CHECKING_FILES ||
            status.state() == TorrentStatus.State.CHECKING_RESUME_DATA
        if (nativeError == null || !checking) return status.progressPpm()
        val wanted = status.totalWanted()
        if (wanted <= 0L) return 0
        return LocalCompletionEvidence.verifiedProgress(status.totalWantedDone(), wanted)
    }

    private inline fun AnnounceEntry.forEachTrackerTopic(visit: (org.libtorrent4j.swig.announce_infohash) -> Unit) {
        for (endpoint in endpoints()) if (endpoint.enabled()) {
            visit(endpoint.infohashV1().swig())
            visit(endpoint.infohashV2().swig())
        }
    }

    // An unused protocol slot has zero failures even when the other topic failed.
    private fun trackerState(infos: List<org.libtorrent4j.swig.announce_infohash>): LocalTrackerState {
        var state = LocalTrackerState.NOT_CONTACTED
        for (info in infos) {
            if (info.updating) return LocalTrackerState.CONTACTING
            if (state == LocalTrackerState.FAILING) continue
            if (info.fails > 0) state = LocalTrackerState.FAILING
            else if (state == LocalTrackerState.NOT_CONTACTED && info.start_sent) state = LocalTrackerState.WORKING
        }
        return state
    }

    private fun trackerSummary(handle: TorrentHandle): LocalTrackerSummary? = try {
        handle.withTrackers { entries ->
        var working = 0
        var updating = 0
        var failing = 0
        for (entry in entries) {
            val infos = buildList { entry.forEachTrackerTopic { add(it) } }
            when (trackerState(infos)) {
                LocalTrackerState.WORKING -> working++
                LocalTrackerState.CONTACTING -> updating++
                LocalTrackerState.FAILING -> failing++
                LocalTrackerState.NOT_CONTACTED -> Unit
            }
        }
        LocalTrackerSummary(entries.size, working, updating, failing)
        }
    } catch (_: RuntimeException) { null }

    /**
     * BEP 12 announce-list tiers (else BEP 3 announce) as parallel lists of
     * URL and tier index. Only http(s)/udp trackers, bounded and de-duplicated.
     */
    internal fun trackerTiers(torrentBytes: ByteArray): Pair<List<String>, List<Int>> = try {
        val root = Entry.bdecode(torrentBytes).dictionary()
        fun usable(url: String) = nativeTrackerUrlAdmitted(url)
        val tiers: List<List<String>> = root["announce-list"]
            ?.takeIf { it.swig().type() == entry.data_type.list_t }
            ?.list()?.mapNotNull { tier ->
                if (tier.swig().type() != entry.data_type.list_t) null
                else tier.list().filter { it.swig().type() == entry.data_type.string_t }.map { it.string() }
            }?.filter { it.isNotEmpty() }.orEmpty()
            .ifEmpty {
                root["announce"]?.takeIf { it.swig().type() == entry.data_type.string_t }
                    ?.let { listOf(listOf(it.string())) }.orEmpty()
            }
        val urls = ArrayList<String>()
        val indexes = ArrayList<Int>()
        tiers.take(16).forEachIndexed { tier, members ->
            members.filter(::usable).forEach { url ->
                if (url !in urls && urls.size < 64) { urls += url; indexes += tier }
            }
        }
        urls to indexes
    } catch (_: RuntimeException) { emptyList<String>() to emptyList() }

    /**
     * The only tracker transports Chunks hands to the native engine: http(s)
     * and udp. libtorrent4j 2.1.0-39 compiles in WebTorrent (ws/wss trackers
     * signalling WebRTC data channels over DTLS). The shipped library is now
     * the pinned OpenSSL 3.5.10 rebuild (#2660), but WebTorrent peers remain
     * unreviewed attack surface and are not what Chunks reviews and shows at
     * Add. The one exception is a person's explicit, session-only
     * [startBrowserSharing] (O108); Add, magnet, resume and repair stay here.
     */
    internal fun nativeTrackerUrlAdmitted(url: String): Boolean = SourceAddresses.trackerAdmitted(url)

    /** Applies [nativeTrackerUrlAdmitted] to [params] in place, keeping tiers aligned. */
    internal fun admitNativeTrackersOnly(params: AddTorrentParams) {
        val urls = params.trackers
        if (urls.all(::nativeTrackerUrlAdmitted)) return
        val tiers = params.trackerTiers
        val kept = urls.indices.filter { nativeTrackerUrlAdmitted(urls[it]) }
        params.trackers = kept.map { urls[it] }
        params.trackerTiers = if (tiers.size == urls.size) kept.map { tiers[it] } else emptyList()
    }

    /** Only plain http(s) web seeds, bounded in number and length. */
    private fun webSeeds(torrentBytes: ByteArray): List<String> = try {
        val value = Entry.bdecode(torrentBytes).dictionary()["url-list"]
        val urls = when {
            value == null -> emptyList()
            value.swig().type() == entry.data_type.list_t -> value.list().map { it.string() }
            value.swig().type() == entry.data_type.string_t -> listOf(value.string())
            else -> emptyList()
        }
        urls.filter { url ->
            url.length <= 2048 && url.none { it.isISOControl() || it == ' ' } &&
                (url.startsWith("https://") || url.startsWith("http://"))
        }.distinct().take(32)
    } catch (_: RuntimeException) { emptyList() }

    private fun identity(info: TorrentInfo): String = info.withBorrowedHashes { hashes ->
        if (hashes.hasV1()) hashes.v1.toHex().lowercase(Locale.ROOT)
        else hashes.best.toHex().lowercase(Locale.ROOT)
    }

    private fun normal(infoHash: String): String {
        require(infoHash.matches(Regex("^[0-9a-fA-F]{40}([0-9a-fA-F]{24})?$"))) { tr("common.invalid_torrent_identity",
            "Invalid torrent identity") }
        return infoHash.lowercase(Locale.ROOT)
    }

    private companion object {
        val UNRESOLVED_VERIFIED_BACKING: String get() =
            tr("engine.local_torrent_engine.a_saved_local_torrent_could_not_be",
                "A saved Local torrent could not be verified. Its download files are still reserved.")
        val VERIFIED_ADD_UNCERTAIN: String get() = tr("engine.local_torrent_engine.local_registration_is_unconfirmed_restart_the_local",
            "Local registration is unconfirmed. Restart the Local engine to check its outcome.")
        const val READBACK_SAMPLES = 20_000
        const val MANUAL_TRACKER_REQUEST_SPACING_MS = 60_000L
        const val MAX_WEB_SEEDS = 20
        const val PREVIEW_FIRST_DEADLINE_MS = 1_000
        const val PREVIEW_DEADLINE_STEP_MS = 250
        val identityPattern = Regex("^[0-9a-f]{40}([0-9a-f]{24})?$")
        const val MAX_RESUME_BYTES = 16L * 1024 * 1024
        /** Durable changes only; upload/download counters alone never wear storage. */
        val CHECKPOINT_CHANGES: org.libtorrent4j.swig.resume_data_flags_t =
            org.libtorrent4j.swig.torrent_handle.if_download_progress
                .or_(org.libtorrent4j.swig.torrent_handle.if_state_changed)
                .or_(org.libtorrent4j.swig.torrent_handle.if_config_changed)
                .or_(org.libtorrent4j.swig.torrent_handle.if_metadata_changed)
    }
}
