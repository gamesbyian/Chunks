package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One explicit approval for a bounded series of individually verified
 * non-idempotent stopped rTorrent Adds. A review or folder pick is never
 * permission to submit this batch. The draft remains in process memory.
 */
@Composable
internal fun RemoteSnapshotBatchStoppedConfirmation(
    draft: SnapshotRemoteBatchStoppedRestore.Draft,
    accountLabel: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    ReviewableAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(tr("snapshots.remote_snapshot_batch_stopped_confirmation.confirm_stopped_remote_restores",
            "Confirm {draftCount} stopped remote restores",
            draft.count)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("snapshots.remote_snapshot_batch_stopped_confirmation.rtorrent_account",
                    "rTorrent account: {accountLabel}",
                    accountLabel))
                Text((if (draft.serverDefault) tr("snapshots.remote_snapshot_batch_stopped_confirmation.current_remote_default_place",
                    "Current remote default Place: ")
                    else tr("snapshots.remote_snapshot_batch_stopped_confirmation.reviewed_remote_folder", "Reviewed remote folder: ")) + draft.place)
                Text(tr("snapshots.remote_snapshot_batch_stopped_confirmation.these_original_torrent_definitions_may_contain_private",
                    "These original torrent definitions may contain private tracker addresses and passkeys. Confirmation sends them " +
                    "to this exact rTorrent account one at a time and leaves each new job STOPPED."))
                // All reviewed identities are individually available by
                // scrolling, never only a hidden count of unreviewed writes.
                for ((hash, name) in draft.items) {
                    Text(name + " · " + hash)
                }
                Text(tr("snapshots.remote_snapshot_batch_stopped_confirmation.chunks_checks_every_previous_restore_journal_before",
                    "Chunks checks EVERY previous restore journal before the first remote Add, then independently checks each stopped " +
                    "job and folder before proceeding. The first uncertain result stops all remaining work. No retries, rollback, " +
                    "Start or downloaded payload copies are attempted."))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 52.dp)) {
                Text(tr("snapshots.remote_snapshot_batch_stopped_confirmation.confirm_stopped_restores",
                    "Confirm {draftCount} stopped restores",
                    draft.count))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("common.cancel", "Cancel"))
            }
        }
    )
}

/** No restore authority. Only the existing journal preflight may prepare a confirmation. */
@Composable
internal fun RemoteRestoreSelection(items: List<Pair<String, String>>, enabled: Boolean,
    onReview: (List<String>) -> Unit) {
    val limit = SnapshotRemoteBatchStoppedRestore.MAX_ITEMS
    val all = remember(items) { items.toMap() }
    if (items.size < 2 || items.size != all.size) return
    var chosen by remember(items) { mutableStateOf(if (all.size <= limit) all else emptyMap()) }
    var expanded by remember(items) { mutableStateOf(all.size > limit) }
    OutlinedButton(onClick = { expanded = !expanded }, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (expanded) tr("snapshots.remote_snapshot_batch_stopped_confirmation.hide_restore_selection", "Hide restore selection") else tr("snapshots.remote_snapshot_batch_stopped_confirmation.choose_definitions_to_restore",
            "Choose definitions to restore"))
    }
    if (expanded) SnapshotSelection(items, chosen, enabled, restoreLimit = limit) { next ->
        if (enabled && next.size <= limit && next.all { (hash, name) -> all[hash] == name }) chosen = next
    }
    val selected = chosen
    if (selected.size in 2..limit) {
        OutlinedButton(onClick = {
            if (enabled && chosen == selected) onReview(selected.keys.toList())
        }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text(tr("snapshots.remote_snapshot_batch_stopped_confirmation.review_stopped_remote_restores",
                "Review {selectedCount} stopped remote restores",
                selected.size))
        }
    } else Text(tr("snapshots.remote_snapshot_batch_stopped_confirmation.select_at_least_two_definitions_for_a",
        "Select at least two definitions for a group or review one separately below."))
}
