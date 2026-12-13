package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject

internal enum class Aria2Limit(val key: String, val label: String, val range: LongRange) {
    CONCURRENT("max-concurrent-downloads", "Concurrent downloads", 1L..10_000L),
    DOWNLOAD("max-overall-download-limit", "Overall download", 0L..Int.MAX_VALUE.toLong()),
    UPLOAD("max-overall-upload-limit", "Overall upload", 0L..Int.MAX_VALUE.toLong());

    fun display(value: Long) = when {
        this == CONCURRENT -> value.toString()
        value == 0L -> "Unlimited"
        else -> "$value bytes/s"
    }
}

/** Never retain the option dictionary. It can contain credentials and paths. */
internal class Aria2GlobalLimits private constructor(
    private val owner: Any, private val values: Map<Aria2Limit, Long>, val queue: Aria2WaitingQueue
) {
    val idle = queue.activeCount == 0 && queue.rows.all { it.state == Aria2Rpc.State.PAUSED }
    operator fun get(field: Aria2Limit) = values.getValue(field)
    fun belongsTo(binding: Any) = binding === owner
    override fun equals(other: Any?) = other is Aria2GlobalLimits && owner === other.owner &&
        values == other.values && queue == other.queue
    override fun hashCode() = 31 * values.hashCode() + queue.hashCode()
    override fun toString() = "aria2 global limits (redacted)"

    fun unchangedExcept(other: Aria2GlobalLimits, field: Aria2Limit) =
        owner === other.owner && queue == other.queue && Aria2Limit.entries.all { it == field || this[it] == other[it] }

    companion object {
        fun from(binding: Any, options: JSONObject, queue: Aria2WaitingQueue): Aria2GlobalLimits {
            val values = Aria2Limit.entries.associateWith { field ->
                val raw = requireNotNull(options.opt(field.key) as? String)
                val value = requireNotNull(raw.toLongOrNull())
                require(value.toString() == raw && value in field.range)
                value
            }
            return Aria2GlobalLimits(binding, values, queue)
        }
    }
}
