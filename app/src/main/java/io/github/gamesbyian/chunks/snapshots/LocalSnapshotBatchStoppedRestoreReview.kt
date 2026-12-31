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

/** Process-only original definitions and complete-inventory review, never SavedState. */
internal data class LocalSnapshotBatchStoppedRestoreDraft(
    val originals: List<SnapshotVerifiedTorrentDocumentV1.Prepared>,
    val archiveFingerprint: String,
    val frozenHashes: List<String>,
    val frozenGeneration: Long
)

/**
 * This is the ONE explicit authorization for a bounded group. Files are
 * independently prepared before entering it, and no source/historical path is
 * persisted or displayed as a new destination. Each item must be confirmed
 * stopped at this same current Local Place before the next Add can begin.
 */
@Composable
internal fun LocalSnapshotBatchStoppedRestoreReview(
    draft: LocalSnapshotBatchStoppedRestoreDraft,
    selectedPlace: String,
    eligible: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("snapshots.local_snapshot_batch_stopped_restore_review.confirm_stopped_snapshot_restores",
                "Confirm {originalsCount} stopped snapshot restores",
                draft.originals.size),
                style = MaterialTheme.typography.titleMedium)
            Text(tr("common.new_local_destination", "New local destination: {selectedPlace}", selectedPlace))
            draft.originals.take(5).forEach {
                Text(it.originalName + " · " + it.infoHashV1.take(12),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (draft.originals.size > 5)
                Text(tr("snapshots.local_snapshot_batch_stopped_restore_review.and_more_verified_definitions",
                    "And {originalsCount} more verified definitions.",
                    draft.originals.size - 5),
                    style = MaterialTheme.typography.bodySmall)
            Text(tr("snapshots.local_snapshot_batch_stopped_restore_review.this_one_confirmation_authorizes_up_to_separate",
                "This one confirmation authorizes up to {originalsCount} separate stopped Local Adds, in order. Chunks independently " +
                "verifies each one at the selected folder before proceeding. The first uncertain Add, stale inventory or journal " +
                "error stops the rest. It never retries an uncertain write, starts a transfer or copies downloaded files.",
                draft.originals.size),
                style = MaterialTheme.typography.bodySmall)
            Text(tr("snapshots.local_snapshot_batch_stopped_restore_review.these_originals_may_contain_private_tracker_passkeys",
                "These originals may contain private tracker passkeys. The snapshot's old remote paths and settings are not reused. " +
                "You must Start any successfully restored transfer separately."),
                style = MaterialTheme.typography.bodySmall)
            if (!eligible) Text(
                tr("snapshots.local_snapshot_batch_stopped_restore_review.the_local_inventory_current_destination_or_reviewed",
                    "The local inventory, current destination or reviewed source changed. Refresh and compare the snapshot before " +
                    "another confirmation."),
                color = MaterialTheme.colorScheme.error
            )
            ResponsiveActionGroup(maxColumns = 2) { place ->
                Button(onClick = onConfirm, enabled = eligible,
                    modifier = place) {
                    Text(tr("snapshots.local_snapshot_batch_stopped_restore_review.confirm_stopped_restores",
                        "Confirm {originalsCount} stopped restores",
                        draft.originals.size))
                }
                OutlinedButton(onClick = onCancel,
                    modifier = place) {
                    Text(tr("snapshots.local_snapshot_batch_stopped_restore_review.cancel_batch_restore", "Cancel batch restore"))
                }
            }
        }
    }
}
