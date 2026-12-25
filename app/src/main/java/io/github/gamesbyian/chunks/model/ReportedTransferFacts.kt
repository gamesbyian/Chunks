package io.github.gamesbyian.chunks.model

/**
 * Optional facts a remote client reports with its transfer list. An odd or missing value is
 * unknown. It never fails the inventory and is never shown as zero.
 */
internal object ReportedTransferFacts {
    private const val MAX_LABELS = 200
    private const val MAX_LABEL_LENGTH = 1_024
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

    /** A whole byte count or other counter that cannot be negative. */
    fun counter(raw: Any?): Long? = (raw as? Number)?.toString()?.toLongOrNull()?.takeIf { it >= 0 }

    /** One-based place in the client's queue, from its own number and the number that it gives the first place. */
    fun queuePlace(raw: Any?, first: Int): Int? = counter(raw)?.let { it - first + 1 }?.takeIf { it in 1..10_000_000 }?.toInt()

    /** The moment that was [raw] seconds ago. Some clients report time since the last transfer, and a negative value when there was none.
     * It is kept to the minute, so the same moment read again a second later does not look like news. */
    fun momentsAgo(raw: Any?, nowMillis: Long): Long? =
        counter(raw)?.takeIf { it <= MAX_EPOCH_SECONDS }?.let { (nowMillis - it * 1_000) / 60_000 * 60_000 }?.takeIf { it > 0 }

    /**
     * When the transfer finished. Clients keep an earlier time after more files are chosen or data is lost, so it
     * counts only while the transfer is complete.
     */
    fun finishedAt(reportedMillis: Long?, progressPpm: Int?): Long? = reportedMillis?.takeIf { it > 0 && progressPpm == 1_000_000 }

    /**
     * The client's own labels, from one text or a list of them. Empty means that the client says there are none;
     * null means that it did not say, or said something else.
     */
    fun labels(raw: Any?): List<String>? {
        val values = when (raw) {
            is String -> listOf(raw)
            is org.json.JSONArray -> List(raw.length()) { raw.opt(it) as? String ?: return null }
            else -> return null
        }
        if (values.size > MAX_LABELS || values.any { it.length > MAX_LABEL_LENGTH }) return null
        return values.map { value -> value.filterNot(Char::isISOControl).trim() }.filter(String::isNotEmpty).distinct()
    }
}
