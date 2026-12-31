package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class Aria2Limit(val key: String, private val labelMessage: Message, val range: LongRange, val forNewJobs: Boolean = false) {
    CONCURRENT("max-concurrent-downloads", message("rpc.aria2_global_limits.concurrent_downloads", "Concurrent downloads"), 1L..10_000L),
    DOWNLOAD("max-overall-download-limit", message("rpc.aria2_global_limits.overall_download", "Overall download"), 0L..Int.MAX_VALUE.toLong()),
    UPLOAD("max-overall-upload-limit", message("rpc.aria2_global_limits.overall_upload", "Overall upload"), 0L..Int.MAX_VALUE.toLong()),
    JOB_DOWNLOAD("max-download-limit", message("rpc.aria2_global_limits.new_transfer_download_limit", "New transfer download limit"), 0L..Int.MAX_VALUE.toLong(), true),
    JOB_UPLOAD("max-upload-limit", message("rpc.aria2_global_limits.new_transfer_upload_limit", "New transfer upload limit"), 0L..Int.MAX_VALUE.toLong(), true),
    PEERS("bt-max-peers", message("rpc.aria2_global_limits.new_torrent_peer_limit", "New torrent peer limit"), 0L..10_000L, true),
    SPLIT("split", message("rpc.aria2_global_limits.new_download_connections_per_file", "New download connections per file"), 1L..16L, true),
    TRIES("max-tries", message("rpc.aria2_global_limits.new_download_attempts", "New download attempts"), 0L..1000L, true),
    RETRY("retry-wait", message("rpc.aria2_global_limits.new_download_retry_delay", "New download retry delay"), 0L..600L, true),
    CONNECT("connect-timeout", message("rpc.aria2_global_limits.new_download_connection_timeout", "New download connection timeout"), 1L..600L, true),
    TIMEOUT("timeout", message("rpc.aria2_global_limits.new_download_timeout", "New download timeout"), 1L..600L, true),
    TRACKER_CONNECT("bt-tracker-connect-timeout", message("rpc.aria2_global_limits.new_torrent_tracker_connection_timeout",
        "New torrent tracker connection timeout"), 1L..600L, true),
    TRACKER_TIMEOUT("bt-tracker-timeout", message("rpc.aria2_global_limits.new_torrent_tracker_timeout", "New torrent tracker timeout"), 1L..600L, true),
    STOP_TIMEOUT("bt-stop-timeout", message("rpc.aria2_global_limits.new_torrent_download_inactivity_timeout",
        "New torrent download inactivity timeout"), 0L..604800L, true),
    KEEP_ALIVE("enable-http-keep-alive", message("rpc.aria2_global_limits.new_http_download_keep_alive", "New HTTP download keep-alive"), 0L..1L, true),
    FTP_REUSE("ftp-reuse-connection", message("rpc.aria2_global_limits.new_ftp_download_connection_reuse",
        "New FTP download connection reuse"), 0L..1L, true),
    HOST("max-connection-per-server", message("rpc.aria2_global_limits.new_download_connections_per_host",
        "New download connections per host"), 1L..16L, true),
    PEER_SPEED("bt-request-peer-speed-limit", message("rpc.aria2_global_limits.new_torrent_peer_search_threshold",
        "New torrent peer search threshold"), 0L..Int.MAX_VALUE.toLong(), true),
    OPEN_FILES("bt-max-open-files", message("rpc.aria2_global_limits.open_files_across_multi_file_jobs",
        "Open files across multi-file jobs"), 1L..1024L),
    LOW_SPEED("lowest-speed-limit", message("rpc.aria2_global_limits.new_download_minimum_speed", "New download minimum speed"), 0L..Int.MAX_VALUE.toLong(), true),
    NOT_FOUND("max-file-not-found", message("rpc.aria2_global_limits.new_download_missing_file_limit", "New download missing file limit"), 0L..1000L, true),
    SELECTOR("stream-piece-selector", message("rpc.aria2_global_limits.new_download_range_strategy", "New download range strategy"), 0L..3L, true),
    MIN_SPLIT("min-split-size", message("rpc.aria2_global_limits.new_download_minimum_split_size", "New download minimum split size"), 1048576L..1073741824L, true),
    /** Hundredths. aria2 keeps the exact decimal text it receives. 0 seeds regardless of ratio. */
    SEED_RATIO("seed-ratio", message("rpc.aria2_global_limits.new_torrent_seed_ratio", "New torrent seed ratio"), 0L..100_000L, true),
    /** Whole minutes. Offered only when reported: aria2 cannot unset it again. 0 means no seeding. */
    SEED_TIME("seed-time", message("rpc.aria2_global_limits.new_torrent_seed_time", "New torrent seed time"), 0L..525_600L, true),
    REQUIRE_ENCRYPTION("bt-require-crypto", message("rpc.aria2_global_limits.new_torrent_encrypted_handshake_required",
        "New torrent encrypted handshake required"), 0L..1L, true),
    ENCRYPTION_LEVEL("bt-min-crypto-level", message("rpc.aria2_global_limits.new_torrent_lowest_encryption",
        "New torrent lowest encryption"), 0L..1L, true),
    PEER_EXCHANGE("enable-peer-exchange", message("rpc.aria2_global_limits.new_torrent_peer_exchange", "New torrent peer exchange"), 0L..1L, true),
    LOCAL_DISCOVERY("bt-enable-lpd", message("rpc.aria2_global_limits.new_torrent_local_peer_discovery", "New torrent local peer discovery"), 0L..1L, true),
    /** aria2 reports this only after it was set once; until then no file part comes first. */
    PIECE_PRIORITY("bt-prioritize-piece", message("rpc.aria2_global_limits.new_torrent_file_parts_first", "New torrent file parts first"), 0L..3L, true),
    TRACKER_INTERVAL("bt-tracker-interval", message("rpc.aria2_global_limits.new_torrent_time_between_tracker_requests",
        "New torrent time between tracker requests"), 0L..86_400L, true),
    ALLOCATION("file-allocation", message("rpc.aria2_global_limits.new_download_file_space", "New download file space"), 0L..3L, true);
    val label: String get() = labelMessage.text

    val isSwitch get() = this == KEEP_ALIVE || this == FTP_REUSE || this == REQUIRE_ENCRYPTION || this == PEER_EXCHANGE ||
        this == LOCAL_DISCOVERY

    /** Stable report code to aria2's own text and the words shown, for a setting with named values. */
    val choices: Map<Long, Pair<String, String>>? get() = when (this) {
        SELECTOR -> rangeStrategies
        ENCRYPTION_LEVEL -> encryptionLevels
        PIECE_PRIORITY -> piecePriorities
        ALLOCATION -> allocations
        else -> null
    }
    val requiresIdle get() = this == CONCURRENT || this == OPEN_FILES

    /** The exact native text for one value Chunks can write. */
    fun wire(value: Long): String = when {
        choices != null -> choices!!.getValue(value).first
        isSwitch -> { require(value in range); (value == 1L).toString() }
        this == SEED_RATIO -> java.math.BigDecimal.valueOf(value, 2).stripTrailingZeros().toPlainString()
        else -> value.toString()
    }

    /** Null when aria2 reports text Chunks cannot represent exactly. */
    fun parse(raw: String): Long? = when (this) {
        SELECTOR, ENCRYPTION_LEVEL, PIECE_PRIORITY, ALLOCATION -> choices!!.entries.singleOrNull { it.value.first == raw }?.key
        KEEP_ALIVE, FTP_REUSE, REQUIRE_ENCRYPTION, PEER_EXCHANGE, LOCAL_DISCOVERY -> raw.toBooleanStrictOrNull()?.let { if (it) 1L else 0L }
        SEED_RATIO -> raw.takeIf { RATIO.matches(it) }?.let {
            try { java.math.BigDecimal(it).movePointRight(2).longValueExact() } catch (_: ArithmeticException) { null }
        }
        else -> raw.toLongOrNull()?.takeIf { it.toString() == raw }
    }

    // Native configurations can exceed the conservative ranges offered for new edits.
    fun acceptsReading(value: Long) = when (this) {
        STOP_TIMEOUT, SPLIT, TRIES, PEERS, NOT_FOUND, OPEN_FILES -> value in range.first..Int.MAX_VALUE.toLong()
        JOB_DOWNLOAD, JOB_UPLOAD, PEER_SPEED, LOW_SPEED -> value >= 0
        else -> value in range
    }

    fun display(value: Long) = when {
        choices != null -> choices!!.getValue(value).second
        isSwitch -> if (value == 1L) "On" else "Off"
        this == STOP_TIMEOUT -> if (value == 0L) "Disabled" else tr("common.seconds", "{value} seconds", value)
        this == TRACKER_INTERVAL -> if (value == 0L) tr("rpc.aria2_global_limits.as_the_tracker_asks", "As the tracker asks") else tr("common.seconds", "{value} seconds", value)
        this == RETRY || this == CONNECT || this == TIMEOUT || this == TRACKER_CONNECT || this == TRACKER_TIMEOUT -> tr("common.seconds",
            "{value} seconds",
            value)
        this == CONCURRENT || this == SPLIT || this == HOST -> value.toString()
        this == OPEN_FILES -> tr("common.files_2", "{value} files", value)
        this == MIN_SPLIT -> tr("common.bytes", "{value} bytes", value)
        this == NOT_FOUND -> if (value == 0L) "Disabled" else tr("rpc.aria2_global_limits.missing_file_responses",
            "{value} missing file responses",
            value)
        this == SEED_RATIO -> if (value == 0L) tr("rpc.aria2_global_limits.seed_regardless_of_ratio", "Seed regardless of ratio") else wire(value)
        this == SEED_TIME -> if (value == 0L) tr("rpc.aria2_global_limits.no_seeding_after_completion", "No seeding after completion") else tr("common.minutes", "{value} minutes", value)
        this == LOW_SPEED && value == 0L -> "Disabled"
        this == PEER_SPEED -> tr("rpc.aria2_global_limits.bytes_s", "{value} bytes/s", value)
        value == 0L -> "Unlimited"
        this == PEERS -> tr("rpc.aria2_global_limits.peers", "{value} peers", value)
        this == TRIES -> tr("rpc.aria2_global_limits.attempts", "{value} attempts", value)
        else -> tr("rpc.aria2_global_limits.bytes_s", "{value} bytes/s", value)
    }
}

