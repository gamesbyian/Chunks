package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONObject

internal enum class BiglyLimit(val key: String, val label: String) {
    DOWNLOADS("download-queue-size", "Active downloads"),
    TOTAL("active-queue-size", "All active transfers")
}

/** XMWebUI's seed-queue-size is downloads minus active, not an independent limit. */
@ConsistentCopyVisibility
internal data class BiglyBtLimits private constructor(
    private val binding: Any,
    private val instance: String,
    val queue: BiglyBtQueueRoster,
    val downloads: Long,
    val total: Long
) {
    operator fun get(field: BiglyLimit) = if (field == BiglyLimit.DOWNLOADS) downloads else total

    fun available(field: BiglyLimit): LongRange = when {
        queue.rows.any { !it.stoppedAndKnown } || downloads !in 1L..total || total > ClientQueueEditor.MAX_SLOTS ->
            LongRange.EMPTY
        field == BiglyLimit.DOWNLOADS -> 1L..total
        else -> downloads..ClientQueueEditor.MAX_SLOTS
    }

    fun belongsTo(owner: Any) = binding === owner

    fun unchangedExcept(other: BiglyBtLimits, field: BiglyLimit) =
        other == if (field == BiglyLimit.DOWNLOADS) copy(downloads = other.downloads) else copy(total = other.total)

    override fun toString() = "BiglyBT queue settings (redacted)"

    companion object {
        fun from(binding: Any, instance: String, queue: BiglyBtQueueRoster, values: JSONObject): BiglyBtLimits {
            fun count(field: BiglyLimit) = values.exactFileInteger(field.key)?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
                ?: throw IOException("Missing BiglyBT queue limit")
            val downloads = count(BiglyLimit.DOWNLOADS)
            if (values.opt("download-queue-enabled") != (downloads > 0))
                throw IOException("Conflicting BiglyBT queue limits")
            return BiglyBtLimits(binding, instance, queue, downloads, count(BiglyLimit.TOTAL))
        }
    }
}
