package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class BiglyLimit(val key: String, private val labelMessage: Message) {
    DOWNLOADS("download-queue-size", message("common.active_downloads", "Active downloads")),
    TOTAL("active-queue-size", message("common.all_active_transfers", "All active transfers")),
    RATE("speed-limit-down", message("rpc.bigly_bt_limits.download_speed_limit", "Download speed limit")),
    UPLOAD("speed-limit-up", message("rpc.bigly_bt_limits.upload_speed_limit", "Upload speed limit")),
    RATIO("seedRatioLimit", message("rpc.bigly_bt_limits.stop_ratio", "Stop ratio")),
    START("start-added-torrents", message("rpc.bigly_bt_limits.automatic_start_for_new_transfers", "Automatic start for new transfers")),
    SUFFIX("rename-partial-files", message("rpc.bigly_bt_limits.incomplete_file_suffix", "Incomplete file suffix")),
    PORT("peer-port", message("rpc.bigly_bt_limits.incoming_tcp_port", "Incoming TCP port")),
    ENCRYPTION("encryption", message("rpc.bigly_bt_limits.peer_encryption", "Peer encryption"));
    val label: String get() = labelMessage.text

    val isSwitch get() = this == START || this == SUFFIX || this == ENCRYPTION
    val isRate get() = this == RATE || this == UPLOAD

    /** These decide which jobs run or stop seeding, so every job must be stopped and identified first. */
    val needsStoppedQueue get() = this == DOWNLOADS || this == TOTAL || this == RATIO

    /** Whether any client could report [value], for a saved report from another one. */
    fun plausible(value: Long) = when {
        isSwitch -> value in 0L..1L
        this == RATIO -> value in RATIO_RANGE
        this == PORT -> value in PORT_RANGE
        else -> value in 0L..Int.MAX_VALUE.toLong()
    }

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
        if (this == ENCRYPTION) return if (target == 1L) "required" else "preferred"
        return target == 1L
    }

    fun display(value: Long) = when {
        this == ENCRYPTION -> if (value == 1L) "Required" else "Preferred"
        isSwitch -> if (value == 1L) "On" else "Off"
        this == PORT -> value.toString()
        this == RATIO -> if (value == 0L) "Off" else input(value)
        isRate -> if (value == 0L) "Unlimited" else "$value KiB/s"
        value == 0L -> "0 reported"
        else -> value.toString()
    }

    companion object {
        val RATIO_RANGE = 0L..100_000L
        val PORT_RANGE = 1L..65_535L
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
    val listenPort: Long? = null,
    val encryptionRequired: Boolean? = null,
    val randomPort: Boolean? = null,
    val folder: String? = null
) {
    private fun value(field: BiglyLimit): Long? = when (field) {
        BiglyLimit.DOWNLOADS -> downloads
        BiglyLimit.TOTAL -> total
        BiglyLimit.RATIO -> stopRatioHundredths
        BiglyLimit.RATE -> downloadRate
        BiglyLimit.UPLOAD -> uploadRate
        BiglyLimit.START -> automaticStart?.let { if (it) 1L else 0L }
        BiglyLimit.SUFFIX -> suffix?.let { if (it) 1L else 0L }
        BiglyLimit.PORT -> listenPort
        BiglyLimit.ENCRYPTION -> encryptionRequired?.let { if (it) 1L else 0L }
    }

    operator fun get(field: BiglyLimit) = requireNotNull(value(field))
    val reported get() = BiglyLimit.entries.filter { value(it) != null }

    fun available(field: BiglyLimit): LongRange = when {
        field.needsStoppedQueue && queue.rows.any { !it.stoppedAndKnown } -> LongRange.EMPTY
        field == BiglyLimit.RATIO -> if (stopRatioHundredths != null) BiglyLimit.RATIO_RANGE else LongRange.EMPTY
        field.isSwitch -> if (value(field) != null) 0L..1L else LongRange.EMPTY
        // BiglyBT picks its own port at launch while this is on, so a chosen one would not last.
        field == BiglyLimit.PORT -> if (listenPort != null && randomPort == false) BiglyLimit.PORT_RANGE else LongRange.EMPTY
        field.isRate -> if (downloadRate != null && uploadRate != null) 0L..2_097_151L else LongRange.EMPTY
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

    /** With every other job stopped, whether BiglyBT may run one. Zero is no limit. */
    val admitsOne get() = total == 0L || downloads in 1L..total

    fun belongsTo(owner: Any) = binding === owner

    fun unchangedExcept(other: BiglyBtLimits, field: BiglyLimit) =
        other == when (field) {
            BiglyLimit.DOWNLOADS -> copy(downloads = other.downloads)
            BiglyLimit.TOTAL -> copy(total = other.total)
            BiglyLimit.RATIO -> copy(stopRatioHundredths = other.stopRatioHundredths)
            BiglyLimit.RATE -> copy(downloadRate = other.downloadRate)
            BiglyLimit.START -> copy(automaticStart = other.automaticStart)
            BiglyLimit.SUFFIX -> copy(suffix = other.suffix)
            BiglyLimit.UPLOAD -> copy(uploadRate = other.uploadRate)
            BiglyLimit.PORT -> copy(listenPort = other.listenPort)
            BiglyLimit.ENCRYPTION -> copy(encryptionRequired = other.encryptionRequired)
        }

    fun unchangedExceptFolder(other: BiglyBtLimits) = other == copy(folder = other.folder)

    override fun toString() = "BiglyBT queue settings (redacted)"

    companion object {
        val detailKeys = listOf("peer-port-random-on-start", "dht-enabled", "seedRatioLimited", "download-dir")

        // XMWebUI widens the native float to a double, e.g. 1.1 becomes 1.100000023841858.
        // Accept only the exact native representation that writing these hundredths recreates.
        private fun editableRatio(ratio: Double?): Long? {
            if (ratio == null || ratio !in 0.0..1000.0) return null
            val hundredths = Math.round(ratio * 100)
            return hundredths.takeIf { (it / 100.0).toFloat().toDouble() == ratio }
        }

        private fun details(values: JSONObject, readOnlyRatio: Double?) = buildList {
            (values.opt("peer-port-random-on-start") as? Boolean)?.let {
                add(tr("rpc.bigly_bt_limits.random_port_on_launch_on_read_only",
                    "Random port on launch · {value, select, yes {On} other {Off}} (read-only)",
                    it))
            }
            // XMWebUI includes the initializing state in its DHT flag.
            (values.opt("dht-enabled") as? Boolean)?.let {
                add(tr("rpc.bigly_bt_limits.dht_enabled_or_starting_read_only",
                    "DHT · {value, select, yes {Enabled or starting} other {Not reported active}} (read-only)",
                    it))
            }
            readOnlyRatio?.let { add(tr("rpc.bigly_bt_limits.stop_ratio_read_only", "Stop ratio · {value} (read-only)", it)) }
        }

        fun from(binding: Any, instance: String, queue: BiglyBtQueueRoster, values: JSONObject): BiglyBtLimits {
            fun count(field: BiglyLimit) = values.exactFileInteger(field.key)?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
                ?: throw IOException(tr("rpc.bigly_bt_limits.missing_biglybt_queue_limit", "Missing BiglyBT queue limit"))
            val downloads = count(BiglyLimit.DOWNLOADS)
            if (values.opt("download-queue-enabled") != (downloads > 0))
                throw IOException(tr("rpc.bigly_bt_limits.conflicting_biglybt_queue_limits", "Conflicting BiglyBT queue limits"))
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
                values.exactFileInteger("peer-port")?.takeIf { it in BiglyLimit.PORT_RANGE },
                when (values.opt("encryption")) { "required" -> true; "preferred" -> false; else -> null },
                values.opt("peer-port-random-on-start") as? Boolean,
                (values.opt("download-dir") as? String)?.takeIf(BiglyBtAddPlan::usableFolder))
        }
    }
}
