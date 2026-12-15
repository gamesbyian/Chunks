package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONObject

internal enum class BiglyLimit(val key: String, val label: String) {
    DOWNLOADS("download-queue-size", "Active downloads"),
    TOTAL("active-queue-size", "All active transfers"),
    RATE("speed-limit-down", "Download speed limit");

    fun display(value: Long) = when {
        this == RATE -> if (value == 0L) "Unlimited" else "$value KiB/s"
        value == 0L -> "0 reported"
        else -> value.toString()
    }
}

/** XMWebUI's seed-queue-size is downloads minus active, not an independent limit. */
@ConsistentCopyVisibility
internal data class BiglyBtLimits private constructor(
    private val binding: Any,
    private val instance: String,
    val queue: BiglyBtQueueRoster,
    val downloads: Long,
    val total: Long,
    val downloadRate: Long?,
    val uploadRate: Long?
) {
    operator fun get(field: BiglyLimit) = when (field) {
        BiglyLimit.DOWNLOADS -> downloads
        BiglyLimit.TOTAL -> total
        BiglyLimit.RATE -> requireNotNull(downloadRate)
    }

    val reported get() = BiglyLimit.entries.filter { it != BiglyLimit.RATE || downloadRate != null }

    fun available(field: BiglyLimit): LongRange = when {
        queue.rows.any { !it.stoppedAndKnown } || downloads !in 1L..total || total > ClientQueueEditor.MAX_SLOTS ->
            LongRange.EMPTY
        field == BiglyLimit.RATE -> if (downloadRate != null && uploadRate != null) 0L..2_097_151L else LongRange.EMPTY
        field == BiglyLimit.DOWNLOADS -> 1L..total
        else -> downloads..ClientQueueEditor.MAX_SLOTS
    }

    fun belongsTo(owner: Any) = binding === owner

    fun unchangedExcept(other: BiglyBtLimits, field: BiglyLimit) =
        other == when (field) {
            BiglyLimit.DOWNLOADS -> copy(downloads = other.downloads)
            BiglyLimit.TOTAL -> copy(total = other.total)
            BiglyLimit.RATE -> copy(downloadRate = other.downloadRate)
        }

    override fun toString() = "BiglyBT queue settings (redacted)"

    companion object {
        fun from(binding: Any, instance: String, queue: BiglyBtQueueRoster, values: JSONObject): BiglyBtLimits {
            fun count(field: BiglyLimit) = values.exactFileInteger(field.key)?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
                ?: throw IOException("Missing BiglyBT queue limit")
            val downloads = count(BiglyLimit.DOWNLOADS)
            if (values.opt("download-queue-enabled") != (downloads > 0))
                throw IOException("Conflicting BiglyBT queue limits")
            // XMWebUI can return the last manual rate while disabled. Only the flag proves a cap.
            fun rate(key: String): Long? {
                val raw = values.exactFileInteger(key)?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
                return when (values.opt("$key-enabled")) {
                    true -> raw.takeIf { it > 0 }
                    false -> 0L
                    else -> null
                }
            }
            return BiglyBtLimits(binding, instance, queue, downloads, count(BiglyLimit.TOTAL),
                rate(BiglyLimit.RATE.key), rate("speed-limit-up"))
        }
    }
}
