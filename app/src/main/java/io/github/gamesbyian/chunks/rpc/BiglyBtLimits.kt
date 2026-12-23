package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONObject

internal enum class BiglyLimit(val key: String, val label: String) {
    DOWNLOADS("download-queue-size", "Active downloads"),
    TOTAL("active-queue-size", "All active transfers"),
    RATE("speed-limit-down", "Download speed limit"),
    RATIO("seedRatioLimit", "Stop ratio"),
    START("start-added-torrents", "Automatic start for new transfers"),
    SUFFIX("rename-partial-files", "Incomplete file suffix");

    val isSwitch get() = this == START || this == SUFFIX

    fun input(value: Long): String = if (this == RATIO)
        java.math.BigDecimal.valueOf(value, 2).stripTrailingZeros().toPlainString() else value.toString()

    fun parse(text: String): Long? {
        if (this != RATIO) return text.toLongOrNull()
        if (!RATIO_TEXT.matches(text)) return null
        return java.math.BigDecimal(text).movePointRight(2).longValueExact().takeIf { it in RATIO_RANGE }
    }

    fun wireValue(target: Long): Any {
        if (this == RATIO) {
            require(target in RATIO_RANGE)
            return target / 100.0
        }
        if (!isSwitch) return target
        require(target in 0L..1L)
        return target == 1L
    }

    fun display(value: Long) = when {
        isSwitch -> if (value == 1L) "On" else "Off"
        this == RATIO -> if (value == 0L) "Off" else input(value)
        this == RATE -> if (value == 0L) "Unlimited" else "$value KiB/s"
        value == 0L -> "0 reported"
        else -> value.toString()
    }

    companion object {
        val RATIO_RANGE = 0L..100_000L
        private val RATIO_TEXT = Regex("[0-9]{1,4}([.][0-9]{1,2})?")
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
    val stopRatioHundredths: Long?,
    val automaticStart: Boolean?,
    val suffix: Boolean?,
    val peersGlobal: Long?,
    val peersPerTransfer: Long?,
    val readOnlyDetails: List<String>,
    val listenPort: Long? = null
) {
    private fun value(field: BiglyLimit): Long? = when (field) {
        BiglyLimit.DOWNLOADS -> downloads
        BiglyLimit.TOTAL -> total
        BiglyLimit.RATIO -> stopRatioHundredths
        BiglyLimit.RATE -> downloadRate
        BiglyLimit.START -> automaticStart?.let { if (it) 1L else 0L }
        BiglyLimit.SUFFIX -> suffix?.let { if (it) 1L else 0L }
    }

    operator fun get(field: BiglyLimit) = requireNotNull(value(field))
    val reported get() = BiglyLimit.entries.filter { value(it) != null }

    fun available(field: BiglyLimit): LongRange = when {
        queue.rows.any { !it.stoppedAndKnown } -> LongRange.EMPTY
        field == BiglyLimit.RATIO -> if (stopRatioHundredths != null) BiglyLimit.RATIO_RANGE else LongRange.EMPTY
        field.isSwitch -> if (value(field) != null) 0L..1L else LongRange.EMPTY
        field == BiglyLimit.RATE -> if (downloadRate != null && uploadRate != null) 0L..2_097_151L else LongRange.EMPTY
        downloads !in 1L..total || total > ClientQueueEditor.MAX_SLOTS -> LongRange.EMPTY
        field == BiglyLimit.DOWNLOADS -> 1L..total
        else -> downloads..ClientQueueEditor.MAX_SLOTS
    }

    // XMWebUI can couple both settings when either is set to zero. This
    // qualifies one ordinary Start in an idle download roster, never an edit.
    fun permitsStart(snapshot: BiglyBtRpc.Snapshot): Boolean {
        if (!available(BiglyLimit.DOWNLOADS).isEmpty()) return true
        return total == 0L && downloads in 0L..ClientQueueEditor.MAX_SLOTS &&
            queue.allStoppedAndKnown && snapshot.jobs.isNotEmpty() && snapshot.jobs.all { job ->
                val size = job.totalBytes
                size != null && size > 0 && job.selectedBytes == size &&
                    job.selectedCompletedBytes?.let { it in 0 until size } == true &&
                    job.lifecycleState == ClientRunState.STOPPED
            }
    }

    fun belongsTo(owner: Any) = binding === owner

    fun unchangedExcept(other: BiglyBtLimits, field: BiglyLimit) =
        other == when (field) {
            BiglyLimit.DOWNLOADS -> copy(downloads = other.downloads)
            BiglyLimit.TOTAL -> copy(total = other.total)
            BiglyLimit.RATIO -> copy(stopRatioHundredths = other.stopRatioHundredths)
            BiglyLimit.RATE -> copy(downloadRate = other.downloadRate)
            BiglyLimit.START -> copy(automaticStart = other.automaticStart)
            BiglyLimit.SUFFIX -> copy(suffix = other.suffix)
        }

    override fun toString() = "BiglyBT queue settings (redacted)"

    companion object {
        val detailKeys = listOf("peer-port", "peer-port-random-on-start", "encryption", "dht-enabled",
            "seedRatioLimited")

        // XMWebUI widens the native float to a double, e.g. 1.1 becomes 1.100000023841858.
        // Accept only the exact native representation that writing these hundredths recreates.
        private fun editableRatio(ratio: Double?): Long? {
            if (ratio == null || ratio !in 0.0..1000.0) return null
            val hundredths = Math.round(ratio * 100)
            return hundredths.takeIf { (it / 100.0).toFloat().toDouble() == ratio }
        }

        private fun details(values: JSONObject, readOnlyRatio: Double?) = buildList {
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
            readOnlyRatio?.let { add("Stop ratio · $it (read-only)") }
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
            val ratio = (values.opt(BiglyLimit.RATIO.key) as? Number)?.toDouble()?.takeIf {
                it.isFinite() && it >= 0 && values.opt("seedRatioLimited") == (it > 0)
            }
            val editable = editableRatio(ratio)
            return BiglyBtLimits(binding, instance, queue, downloads, count(BiglyLimit.TOTAL),
                rate(BiglyLimit.RATE.key), rate("speed-limit-up"), editable,
                values.opt(BiglyLimit.START.key) as? Boolean, values.opt(BiglyLimit.SUFFIX.key) as? Boolean,
                values.exactFileInteger("peer-limit-global")?.takeIf { it >= 0 },
                values.exactFileInteger("peer-limit-per-torrent")?.takeIf { it >= 0 }, details(values, ratio.takeIf { editable == null }),
                values.exactFileInteger("peer-port")?.takeIf { it in 1L..65_535L })
        }
    }
}
