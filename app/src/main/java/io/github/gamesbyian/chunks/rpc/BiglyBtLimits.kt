package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONObject

internal enum class BiglyLimit(val key: String, val label: String) {
    DOWNLOADS("download-queue-size", "Active downloads"),
    TOTAL("active-queue-size", "All active transfers"),
    RATE("speed-limit-down", "Download speed limit"),
    START("start-added-torrents", "Automatic start for new transfers"),
    SUFFIX("rename-partial-files", "Incomplete file suffix");

    val isSwitch get() = this == START || this == SUFFIX

    fun wireValue(target: Long): Any {
        if (!isSwitch) return target
        require(target in 0L..1L)
        return target == 1L
    }

    fun display(value: Long) = when {
        isSwitch -> if (value == 1L) "On" else "Off"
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
    val uploadRate: Long?,
    val automaticStart: Boolean?,
    val suffix: Boolean?,
    val peersGlobal: Long?,
    val peersPerTransfer: Long?,
    val readOnlyDetails: List<String>
) {
    private fun value(field: BiglyLimit): Long? = when (field) {
        BiglyLimit.DOWNLOADS -> downloads
        BiglyLimit.TOTAL -> total
        BiglyLimit.RATE -> downloadRate
        BiglyLimit.START -> automaticStart?.let { if (it) 1L else 0L }
        BiglyLimit.SUFFIX -> suffix?.let { if (it) 1L else 0L }
    }

    operator fun get(field: BiglyLimit) = requireNotNull(value(field))
    val reported get() = BiglyLimit.entries.filter { value(it) != null }

    fun available(field: BiglyLimit): LongRange = when {
        queue.rows.any { !it.stoppedAndKnown } -> LongRange.EMPTY
        field.isSwitch -> if (value(field) != null) 0L..1L else LongRange.EMPTY
        field == BiglyLimit.RATE -> if (downloadRate != null && uploadRate != null) 0L..2_097_151L else LongRange.EMPTY
        downloads !in 1L..total || total > ClientQueueEditor.MAX_SLOTS -> LongRange.EMPTY
        field == BiglyLimit.DOWNLOADS -> 1L..total
        else -> downloads..ClientQueueEditor.MAX_SLOTS
    }

    fun belongsTo(owner: Any) = binding === owner

    fun unchangedExcept(other: BiglyBtLimits, field: BiglyLimit) =
        other == when (field) {
            BiglyLimit.DOWNLOADS -> copy(downloads = other.downloads)
            BiglyLimit.TOTAL -> copy(total = other.total)
            BiglyLimit.RATE -> copy(downloadRate = other.downloadRate)
            BiglyLimit.START -> copy(automaticStart = other.automaticStart)
            BiglyLimit.SUFFIX -> copy(suffix = other.suffix)
        }

    override fun toString() = "BiglyBT queue settings (redacted)"

    companion object {
        val detailKeys = listOf("peer-port", "peer-port-random-on-start", "encryption", "dht-enabled",
            "seedRatioLimit", "seedRatioLimited")

        private fun details(values: JSONObject) = buildList {
            values.exactFileInteger("peer-port")?.takeIf { it in 1L..65535L }?.let {
                add("Incoming TCP port · $it (read-only)")
            }
            (values.opt("peer-port-random-on-start") as? Boolean)?.let {
                add("Random port on launch · " + (if (it) "On" else "Off") + " (read-only)")
            }
            when (values.opt("encryption")) {
                "required" -> add("Encryption · Required (read-only)")
                "preferred" -> add("Encryption · Preferred (read-only)")
            }
            // XMWebUI includes the initializing state in its DHT flag.
            (values.opt("dht-enabled") as? Boolean)?.let {
                add("DHT · " + (if (it) "Enabled or starting" else "Not reported active") + " (read-only)")
            }
            val ratio = (values.opt("seedRatioLimit") as? Number)?.toDouble()
            if (ratio != null && ratio.isFinite() && ratio >= 0 && values.opt("seedRatioLimited") == (ratio > 0)) {
                add("Stop ratio · " + (if (ratio == 0.0) "Off" else ratio.toString()) + " (read-only)")
            }
        }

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
                rate(BiglyLimit.RATE.key), rate("speed-limit-up"),
                values.opt(BiglyLimit.START.key) as? Boolean, values.opt(BiglyLimit.SUFFIX.key) as? Boolean,
                values.exactFileInteger("peer-limit-global")?.takeIf { it >= 0 },
                values.exactFileInteger("peer-limit-per-torrent")?.takeIf { it >= 0 }, details(values))
        }
    }
}
