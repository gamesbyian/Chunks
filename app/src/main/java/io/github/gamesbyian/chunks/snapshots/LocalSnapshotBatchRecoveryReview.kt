package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import io.github.gamesbyian.chunks.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/** Process-only readback request; never stores archive contents or historical paths. */
internal data class LocalSnapshotBatchRecoveryDraft(
    val hashes: List<String>,
    val archiveFingerprint: String,
    val frozenHashes: List<String>,
    val frozenGeneration: Long
)

/** One separate, explicit *read-only to the engine* batch recovery review. */
@Composable
internal fun LocalSnapshotBatchRecoveryReview(
    draft: LocalSnapshotBatchRecoveryDraft,
    selectedPlace: String,
    eligible: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("snapshots.local_snapshot_batch_recovery_review.check_previous_stopped_snapshot_restores",
                "Check previous stopped snapshot restores"),
                style = MaterialTheme.typography.titleMedium)
            Text(tr("snapshots.local_snapshot_batch_recovery_review.definitions_to_check",
                "Definitions to check: {hashesCount}",
                draft.hashes.size))
            Text(tr("snapshots.local_snapshot_batch_recovery_review.folder_to_check_must_match_the_previous",
                "Folder to check (must match the previous review): {selectedPlace}",
                selectedPlace))
            Text(tr("snapshots.local_snapshot_batch_recovery_review.select_the_same_folder_originally_approved_for",
                "Select the SAME folder originally approved for these restores. Chunks will reopen only existing journals, then check " +
                "the current complete Local transfer inventory, stopped state and exact folder. A matching hash alone never proves " +
                "restoration."),
                style = MaterialTheme.typography.bodySmall)
            Text(tr("snapshots.local_snapshot_batch_recovery_review.no_transfer_will_be_added_started_stopped",
                "No transfer will be added, started, stopped, retried, removed or downloaded. Independently confirmed stopped jobs " +
                "may have their existing journal marked verified. Missing or unreadable journals remain unresolved; this action never " +
                "initializes replacements."),
                style = MaterialTheme.typography.bodySmall)
            if (!eligible) Text(
                tr("snapshots.local_snapshot_batch_recovery_review.the_selected_folder_or_local_inventory_is",
                    "The selected folder or local inventory is not ready or changed. Refresh the snapshot comparison before checking " +
                    "again."),
                color = MaterialTheme.colorScheme.error)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                Button(onClick = onConfirm, enabled = eligible,
                    modifier = place) {
                    Text(tr("snapshots.local_snapshot_batch_recovery_review.check_previous_restores_read_only",
                        "Check {hashesCount} previous restores (read-only)",
                        draft.hashes.size))
                }
                OutlinedButton(onClick = onCancel,
                    modifier = place) {
                    Text(tr("snapshots.local_snapshot_batch_recovery_review.cancel_restore_check", "Cancel restore check"))
                }
            }
        }
    }
}
