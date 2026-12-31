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
import java.nio.charset.StandardCharsets
import io.github.gamesbyian.chunks.l10n.tr

/** UI-only pending review. Never persists a raw file, historical Place or passkey. */
internal class LocalSnapshotStoppedRestoreDraft(
    val original: SnapshotVerifiedTorrentDocumentV1.Prepared,
    val archiveFingerprint: String,
    val frozenHashes: List<String>,
    val frozenGeneration: Long,
    /** Existing target hash: check a prior journal, never submit another Add. */
    val recoveryOnly: Boolean = false
)

/** Hash only. No raw historical or new Place paths in journal persistence. */
internal object LocalSnapshotRestoreFingerprint {
    fun of(value: String): String = of(value.toByteArray(StandardCharsets.UTF_8))
    fun of(value: ByteArray): String = SnapshotArchiveV1.digest(value)
}

@Composable
internal fun LocalSnapshotStoppedRestoreReview(
    draft: LocalSnapshotStoppedRestoreDraft,
    selectedPlace: String,
    eligible: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (draft.recoveryOnly) tr("common.check_previous_stopped_restore", "Check previous stopped restore")
                else tr("snapshots.local_snapshot_stopped_restore_review.confirm_one_stopped_snapshot_restore",
                    "Confirm one stopped snapshot restore"),
                style = MaterialTheme.typography.titleMedium)
            Text(tr("common.original", "Original: {originalName}", draft.original.originalName))
            Text(tr("snapshots.local_snapshot_stopped_restore_review.exact_infohash",
                "Exact infohash: {infoHashV1}",
                draft.original.infoHashV1),
                style = MaterialTheme.typography.bodySmall)
            Text(tr("common.new_local_destination", "New local destination: {selectedPlace}", selectedPlace))
            if (draft.recoveryOnly) {
                Text(tr("snapshots.local_snapshot_stopped_restore_review.checks_the_previous_restore_journal_against_this",
                    "Checks the previous restore journal against this local device's current transfer list, stopped state and " +
                    "selected folder. This action never adds, starts, stops, removes or retries a transfer."),
                    style = MaterialTheme.typography.bodySmall)
                Text(tr("snapshots.local_snapshot_stopped_restore_review.choose_the_same_local_destination_that_was",
                    "Choose the same local destination that was reviewed for the original attempt. A matching torrent hash alone " +
                    "cannot confirm the restore. If the journal or folder differs, the attempt remains unresolved."),
                    style = MaterialTheme.typography.bodySmall)
            } else {
                Text(tr("snapshots.local_snapshot_stopped_restore_review.this_adds_this_original_torrent_definition_to",
                    "This adds this original torrent definition to the local device engine stopped, without transferring any " +
                    "downloaded files from the old device or remote client. No historical paths are reused. Existing transfers are " +
                    "never overwritten or removed. The original tracker addresses may contain private passkeys; Chunks will not start " +
                    "contacting peers or trackers until you press Start separately."),
                    style = MaterialTheme.typography.bodySmall)
                Text(tr("snapshots.local_snapshot_stopped_restore_review.a_durable_journal_records_an_attempted_add",
                    "A durable journal records an attempted Add before submission. If confirmation or the app is interrupted, Chunks " +
                    "will require a fresh inventory and explicit recovery review, never an automatic second Add."),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (!eligible) {
                Text(tr("snapshots.local_snapshot_stopped_restore_review.the_local_inventory_or_selected_destination_is",
                    "The local inventory or selected destination is unavailable or has changed. Refresh and recompare before " +
                    "proceeding."),
                    color = MaterialTheme.colorScheme.error)
            }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                Button(onClick = onConfirm, enabled = eligible,
                    modifier = place) {
                    Text(if (draft.recoveryOnly) tr("snapshots.local_snapshot_stopped_restore_review.check_previous_restore_read_only",
                        "Check previous restore (read-only)")
                        else tr("snapshots.local_snapshot_stopped_restore_review.confirm_restore_stopped", "Confirm restore stopped"))
                }
                OutlinedButton(onClick = onCancel,
                    modifier = place) {
                    Text(tr("snapshots.local_snapshot_stopped_restore_review.cancel_restore", "Cancel restore"))
                }
            }
        }
    }
}
