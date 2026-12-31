package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal interface Aria2LimitOwner {
    val waiting: Boolean
    fun supportsLimits(hash: String): Boolean
    suspend fun transferLimits(): Aria2TransferLimits
    suspend fun changeLimit(hash: String, before: Aria2TransferLimits, field: Aria2TransferLimit, target: Long): ClientOperationOutcome
}

/** Native per-GID settings, separate from daemon-wide defaults and aggregate rate caps. */
internal enum class Aria2TransferLimit(
    private val labelMessage: Message, private val option: Aria2Limit?, val requiresPaused: Boolean = true
) {
    DOWNLOAD(message("common.download_limit_2", "Download limit"), Aria2Limit.JOB_DOWNLOAD, requiresPaused = false),
    UPLOAD(message("common.upload_limit_2", "Upload limit"), Aria2Limit.JOB_UPLOAD, requiresPaused = false),
    PEERS(message("rpc.aria2_transfer_limits.peer_limit", "Peer limit"), Aria2Limit.PEERS, requiresPaused = false),
    PEER_SPEED(message("rpc.aria2_transfer_limits.peer_search_threshold", "Peer search threshold"), Aria2Limit.PEER_SPEED, requiresPaused = false),
    SEED_RATIO(message("rpc.aria2_transfer_limits.seed_ratio", "Seed ratio"), Aria2Limit.SEED_RATIO),
    SEED_TIME(message("rpc.aria2_transfer_limits.seed_time", "Seed time"), Aria2Limit.SEED_TIME),
    STOP_TIMEOUT(message("rpc.aria2_transfer_limits.download_inactivity_timeout", "Download inactivity timeout"), Aria2Limit.STOP_TIMEOUT),
    TRACKER_CONNECT(message("rpc.aria2_transfer_limits.tracker_connection_timeout", "Tracker connection timeout"), Aria2Limit.TRACKER_CONNECT),
    TRACKER_TIMEOUT(message("rpc.aria2_transfer_limits.tracker_timeout", "Tracker timeout"), Aria2Limit.TRACKER_TIMEOUT),
    WEB_TRIES(message("rpc.aria2_transfer_limits.web_seed_attempts", "Web seed attempts"), Aria2Limit.TRIES),
    WEB_RETRY(message("rpc.aria2_transfer_limits.web_seed_retry_delay", "Web seed retry delay"), Aria2Limit.RETRY),
    WEB_CONNECT(message("rpc.aria2_transfer_limits.web_seed_connection_timeout", "Web seed connection timeout"), Aria2Limit.CONNECT),
    WEB_TIMEOUT(message("rpc.aria2_transfer_limits.web_seed_response_timeout", "Web seed response timeout"), Aria2Limit.TIMEOUT),
    WEB_SPLIT(message("rpc.aria2_transfer_limits.web_seed_connections_per_file", "Web seed connections per file"), Aria2Limit.SPLIT),
    WEB_HOST(message("rpc.aria2_transfer_limits.web_seed_connections_per_server", "Web seed connections per server"), Aria2Limit.HOST),
    WEB_SELECTOR(message("rpc.aria2_transfer_limits.web_seed_range_strategy", "Web seed range strategy"), Aria2Limit.SELECTOR),
    WEB_MIN_SPLIT(message("rpc.aria2_transfer_limits.web_seed_minimum_split_size", "Web seed minimum split size"), Aria2Limit.MIN_SPLIT),
    WEB_KEEP_ALIVE(message("rpc.aria2_transfer_limits.web_seed_http_keep_alive", "Web seed HTTP keep-alive"), Aria2Limit.KEEP_ALIVE),
    WEB_LOW_SPEED(message("rpc.aria2_transfer_limits.web_seed_minimum_speed", "Web seed minimum speed"), Aria2Limit.LOW_SPEED),
    WEB_NOT_FOUND(message("rpc.aria2_transfer_limits.web_seed_missing_file_limit", "Web seed missing file limit"), Aria2Limit.NOT_FOUND),
    // One-way, per-job only. An enabled reading (1) can never be a target.
    REMOVE_SKIPPED(message("rpc.aria2_transfer_limits.removal_of_skipped_files", "Removal of skipped files"), null);
    val label: String get() = labelMessage.text

    val webConnections get() = this == WEB_SPLIT || this == WEB_HOST || this == WEB_MIN_SPLIT
    val webRetryPolicy get() = this == WEB_TRIES || this == WEB_RETRY || this == WEB_CONNECT || this == WEB_TIMEOUT
    val webSeed get() = this == WEB_SELECTOR || webConnections || webRetryPolicy || this == WEB_KEEP_ALIVE ||
        this == WEB_LOW_SPEED || this == WEB_NOT_FOUND

    val key get() = option?.key ?: "bt-remove-unselected-file"
    val range get() = option?.range ?: 0L..0L
    val maximum get() = range.last

    fun wire(value: Long): String {
        option?.let { return it.wire(value) }
        require(value == 0L)
        return "false"
    }

    fun parse(text: String): Long? =
        if (option != null) option.parse(text) else text.toBooleanStrictOrNull()?.let { if (it) 1L else 0L }

    fun display(value: Long): String = when {
        this == WEB_TRIES && value == 0L -> tr("rpc.aria2_transfer_limits.unlimited_attempts", "Unlimited attempts")
        option != null -> option.display(value)
        value == 0L -> "Off"
        else -> "On"
    }
}

