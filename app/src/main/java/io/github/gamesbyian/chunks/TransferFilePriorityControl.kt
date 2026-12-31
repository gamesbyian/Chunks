package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.FilePriorityOutcome
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteFile
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Explicitly selected file only. A stale listing or non-main server view
 * cannot authorize any RPC write; the adapter also preflights path, size,
 * indexed identity and old priority against the live server.
 */
@Composable
internal fun TransferFilePriorityControl(
    remote: RTorrentRemote,
    hash: String,
    index: Int,
    file: RemoteFile,
    snapshotStale: Boolean,
    mainView: Boolean,
    onMutationStarted: () -> Boolean,
    onSettled: () -> Unit
) {
    val valid = remember(hash, index) {
        Regex("[0-9a-fA-F]{40}").matches(hash) && index in 0..11999
    }
    var desired by rememberSaveable(hash, index, file.path, file.sizeBytes, file.priority) {
        mutableStateOf(file.priority)
    }
    var confirming by rememberSaveable(hash, index, file.path, file.sizeBytes, file.priority) { mutableStateOf(false) }
    var attempted by rememberSaveable(hash, index, file.path, file.sizeBytes, file.priority) { mutableStateOf(false) }
    var pending by remember(hash, index, file.path, file.sizeBytes, file.priority) { mutableStateOf(false) }
    var feedback by remember(hash, index, file.path, file.priority) { mutableStateOf<String?>(null) }
    var verified by rememberSaveable(hash, index, file.path, file.sizeBytes, file.priority) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val allowed = valid && file.priority in 0..2 && mainView && !snapshotStale
    val choices = listOf(tr("common.skip", "Skip"), tr("common.normal", "Normal"), tr("common.high", "High"))

    AccentOutlineCard(ChunksColors.Green) {
        Column(Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("transfer_file_priority_control.edit_one_file_priority", "Edit one file priority"), fontWeight = FontWeight.Bold)
            Text(tr("transfer_file_priority_control.file", "File {index}: {path}", index + 1, file.path),
                style = MaterialTheme.typography.bodyMedium)
            Text(tr("transfer_file_priority_control.current",
                "Current: {getOrElse}",
                choices.getOrElse(file.priority) { tr("common.unknown_2", "Unknown") }),
                style = MaterialTheme.typography.bodySmall)
            if (!valid || file.priority !in 0..2) {
                Text(tr("transfer_file_priority_control.this_file_identity_or_priority_is_not",
                    "This file identity or priority is not supported for editing."),
                    color = MaterialTheme.colorScheme.error)
            } else if (!mainView || snapshotStale) {
                Text(tr("transfer_file_priority_control.switch_to_the_main_client_view_and",
                    "Switch to the main client view and refresh the current snapshot before changing file priorities."),
                    color = MaterialTheme.colorScheme.error)
            }
            if (!attempted && !confirming && allowed) {
                RemoteFilePriorityChoices(
                    fileIndex = index,
                    filePath = file.path,
                    desired = desired,
                    onChoose = { desired = it }
                )
                OutlinedButton(
                    onClick = { confirming = true },
                    enabled = desired != file.priority,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(tr("common.review_priority_change", "Review priority change")) }
            }
            if (confirming) {
                Text(tr("transfer_file_priority_control.confirm_file_priority_change", "Confirm file priority change"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold)
                Text(tr("common.exact_infohash", "Exact infohash: {hash}", hash), style = MaterialTheme.typography.bodySmall)
                Text(tr("transfer_file_priority_control.file_index", "File index: {index} · {path}", index, file.path),
                    style = MaterialTheme.typography.bodySmall)
                Text(tr("transfer_file_priority_control.from_to_skipping_a_file_does_not",
                    "From {choices} to {choices2}. Skipping a file does not delete existing bytes, and overlapping pieces may still " +
                    "be downloaded.",
                    choices[file.priority], choices[desired]),
                    style = MaterialTheme.typography.bodySmall)
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button(
                        onClick = {
                            scope.launchMutation(
                                admit = {
                                    onMutationStarted().also { admitted ->
                                        if (!admitted) {
                                            confirming = false
                                            attempted = true
                                            verified = false
                                            feedback = tr("transfer_file_priority_control.another_remote_command_needs_fresh_readback_before",
                                                "Another remote command needs fresh readback before any further action.")
                                        }
                                    }
                                },
                                settle = {
                                    pending = false
                                    onSettled()
                                }
                            ) {
                                confirming = false
                                attempted = true
                                pending = true
                                try {
                                    val result = remote.setFilePriority(
                                        hash, index, file.path, file.sizeBytes, file.priority, desired)
                                    verified = result is FilePriorityOutcome.Verified
                                    feedback = when (result) {
                                        is FilePriorityOutcome.Verified ->
                                            tr("transfer_file_priority_control.verified_by_rtorrent_file_priority_is",
                                                "Verified by rTorrent: file priority is {choices}.",
                                                choices[result.priority])
                                        is FilePriorityOutcome.Unchanged ->
                                            tr("transfer_file_priority_control.the_remote_client_already_reports_this_priority",
                                                "The remote client already reports this priority; no change was sent.")
                                        is FilePriorityOutcome.PendingVerification ->
                                            tr("transfer_file_priority_control.the_remote_client_did_not_yet_verify",
                                                "The remote client did not yet verify the requested file priority. Refresh the file " +
                                                "list before doing anything else.")
                                        is FilePriorityOutcome.Uncertain ->
                                            tr("transfer_file_priority_control.the_priority_request_may_have_applied_inspect",
                                                "The priority request may have applied. Inspect the file list; never blindly repeat " +
                                                "the change.")
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    feedback = tr("transfer_file_priority_control.unable_to_verify_file_priority_a_remote",
                                        "Unable to verify file priority. A remote change may have applied; refresh before attempting " +
                                        "anything else.")
                                    verified = false
                                }
                            }
                        },
                        enabled = allowed && !pending,
                        modifier = place
                    ) { Text(tr("transfer_file_priority_control.confirm_priority", "Confirm priority")) }
                    OutlinedButton(
                        onClick = { confirming = false },
                        modifier = place
                    ) { Text(tr("common.cancel", "Cancel")) }
                }
            }
            if (attempted) {
                Text(tr("transfer_file_priority_control.priority_result", "Priority result"), fontWeight = FontWeight.Bold)
                Text(if (pending) tr("transfer_file_priority_control.checking_file_priority_on_the_remote_client",
                    "Checking file priority on the remote client…") else
                    feedback ?: tr("transfer_file_priority_control.result_unavailable_inspect_the_remote_file_list",
                        "Result unavailable. Inspect the remote file list."),
                    color = if (verified) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
