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
        title = { Text("Confirm ${draft.count} stopped remote restores") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("rTorrent account: $accountLabel")
                Text((if (draft.serverDefault) "Current remote default Place: "
                    else "Reviewed remote folder: ") + draft.place)
                Text("These original torrent definitions may contain private tracker " +
                    "addresses and passkeys. Confirmation sends them to this exact " +
                    "rTorrent account one at a time and leaves each new job STOPPED.")
                // All reviewed identities are individually available by
                // scrolling, never only a hidden count of unreviewed writes.
                for ((hash, name) in draft.items) {
                    Text(name + " · " + hash)
                }
                Text("Chunks checks EVERY previous restore journal before the first " +
                    "remote Add, then independently checks each stopped job and " +
                    "folder before proceeding. The first uncertain result stops " +
                    "all remaining work. No retries, rollback, Start or downloaded " +
                    "payload copies are attempted.")
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 52.dp)) {
                Text("Confirm ${draft.count} stopped restores")
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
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
        Text(if (expanded) "Hide restore selection" else "Choose definitions to restore")
    }
    if (expanded) SnapshotSelection(items, chosen, enabled, restoreLimit = limit) { next ->
        if (enabled && next.size <= limit && next.all { (hash, name) -> all[hash] == name }) chosen = next
    }
    val selected = chosen
    if (selected.size in 2..limit) {
        OutlinedButton(onClick = {
            if (enabled && chosen == selected) onReview(selected.keys.toList())
        }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text("Review ${selected.size} stopped remote restores")
        }
    } else Text("Select at least two definitions for a group or review one separately below.")
}
