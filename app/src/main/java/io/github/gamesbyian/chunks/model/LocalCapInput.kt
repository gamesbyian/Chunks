package io.github.gamesbyian.chunks.model

import java.math.BigDecimal

/**
 * Decimal GiB input for an OPTIONAL, advisory-only local download-folder limit.
 * Never feeds filesystem delete or libtorrent pause/resume commands.
 */
object LocalCapInput {
    private val decimal = Regex("(?:[1-9][0-9]{0,10}|0)(?:\\.[0-9]{1,3})?")
    private val gib = BigDecimal(1024L * 1024 * 1024)

    fun warningPercent(text: String): Int? =
        text.trim().takeIf { it.matches(Regex("[1-9][0-9]?")) }?.toInt()

    fun warningStatus(cap: Long?, used: Long?, percent: Int?): String? {
        if (cap == null || cap <= 0 || percent == null || percent !in 1..99) return null
        if (used == null || used < 0) return "Custom warning at $percent% · usage unknown"
        val threshold = thresholdBytes(cap, percent)
        return if (used >= threshold) "Custom warning reached · at least $percent% used ($threshold bytes or more)"
            else "Below custom warning · $percent% ($threshold bytes)"
    }

    internal fun thresholdBytes(cap: Long, percent: Int): Long {
        require(cap > 0 && percent in 1..99)
        // Round upward to the first whole byte at or above the threshold.
        return cap / 100 * percent + (cap % 100 * percent + 99) / 100
    }

    fun parseGiB(text: String): Long? {
        val trimmed = text.trim()
        if (!decimal.matches(trimmed)) return null
        val bytes = BigDecimal(trimmed).multiply(gib)
        if (bytes < BigDecimal.ONE || bytes > BigDecimal.valueOf(Long.MAX_VALUE)) return null
        return bytes.toLong()
    }

    fun formatGiB(bytes: Long): String {
        require(bytes > 0)
        return BigDecimal.valueOf(bytes).divide(gib, 3, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
    }

    /** Incomplete/inaccessible scan is unknown, never a precise quota state. */
    fun assessment(capBytes: Long?, folder: LocalFolderInventory?, freeBytes: Long?): StorageAssessment {
        val complete = folder?.complete == true && folder.logicalBytes != null
        val used = folder?.logicalBytes?.takeIf { complete }
        return StorageBudgetAdvisor.assess(StorageBudget("local-app-download-folder", capBytes, used, freeBytes))
    }
}