/** Retain only typed values. Both option dictionaries can include credentials. */
internal class Aria2TransferLimits private constructor(
    private val owner: Aria2Rpc.Torrent,
    private val binding: Any,
    private val values: Map<Aria2TransferLimit, Long>,
    val overallDownload: Long,
    val overallUpload: Long
) {
    val available = values.keys.toList()
    operator fun get(field: Aria2TransferLimit) = values.getValue(field)
    fun withoutWebSeeds() = Aria2TransferLimits(owner, binding, values.filterKeys { !it.webSeed }, overallDownload, overallUpload)
    fun belongsTo(row: Aria2Rpc.Torrent, registration: Any) = owner === row && binding === registration
    fun unchangedExcept(other: Aria2TransferLimits, field: Aria2TransferLimit?) =
        other.belongsTo(owner, binding) && overallDownload == other.overallDownload && overallUpload == other.overallUpload &&
            Aria2TransferLimit.entries.all { it == field || values[it] == other.values[it] }

    override fun equals(other: Any?) = other is Aria2TransferLimits && unchangedExcept(other, null)
    override fun hashCode() = values.hashCode()
    override fun toString() = "aria2 transfer limits (redacted)"

    companion object {
        private val webGroups = listOf(
            Aria2TransferLimit.entries.filter { it.webConnections },
            Aria2TransferLimit.entries.filter { it.webRetryPolicy }
        )

        fun from(row: Aria2Rpc.Torrent, binding: Any, job: JSONObject, global: JSONObject): Aria2TransferLimits {
            fun overall(field: Aria2Limit): Long {
                val raw = requireNotNull(global.opt(field.key) as? String)
                return requireNotNull(field.parse(raw)?.takeIf { it in field.range })
            }
            val values = buildMap<Aria2TransferLimit, Long> {
                for (field in Aria2TransferLimit.entries) {
                    if (field.requiresPaused && row.state != Aria2Rpc.State.PAUSED) continue
                    val raw = job.opt(field.key) as? String
                    val value = raw?.let(field::parse)
                    when {
                        field == Aria2TransferLimit.REMOVE_SKIPPED -> if (value != null) put(field, value)
                        field.requiresPaused -> if (value != null && value in field.range) put(field, value)
                        field == Aria2TransferLimit.PEER_SPEED && !job.has(field.key) -> Unit
                        else -> put(field, requireNotNull(value?.takeIf { it in field.range }))
                    }
                }
                // A missing connection option must not hide a complete retry policy.
                for (group in webGroups) if (!keys.containsAll(group)) group.forEach { remove(it) }
                // Either seed condition can end seeding. Never edit one around a malformed companion.
                val ratio = Aria2TransferLimit.SEED_RATIO
                val time = Aria2TransferLimit.SEED_TIME
                if (ratio !in this || (job.has(time.key) && time !in this)) {
                    remove(ratio)
                    remove(time)
                }
            }
            return Aria2TransferLimits(row, binding, values,
                overall(Aria2Limit.DOWNLOAD), overall(Aria2Limit.UPLOAD))
        }
    }
}
