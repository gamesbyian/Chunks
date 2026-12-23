package io.github.gamesbyian.chunks.model

/**
 * Optional facts a remote client reports with its transfer list. An odd or missing value is
 * unknown. It never fails the inventory and is never shown as zero.
 */
internal object ReportedTransferFacts {
    private const val MAX_EPOCH_SECONDS = 4_102_444_800L // 2100

    /** Ratio in thousandths. A negative value, or qBittorrent's 9999 cap, means no finite ratio. */
    fun ratioThousandths(raw: Any?): Long? {
        val value = (raw as? Number)?.toDouble() ?: return null
        return value.takeIf { it.isFinite() && it >= 0.0 && it < 9_999.0 }?.let { Math.round(it * 1_000) }
    }

    /** Whole or fractional epoch seconds as milliseconds. Zero and negative values mean not recorded. */
    fun addedAtMillis(raw: Any?): Long? {
        val seconds = (raw as? Number)?.toDouble() ?: return null
        return seconds.takeIf { it.isFinite() && it >= 1.0 && it <= MAX_EPOCH_SECONDS }?.let { it.toLong() * 1_000 }
    }
}
