package io.github.gamesbyian.chunks.model

/**
 * Pure, state-driven alert deduplication for an OPTIONAL device-volume quota.
 * Never generates a notification, runs a timer, writes files or pauses torrents.
 *
 * The preference owner persists the latch by the exact folder or volume.
 * Unknown/stale measurements preserve it to avoid repeated alerts on reconnect.
 */
data class StorageWarningDecision(
    val nextLatch: StorageWarning,
    val newNotice: StorageWarning?
)

object StorageWarningHysteresis {
    fun transition(budget: StorageBudget, previousLatch: StorageWarning): StorageWarningDecision {
        val cap = budget.capBytes
        if (cap == null) return StorageWarningDecision(StorageWarning.NONE, null)
        val used = budget.allocatedBytes
            ?: return StorageWarningDecision(previousLatch, null)

        val current = StorageBudgetAdvisor.warning(cap, used)
        if (current.thresholdPercent > previousLatch.thresholdPercent) {
            return StorageWarningDecision(current, current)
        }
        // A 5 percentage-point gap below the previously warned band prevents repeat alerts.
        if (current.thresholdPercent < previousLatch.thresholdPercent &&
            used < StorageBudgetAdvisor.percentageCeiling(cap, previousLatch.thresholdPercent - 5)) {
            return StorageWarningDecision(current, null)
        }
        return StorageWarningDecision(previousLatch, null)
    }
}
