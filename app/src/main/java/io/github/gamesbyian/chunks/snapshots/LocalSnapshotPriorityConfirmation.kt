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

@Composable
internal fun LocalSnapshotPriorityConfirmation(
    review: LocalSnapshotPriorityRestore,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    var page by remember(review) { mutableIntStateOf(0) }
    val pageSize = 8
    val offset = page * pageSize
    val end = minOf(offset + pageSize, review.files.size)
    ReviewableAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("snapshots.local_snapshot_priority_confirmation.apply_saved_file_priorities", "Apply saved file priorities?")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(review.target.name)
                Text(tr("snapshots.local_snapshot_priority_confirmation.local_device_stopped", "Local Device · Stopped"))
                val identity = review.target.verifiedV2Identity
                if (identity == null) Text(tr("snapshots.local_snapshot_priority_confirmation.infohash",
                    "Infohash {infoHash}",
                    review.target.infoHash))
                else {
                    identity.v1?.let { Text(tr("common.v1_4", "v1 {value}", it)) }
                    Text(tr("common.v2_2", "v2 {v2}", identity.v2))
                }
                Text(tr("snapshots.local_snapshot_priority_confirmation.current_folder", "Current folder {place}", review.target.place))
                Text(tr("snapshots.local_snapshot_priority_confirmation.of_file_priorities_will_change_the_transfer",
                    "{changeCount} of {filesCount} file priorities will change. The transfer stays stopped.",
                    review.changeCount, review.files.size))
                for (index in offset until end) {
                    val saved = review.files[index]
                    val current = review.target.files[index].priority
                    val label = SnapshotFilePriorities.Level.entries
                        .firstOrNull { it.local == current }?.label ?: tr("snapshots.local_snapshot_priority_confirmation.native_priority",
                            "Native priority {current}",
                            current)
                    Text(tr("snapshots.local_snapshot_priority_confirmation.bytes",
                        "#{index} {path} ({sizeBytes} bytes)\n{label} → {levelLabel}",
                        saved.file.index, saved.file.path, saved.file.sizeBytes, label, saved.level.label), style = MaterialTheme.typography.bodySmall)
                }
                if (review.files.size > pageSize) {
                    Text(tr("snapshots.local_snapshot_priority_confirmation.files_of",
                        "Files {offset}–{end} of {filesCount}",
                        offset + 1, end, review.files.size))
                    Row {
                        TextButton(onClick = { page-- }, enabled = page > 0,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.previous", "Previous")) }
                        TextButton(onClick = { page++ }, enabled = end < review.files.size,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.next", "Next")) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("snapshots.local_snapshot_priority_confirmation.apply_priorities", "Apply priorities"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("common.cancel", "Cancel"))
            }
        }
    )
}
