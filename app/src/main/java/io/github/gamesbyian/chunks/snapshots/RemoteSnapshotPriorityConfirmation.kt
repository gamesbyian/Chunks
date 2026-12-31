package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The read-only snapshot comparison never submits a priority change. The user
 * must explicitly inspect and approve this separate confirmation dialog.
 */
@Composable
internal fun RemoteSnapshotPriorityConfirmation(
    entry: SnapshotRestorePreviewV1.Entry,
    review: SnapshotRemotePriorityComparison,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    var page by remember(entry) { mutableIntStateOf(0) }
    val changes = review.rows.filter { it.saved != it.current }
    val pageSize = 8
    val offset = page * pageSize
    val end = minOf(offset + pageSize, changes.size)
    ReviewableAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("snapshots.remote_snapshot_priority_confirmation.apply_saved_rtorrent_file_priorities",
            "Apply saved rTorrent file priorities?")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(entry.originalName)
                Text(tr("snapshots.remote_snapshot_priority_confirmation.exact_connected_rtorrent_account_infohash",
                    "Exact connected rTorrent account · Infohash {infoHashV1}",
                    entry.infoHashV1))
                Text(tr("snapshots.remote_snapshot_priority_confirmation.priority_changes_will_be_submitted_one_by",
                    "{changesCount} priority changes will be submitted one by one. Every write is independently verified. Any " +
                    "uncertain reply stops the remaining changes; there is no automatic retry. This does not add, start, stop or move " +
                    "the transfer.",
                    changes.size))
                for (i in offset until end) {
                    val row = changes[i]
                    Text(tr("snapshots.remote_snapshot_priority_confirmation.bytes",
                        "#{index} {path} ({sizeBytes} bytes)\n{currentLabel} → {savedLabel}",
                        row.file.index, row.file.path, row.file.sizeBytes, row.current.label, row.saved.label),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (changes.size > pageSize) {
                    Text(tr("snapshots.remote_snapshot_priority_confirmation.changed_files_of",
                        "Changed files {offset}–{end} of {changesCount}",
                        offset + 1, end, changes.size))
                    Row {
                        TextButton(onClick = { page-- }, enabled = page > 0,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.previous", "Previous")) }
                        TextButton(onClick = { page++ }, enabled = end < changes.size,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.next", "Next")) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm,
                enabled = changes.isNotEmpty() && review.unsupportedCount == 0,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("snapshots.remote_snapshot_priority_confirmation.apply_priorities", "Apply {changesCount} priorities", changes.size))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("common.cancel", "Cancel"))
            }
        }
    )
}