// Stable report codes. Never use enum ordinals for portable settings.
private val rangeStrategies by localized { mapOf(
    0L to ("default" to "Default"),
    1L to ("inorder" to tr("rpc.aria2_global_limits.earlier_ranges_first", "Earlier ranges first")),
    2L to ("random" to "Random"),
    3L to ("geom" to tr("rpc.aria2_global_limits.geometric_spacing", "Geometric spacing"))
) }

private val encryptionLevels by localized { mapOf(0L to ("plain" to tr("rpc.aria2_global_limits.handshake_only", "Handshake only")), 1L to ("arc4" to tr("rpc.aria2_global_limits.all_peer_traffic",
    "All peer traffic"))) }
private val piecePriorities by localized { mapOf(
    0L to ("" to "None"), 1L to ("head" to tr("rpc.aria2_global_limits.beginning_of_each_file", "Beginning of each file")), 2L to ("tail" to tr("rpc.aria2_global_limits.end_of_each_file",
        "End of each file")),
    3L to ("head,tail" to tr("rpc.aria2_global_limits.beginning_and_end_of_each_file", "Beginning and end of each file"))) }
private val allocations by localized { mapOf(
    0L to ("none" to tr("rpc.aria2_global_limits.not_reserved", "Not reserved")), 1L to ("prealloc" to tr("rpc.aria2_global_limits.written_with_zeros_first",
        "Written with zeros first")),
    2L to ("trunc" to tr("rpc.aria2_global_limits.size_set_space_not_reserved", "Size set, space not reserved")), 3L to ("falloc" to tr("rpc.aria2_global_limits.reserved_by_the_file_system",
        "Reserved by the file system"))) }

