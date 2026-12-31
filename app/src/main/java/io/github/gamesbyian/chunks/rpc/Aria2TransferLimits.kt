package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject

internal interface Aria2LimitOwner {
    val waiting: Boolean
    fun supportsLimits(hash: String): Boolean
    suspend fun transferLimits(): Aria2TransferLimits
    suspend fun changeLimit(hash: String, before: Aria2TransferLimits, field: Aria2TransferLimit, target: Long): ClientOperationOutcome
}

/** Native per-GID settings, separate from daemon-wide defaults and aggregate rate caps. */
internal enum class Aria2TransferLimit(
    val label: String, private val option: Aria2Limit?, val requiresPaused: Boolean = true
) {
    DOWNLOAD("Download limit", Aria2Limit.JOB_DOWNLOAD, requiresPaused = false),
    UPLOAD("Upload limit", Aria2Limit.JOB_UPLOAD, requiresPaused = false),
    PEERS("Peer limit", Aria2Limit.PEERS, requiresPaused = false),
    PEER_SPEED("Peer search threshold", Aria2Limit.PEER_SPEED, requiresPaused = false),
    SEED_RATIO("Seed ratio", Aria2Limit.SEED_RATIO),
    SEED_TIME("Seed time", Aria2Limit.SEED_TIME),
    STOP_TIMEOUT("Download inactivity timeout", Aria2Limit.STOP_TIMEOUT),
    TRACKER_CONNECT("Tracker connection timeout", Aria2Limit.TRACKER_CONNECT),
    TRACKER_TIMEOUT("Tracker timeout", Aria2Limit.TRACKER_TIMEOUT),
    WEB_TRIES("Web seed attempts", Aria2Limit.TRIES),
    WEB_RETRY("Web seed retry delay", Aria2Limit.RETRY),
    WEB_CONNECT("Web seed connection timeout", Aria2Limit.CONNECT),
    WEB_TIMEOUT("Web seed response timeout", Aria2Limit.TIMEOUT),
    WEB_SPLIT("Web seed connections per file", Aria2Limit.SPLIT),
    WEB_HOST("Web seed connections per server", Aria2Limit.HOST),
    WEB_SELECTOR("Web seed range strategy", Aria2Limit.SELECTOR),
    WEB_MIN_SPLIT("Web seed minimum split size", Aria2Limit.MIN_SPLIT),
    WEB_KEEP_ALIVE("Web seed HTTP keep-alive", Aria2Limit.KEEP_ALIVE),
    WEB_LOW_SPEED("Web seed minimum speed", Aria2Limit.LOW_SPEED),
    WEB_NOT_FOUND("Web seed missing file limit", Aria2Limit.NOT_FOUND),
    // One-way, per-job only. An enabled reading (1) can never be a target.
    REMOVE_SKIPPED("Removal of skipped files", null);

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
        this == WEB_TRIES && value == 0L -> "Unlimited attempts"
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
