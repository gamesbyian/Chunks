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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun RemoteSnapshotDefinitionConfirmation(
    review: SnapshotRemoteDefinitionRestore.Review,
    accountLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    ReviewableAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (review.recoveryOnly) tr("common.check_previous_remote_restore", "Check previous remote restore") else tr("common.restore_stopped", "Restore stopped")) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(accountLabel)
                Text(review.name)
                Text(tr("common.infohash_2", "Infohash: {hash}", review.hash))
                Text((if (review.serverDefault) tr("snapshots.remote_snapshot_definition_confirmation.remote_default_place",
                    "Remote default Place: ")
                    else tr("snapshots.remote_snapshot_definition_confirmation.explicitly_reviewed_remote_folder",
                        "Explicitly reviewed remote folder: ")) + review.place)
                if (review.recoveryOnly) {
                    Text(tr("snapshots.remote_snapshot_definition_confirmation.checks_the_journal_and_the_transfer_at",
                        "Checks the journal and the transfer at the reviewed Place. Read-only."))
                } else {
                    Text(tr("snapshots.remote_snapshot_definition_confirmation.sends_the_original_torrent_definition_including_its",
                        "Sends the original torrent definition, including its tracker addresses, to this account and leaves the " +
                        "transfer stopped. Saved priorities require a separate confirmation."))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (review.recoveryOnly) tr("snapshots.remote_snapshot_definition_confirmation.check_restore", "Check restore") else tr("snapshots.remote_snapshot_definition_confirmation.confirm_stopped_restore",
                    "Confirm stopped restore"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    )
}