private val RATIO = Regex("(?:0|[1-9][0-9]{0,3})(?:\\.[0-9]{1,3})?")

/** Never retain the option dictionary. It can contain credentials and paths. */
internal class Aria2GlobalLimits private constructor(
    private val owner: Any, private val values: Map<Aria2Limit, Long>, val queue: Aria2WaitingQueue
) {
    val idle = queue.activeCount == 0 && queue.rows.all { it.state == Aria2Rpc.State.PAUSED }
    val available get() = values.keys.toList()
    operator fun get(field: Aria2Limit) = values.getValue(field)
    fun belongsTo(binding: Any) = binding === owner
    override fun equals(other: Any?) = other is Aria2GlobalLimits && owner === other.owner &&
        values == other.values && queue == other.queue
    override fun hashCode() = 31 * values.hashCode() + queue.hashCode()
    override fun toString() = "aria2 global limits (redacted)"

    fun unchangedExcept(other: Aria2GlobalLimits, field: Aria2Limit) =
        owner === other.owner && queue == other.queue && Aria2Limit.entries.all { it == field || values[it] == other.values[it] }

    companion object {
        fun from(binding: Any, options: JSONObject, queue: Aria2WaitingQueue): Aria2GlobalLimits {
            val values = mutableMapOf<Aria2Limit, Long>()
            for (field in Aria2Limit.entries) {
                // Without this option aria2 reports nothing, which is its "none".
                val unset = field == Aria2Limit.PIECE_PRIORITY && options.has(Aria2Limit.PEERS.key) && !options.has(field.key)
                if ((field.forNewJobs || field == Aria2Limit.OPEN_FILES) && !unset && !options.has(field.key)) continue
                val raw = if (unset) "" else requireNotNull(options.opt(field.key) as? String)
                val value = field.parse(raw)
                // A value outside the exact editable form stays unavailable, not a failed read.
                if ((field.choices != null || field == Aria2Limit.TRACKER_INTERVAL || field == Aria2Limit.SEED_RATIO || field == Aria2Limit.SEED_TIME) &&
                    (value == null || !field.acceptsReading(value))) continue
                require(value != null && field.acceptsReading(value))
                values[field] = value
            }
            return Aria2GlobalLimits(binding, values, queue)
        }
    }
}
