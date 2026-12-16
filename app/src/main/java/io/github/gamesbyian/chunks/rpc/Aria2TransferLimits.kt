package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject

internal interface Aria2LimitOwner {
    val waiting: Boolean
    fun supportsLimits(hash: String): Boolean
    suspend fun transferLimits(): Aria2TransferLimits
    suspend fun changeLimit(hash: String, before: Aria2TransferLimits, field: Aria2TransferLimit, target: Long): ClientOperationOutcome
}

/** Native per-GID settings, separate from daemon-wide defaults and aggregate rate caps. */
internal enum class Aria2TransferLimit(val key: String, val label: String, val maximum: Long) {
    DOWNLOAD("max-download-limit", "Download limit", Int.MAX_VALUE.toLong()),
    UPLOAD("max-upload-limit", "Upload limit", Int.MAX_VALUE.toLong()),
    PEERS("bt-max-peers", "Peer limit", 10_000L),
    PEER_SPEED("bt-request-peer-speed-limit", "Peer search threshold", Int.MAX_VALUE.toLong());

    fun display(value: Long) = when {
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
            return Aria2TransferLimits(row, binding,
                Aria2TransferLimit.entries.filter { it != Aria2TransferLimit.PEER_SPEED || job.has(it.key) }
                    .associateWith { number(job, it.key, it.maximum) },
                number(global, Aria2Limit.DOWNLOAD.key, Aria2Limit.DOWNLOAD.range.last),
                number(global, Aria2Limit.UPLOAD.key, Aria2Limit.UPLOAD.range.last))
        }
    }
}
