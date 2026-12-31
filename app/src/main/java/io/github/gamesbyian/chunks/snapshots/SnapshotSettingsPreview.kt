package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

private const val FILES_PER_PAGE = 10

@Composable
internal fun SnapshotSettingsPreview(
    entry: SnapshotRestorePreviewV1.Entry,
    target: SnapshotRestoreTarget
) {
    entry.displayAlias?.let {
        Text(tr("snapshots.snapshot_settings_preview.saved_chunks_display_alias", "Saved Chunks display alias: {value}", it), style = MaterialTheme.typography.bodySmall)
    }
    val files = entry.fileMappings
    if (files.isEmpty()) {
        Text(tr("snapshots.snapshot_settings_preview.no_verified_file_priorities_in_this_record",
            "No verified file priorities in this record."), style = MaterialTheme.typography.bodySmall)
        return
    }
    var expanded by remember(entry) { mutableStateOf(false) }
    var page by remember(entry) { mutableIntStateOf(0) }
    val unsupported = if (target.supportsLowPriority) 0
        else files.count { it.level == SnapshotFilePriorities.Level.LOW }
    if (unsupported > 0) Text(
        tr("snapshots.snapshot_settings_preview.low_priorities_are_unsupported_by",
            "{unsupported} Low priorities are unsupported by {targetTitle}.",
            unsupported, target.title),
        style = MaterialTheme.typography.bodySmall
    )
    OutlinedButton(
        onClick = { expanded = !expanded },
        modifier = Modifier.heightIn(min = 48.dp)
    ) { Text(if (expanded) tr("snapshots.snapshot_settings_preview.hide_file_priority_mapping", "Hide file priority mapping") else tr("snapshots.snapshot_settings_preview.review_file_priorities",
        "Review {filesCount} file priorities",
        files.size)) }
    if (expanded) {
        Text(tr("snapshots.snapshot_settings_preview.original_file_layout_target_file_paths_have",
            "Original file layout. Target file paths have not been checked."),
            style = MaterialTheme.typography.bodySmall)
        val offset = page * FILES_PER_PAGE
        files.drop(offset).take(FILES_PER_PAGE).forEach { mapping ->
            val file = mapping.file
            val missing = !target.supportsLowPriority && mapping.level == SnapshotFilePriorities.Level.LOW
            val suffix = if (missing) tr("snapshots.snapshot_settings_preview.unsupported", " (unsupported)") else ""
            Text(tr("snapshots.snapshot_settings_preview.bytes",
                "#{index} {path} ({sizeBytes} bytes) · {levelLabel}{suffix}",
                file.index, file.path, file.sizeBytes, mapping.level.label, suffix),
                style = MaterialTheme.typography.bodySmall)
        }
        if (files.size > FILES_PER_PAGE) ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(
                onClick = { page-- }, enabled = page > 0,
                modifier = place
            ) { Text(tr("common.previous_files", "Previous files")) }
            OutlinedButton(
                onClick = { page++ }, enabled = offset + FILES_PER_PAGE < files.size,
                modifier = place
            ) { Text(tr("common.next_files", "Next files")) }
        }
    }
}
