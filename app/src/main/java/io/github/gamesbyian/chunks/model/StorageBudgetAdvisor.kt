package io.github.gamesbyian.chunks.model

/**
 * Advisory quota computation only. No filesystem writes, pause commands or deletion rights.
 * Null measurements are unknown and must never be interpreted as zero.
 */
enum class StorageWarning(internal val thresholdPercent: Int) {
    NONE(0), SEVENTY(70), EIGHTY_FIVE(85), NINETY_FIVE(95), OVER_CAP(100), UNKNOWN(0)
}

data class StorageBudget(
    val volumeId: String,
    val capBytes: Long?,
    val allocatedBytes: Long?,
    val freeBytes: Long?
) {
    init {
        require(volumeId.isNotBlank())
        require(capBytes == null || capBytes > 0)
        require(allocatedBytes == null || allocatedBytes >= 0)
        require(freeBytes == null || freeBytes >= 0)
    }
}

data class StorageAssessment(
    val warning: StorageWarning,
    val remainingWithinCapBytes: Long?,
    val estimatedHeadroomBytes: Long?
)

object StorageBudgetAdvisor {
    fun assess(budget: StorageBudget): StorageAssessment {
        val cap = budget.capBytes
        val used = budget.allocatedBytes
        val free = budget.freeBytes
        val remaining = if (cap != null && used != null) (cap - used).coerceAtLeast(0) else null
        val headroom = when {
            remaining != null && free != null -> minOf(remaining, free)
            cap == null -> free
            else -> null
        }
        val warning = when {
            cap == null -> StorageWarning.NONE
            used == null -> StorageWarning.UNKNOWN
            else -> warning(cap, used)
        }
        return StorageAssessment(warning, remaining, headroom)
    }

    private val bands = StorageWarning.entries
        .filter { it.thresholdPercent > 0 }
        .sortedByDescending { it.thresholdPercent }

    internal fun warning(cap: Long, used: Long): StorageWarning =
        bands.firstOrNull { used >= percentageCeiling(cap, it.thresholdPercent) } ?: StorageWarning.NONE

    // Exact comparison without overflowing used * 100 or cap * percentage.
    internal fun percentageCeiling(cap: Long, percentage: Int): Long =
        (cap / 100) * percentage + ((cap % 100) * percentage + 99) / 100
}
