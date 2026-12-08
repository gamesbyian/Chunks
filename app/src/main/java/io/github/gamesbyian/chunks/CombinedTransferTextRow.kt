package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/** A fresh, exact displayed row is the only source for its clipboard actions. */
internal fun EnvironmentTransferSnapshot?.allowsRowCopy(
    row: UnifiedTransferObservation,
    nowEpochMillis: Long
): Boolean = this != null && canClaimCompleteLiveInventory &&
    !EnvironmentSnapshots.serverInventoryIsOutOfDate(observedAtEpochMillis, nowEpochMillis) &&
    transfers.any { it == row }

/** Read-only presentation inside the same Transfers list while text selection is enabled. */
@Composable
internal fun CombinedTransferTextRow(
    row: UnifiedTransferObservation,
    label: String,
    source: EnvironmentTransferSnapshot?,
    isAuthorized: () -> Boolean
) {
    val live = source?.canClaimCompleteLiveInventory == true
    TextCopyScope(enabled = live, generation = row.key to source?.readContinuity?.ownerGeneration,
        sensitive = true, isAuthorized = isAuthorized) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SelectableInfoText(environmentToggleName(row.key.environment, label),
                style = MaterialTheme.typography.labelSmall)
            SelectableInfoText(row.displayName, style = MaterialTheme.typography.titleSmall)
            SelectableInfoText(combinedCompactRowFacts(row, fresh = live), style = MaterialTheme.typography.bodySmall)
            combinedRowFreshnessLabel(source)?.let {
                SelectableInfoText(it, style = MaterialTheme.typography.bodySmall)
            }
            if (row.hasError) SelectableInfoText("Needs attention in its own list",
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.Red)
            CopyTextButton(CopyTextValue("Copy transfer name", row.displayName))
        }
    }
}
