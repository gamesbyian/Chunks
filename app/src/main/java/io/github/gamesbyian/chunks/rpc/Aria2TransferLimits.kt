package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject

internal interface Aria2LimitOwner {
    val waiting: Boolean
    fun supportsLimits(hash: String): Boolean
    suspend fun transferLimits(): Aria2TransferLimits
    suspend fun changeLimit(hash: String, before: Aria2TransferLimits, field: Aria2TransferLimit, target: Long): ClientOperationOutcome
}

/** Native per-GID settings, separate from daemon-wide defaults and aggregate rate caps. */
internal enum class Aria2TransferLimit(val key: String, val label: String, val maximum: Long,
    val pausedOption: Aria2Limit? = null) {
    DOWNLOAD("max-download-limit", "Download limit", Int.MAX_VALUE.toLong()),
    UPLOAD("max-upload-limit", "Upload limit", Int.MAX_VALUE.toLong()),
    PEERS("bt-max-peers", "Peer limit", 10_000L),
    PEER_SPEED("bt-request-peer-speed-limit", "Peer search threshold", Int.MAX_VALUE.toLong()),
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
    REMOVE_SKIPPED("bt-remove-unselected-file", "Removal of skipped files", 0L);

    constructor(label: String, option: Aria2Limit) : this(option.key, label, option.range.last, option)

    val webConnections get() = this == WEB_SPLIT || this == WEB_HOST || this == WEB_MIN_SPLIT
    val webRetryPolicy get() = this == WEB_TRIES || this == WEB_RETRY || this == WEB_CONNECT || this == WEB_TIMEOUT
    val webSeed get() = this == WEB_SELECTOR || webConnections || webRetryPolicy || this == WEB_KEEP_ALIVE ||
        this == WEB_LOW_SPEED || this == WEB_NOT_FOUND
    val range get() = pausedOption?.range ?: 0L..maximum
    fun wire(value: Long): String {
        if (this == REMOVE_SKIPPED) {
            require(value == 0L)
            return "false"
        }
        return pausedOption?.wire(value) ?: value.toString()
    }
    fun parse(text: String) = if (pausedOption != null) pausedOption.parse(text) else text.toLongOrNull()

    fun display(value: Long) = if (this == WEB_TRIES && value == 0L) "Unlimited attempts" else pausedOption?.display(value) ?: when {
        this == REMOVE_SKIPPED -> if (value == 0L) "Off" else "On"
        this == PEER_SPEED -> "$value bytes/s"
        value == 0L -> "Unlimited"
        this == PEERS -> "$value peers"
        else -> "$value bytes/s"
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
    val available get() = values.keys.toList()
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
        fun from(row: Aria2Rpc.Torrent, binding: Any, job: JSONObject, global: JSONObject): Aria2TransferLimits {
            fun number(options: JSONObject, key: String, max: Long): Long {
                val raw = requireNotNull(options.opt(key) as? String)
                return requireNotNull(raw.toLongOrNull()?.takeIf { it in 0..max && it.toString() == raw })
            }
            val values = buildMap<Aria2TransferLimit, Long> {
                for (field in Aria2TransferLimit.entries) {
                    if (field == Aria2TransferLimit.REMOVE_SKIPPED) {
                        if (row.state == Aria2Rpc.State.PAUSED) {
                            when (job.opt(field.key)) {
                                "true" -> put(field, 1L)
                                "false" -> put(field, 0L)
                            }
                        }
                    } else if (field.pausedOption != null) {
                        // Reserved-only options must not be sent to running or advancing jobs.
                        if (row.state != Aria2Rpc.State.PAUSED) continue
                        val raw = job.opt(field.key) as? String ?: continue
                        field.parse(raw)?.takeIf { it in field.range }?.let { put(field, it) }
                    } else if (field != Aria2TransferLimit.PEER_SPEED || job.has(field.key)) {
                        put(field, number(job, field.key, field.maximum))
                    }
                }
                // A missing connection option must not hide a complete retry policy.
                val groups = Aria2TransferLimit.entries.filter { it.webConnections || it.webRetryPolicy }
                    .groupBy { it.webConnections }
                for (group in groups.values) if (!keys.containsAll(group)) group.forEach { remove(it) }
                // Either seed condition can end seeding. Never edit one around a malformed companion.
                val ratio = Aria2TransferLimit.SEED_RATIO
                val time = Aria2TransferLimit.SEED_TIME
                if (ratio !in this || (job.has(time.key) && time !in this)) {
                    remove(ratio)
                    remove(time)
                }
            }
            return Aria2TransferLimits(row, binding, values,
                number(global, Aria2Limit.DOWNLOAD.key, Aria2Limit.DOWNLOAD.range.last),
                number(global, Aria2Limit.UPLOAD.key, Aria2Limit.UPLOAD.range.last))
        }
    }
}
