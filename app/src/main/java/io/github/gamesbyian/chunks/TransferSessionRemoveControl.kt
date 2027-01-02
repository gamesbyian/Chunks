package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteDeleteDataOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteDeleteCapability
import io.github.gamesbyian.chunks.rpc.RemoteRemovalStage
import io.github.gamesbyian.chunks.rpc.SessionEraseOutcome
import io.github.gamesbyian.chunks.rpc.SessionEraseRecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Postconditions are exact-session hash reads, not membership of the named
 * `main` view. A torrent can remain in rTorrent's session while hidden from
 * `main`, so never misdescribe a hidden-view result as session removal.
 */
internal fun sessionEraseFeedback(response: SessionEraseOutcome): String = when (response) {
    is SessionEraseOutcome.VerifiedRemoved ->
        tr("transfer_session_remove_control.confirmed_this_transfer_is_gone_from_the",
            "Confirmed: this transfer is gone from the remote list. Its downloaded files weren't checked.")
    is SessionEraseOutcome.AlreadyAbsent ->
        tr("transfer_session_remove_control.this_transfer_is_already_absent_from_the",
            "This transfer is already absent from the remote client. No removal request was sent.")
    is SessionEraseOutcome.PendingRemoval ->
        tr("transfer_session_remove_control.rtorrent_still_reports_this_exact_infohash_in",
            "rTorrent still reports this exact infohash in its session after the removal request. Refresh and inspect before another " +
            "action.")
    is SessionEraseOutcome.Uncertain ->
        tr("transfer_session_remove_control.chunks_couldnt_confirm_removal_the_remote_client",
            "Chunks couldn't confirm removal. The remote client may have removed this transfer. Refresh its status before trying " +
            "again.")
}

/**
 * A single confirmed rTorrent session removal. Not a payload-file deletion.
 * Only the main server view can authorize this action; no blind repeat after
 * an uncertain response. The remote adapter separately guards name and path.
 */
@Composable
fun TransferSessionRemoveControl(
    remote: RTorrentRemote,
    transfer: RemoteTransfer,
    snapshotStale: Boolean,
    mainView: Boolean,
    onMutationStarted: () -> Boolean,
    onSettled: () -> Unit,
    performErase: suspend (String, String, String) -> SessionEraseOutcome = remote::eraseFromSession,
    performDataErase: (suspend (String, String, String) -> RemoteDeleteDataOutcome)? = null,
    recheck: suspend (String, String, String) -> SessionEraseRecheck = remote::recheckSessionErase,
    environmentLabel: String? = "rTorrent",
    snapshotRevision: Long = 0L,
    discoverDataDeletion: suspend () -> RemoteDeleteCapability = { remote.discoverDeleteDataCapability(force = true) }
) {
    val validHash = remember(remote, transfer.hash) { Regex("[0-9a-fA-F]{40}").matches(transfer.hash) }
    // Freshness or view changes revoke an open review, but never erase the
    // separate attempted/pending state used to prevent a blind retry.
    var confirming by rememberSaveable(remote, transfer.hash, transfer.name, transfer.directory,
        environmentLabel, snapshotStale, mainView) {
        mutableStateOf(false)
    }
    // rememberSaveable restores a disposed lazy row without comparing its old
    // inputs. Persist the actual reviewed identity as well, so a refreshed or
    // changed row cannot resurrect an earlier confirmation after scrolling.
    val accountScope = remote.addAccountScope()
    val currentReview = listOf(accountScope, transfer.hash, transfer.name, transfer.directory,
        environmentLabel.orEmpty(), snapshotRevision.toString())
        .joinToString("") { "${it.length}:$it" }
    var reviewedIdentity by rememberSaveable { mutableStateOf<String?>(null) }
    val reviewCurrent = confirming && reviewedIdentity == currentReview &&
        !snapshotStale && mainView && environmentLabel != null
    var attempted by rememberSaveable(remote, transfer.hash, transfer.name, transfer.directory) {
        mutableStateOf(false)
    }
    val currentAttemptIdentity = listOf(accountScope, transfer.hash, transfer.name, transfer.directory)
        .joinToString("") { "${it.length}:$it" }
    var attemptedIdentity by rememberSaveable { mutableStateOf<String?>(null) }
    val attemptedForThisTarget = attempted && attemptedIdentity == currentAttemptIdentity
    var pending by remember(remote, transfer.hash, transfer.name, transfer.directory) {
        mutableStateOf(false)
    }
    var checking by remember(remote, transfer.hash, transfer.name, transfer.directory) {
        mutableStateOf(false)
    }
    var stage by remember(remote, transfer.hash) { mutableStateOf(RemoteRemovalStage.TARGET) }
    var dataRemoval by rememberSaveable(remote, transfer.hash) { mutableStateOf(false) }
    var feedback by rememberSaveable(remote, transfer.hash, transfer.name, transfer.directory) {
        mutableStateOf<String?>(null)
    }
    var verified by rememberSaveable(remote, transfer.hash, transfer.name, transfer.directory) {
        mutableStateOf(false)
    }
    val scope = rememberCoroutineScope()
    var capability by remember(remote) { mutableStateOf<RemoteDeleteCapability?>(null) }
    var capabilityChecking by remember(remote) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(remote, reviewCurrent) {
        if (reviewCurrent) {
            capabilityChecking = true
            capability = null
            try { capability = withTimeout(15_000L) { discoverDataDeletion() } }
            catch (cancel: CancellationException) {
                if (cancel !is TimeoutCancellationException) throw cancel
            } finally { capabilityChecking = false }
        }
    }
    val confirmSensitive = rememberSensitiveActionGate(io.github.gamesbyian.chunks.privacy.LocalPrivacyScope.current
        ?: io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(accountScope))
    val canRequestDataDeletion = capability?.let {
        it.isFresh(accountScope) && it.actionable
    } == true

    if (!validHash) {
        Text(tr("transfer_session_remove_control.chunks_can_remove_only_torrents_with_a",
            "Chunks can remove only torrents with a supported v1 identity."),
            style = MaterialTheme.typography.bodySmall)
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!attemptedForThisTarget && !reviewCurrent) {
            val reviewReady = environmentLabel != null && mainView && !snapshotStale && !pending && !checking
            val openReview = { reviewedIdentity = currentReview; confirming = true }
            ActionTile(tr("transfer_session_remove_control.remove_from_rtorrent", "Remove from rTorrent…"), RemovalColours.Keep, ink = RemovalColours.Ink,
                onClick = openReview,
                enabled = reviewReady,
                modifier = Modifier.fillMaxWidth(),
                icon = R.drawable.chunks_glyph_remove, stacked = false)
            if (environmentLabel == null) {
                Text(tr("transfer_session_remove_control.the_remote_account_could_not_be_identified",
                    "The remote account could not be identified. Reconnect before removing a transfer."),
                    style = MaterialTheme.typography.bodySmall)
            } else if (!mainView) {
                Text(tr("transfer_session_remove_control.switch_to_the_main_client_view_before",
                    "Switch to the main client view before removing a transfer."),
                    style = MaterialTheme.typography.bodySmall)
            } else if (snapshotStale) {
                Text(tr("transfer_session_remove_control.refresh_this_stale_remote_snapshot_before_removing",
                    "Refresh this stale remote snapshot before removing a transfer."),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (reviewCurrent) {
            Card(colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer
            )) {
                Column(Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("transfer_session_remove_control.confirm_removal_from_rtorrent", "Confirm removal from rTorrent"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold)
                    Text(environmentLabel.orEmpty(), style = MaterialTheme.typography.bodySmall)
                    Text(transfer.name, style = MaterialTheme.typography.bodyMedium)
                    Text(tr("common.infohash_2", "Infohash: {hash}", transfer.hash), style = MaterialTheme.typography.bodySmall)
                    Text(tr("transfer_session_remove_control.current_directory", "Current directory: {directory}", transfer.directory),
                        style = MaterialTheme.typography.bodySmall)
                    Text(tr("transfer_session_remove_control.choose_what_to_remove_removing_the_transfer",
                        "Choose what to remove. Removing the transfer keeps downloaded files on the remote client. Custom client " +
                        "hooks could still have additional effects."),
                        style = MaterialTheme.typography.bodySmall)
                    Button(
                        onClick = { confirmSensitive(tr("common.delete_this_transfers_files", "Delete this transfer's files")) {
                            scope.launchMutation(
                                admit = {
                                    (canRequestDataDeletion && environmentLabel != null &&
                                    mainView && !snapshotStale && !pending && !checking && onMutationStarted()).also { admitted ->
                                        if (!admitted) {
                                            feedback = tr("transfer_session_remove_control.no_delete_data_command_was_sent_refresh",
                                                "No delete-data command was sent. Refresh the connected remote client and review this " +
                                                "transfer again.")
                                            confirming = false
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
                                attemptedIdentity = currentAttemptIdentity
                                dataRemoval = true
                                verified = false
                                pending = true
                                stage = RemoteRemovalStage.TARGET
                                try {
                                    val response = withTimeout(45_000L) {
                                        if (performDataErase != null) performDataErase(
                                            transfer.hash, transfer.name, transfer.directory)
                                        else remote.removeWithDataViaRuTorrent(
                                            transfer.hash, transfer.name, transfer.directory,
                                            onStage = { stage = it })
                                    }
                                    feedback = when (response) {
                                        is RemoteDeleteDataOutcome.QueuedForCleanup ->
                                            (if (response.sessionRemoved) tr("transfer_session_remove_control.verified_this_exact_rtorrent_session_is_absent",
                                                "Verified: this exact rTorrent session is absent. ") else tr("transfer_session_remove_control.session_removal_is_still_pending",
                                                "Session removal is still pending. ")) +
                                                tr("transfer_session_remove_control.the_remote_client_accepted_the_file_deletion",
                                                    "The remote client accepted the file-deletion request, but Chunks hasn't " +
                                                    "confirmed the files are gone.")
                                        is RemoteDeleteDataOutcome.Partial ->
                                            tr("transfer_session_remove_control.partial_result_the_exact_session_is_absent",
                                                "Partial result: the exact session is absent, but data cleanup was not acknowledged. " +
                                                "Inspect remote files; no request will be retried.")
                                        RemoteDeleteDataOutcome.Unsupported ->
                                            tr("transfer_session_remove_control.this_remote_client_doesnt_support_deleting_files",
                                                "This remote client doesn't support deleting files through Chunks. No deletion " +
                                                "request was sent.")
                                        is RemoteDeleteDataOutcome.Refused ->
                                            tr("transfer_session_remove_control.no_deletion_was_accepted",
                                                "No deletion was accepted. {explanation}",
                                                response.reason.explanation)
                                        is RemoteDeleteDataOutcome.Uncertain ->
                                            tr("transfer_session_remove_control.chunks_couldnt_confirm_whether_the_files_were",
                                                "Chunks couldn't confirm whether the files were deleted. Check the remote client's " +
                                                "transfer list and files. Chunks won't retry automatically.")
                                    }
                                } catch (_: TimeoutCancellationException) {
                                    feedback = tr("transfer_session_remove_control.removal_timed_out_during_no_request_will",
                                        "Removal timed out during: {stageLabel} No request will be retried. Check the current session " +
                                        "before another review; physical files were not verified.",
                                        stage.label)
                                } catch (cancel: CancellationException) {
                                    feedback = tr("transfer_session_remove_control.removal_was_interrupted_check_the_current_session",
                                        "Removal was interrupted. Check the current session and remote files; no request will be " +
                                        "retried.")
                                    throw cancel
                                } catch (_: Exception) {
                                    feedback = tr("transfer_session_remove_control.delete_data_outcome_could_not_be_verified",
                                        "Delete-data outcome could not be verified. The request may have reached the remote client. " +
                                        "No automatic retry.")
                                }
                            }
                        } },
                        enabled = canRequestDataDeletion && environmentLabel != null &&
                            !pending && !checking && mainView && !snapshotStale,
                        colors = RemovalColours.button(files = true),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text(if (capabilityChecking) tr("transfer_session_remove_control.checking_data_deletion_support",
                        "Checking data-deletion support…")
                        else if (canRequestDataDeletion) tr("common.remove_transfer_and_data", "Remove transfer and data")
                        else tr("common.remove_transfer_and_data_unavailable", "Remove transfer and data (unavailable)")) }
                    Text(if (canRequestDataDeletion)
                        tr("transfer_session_remove_control.requests_rutorrent_erasedata_to_delete_this_transfers",
                            "Requests ruTorrent erasedata to delete this transfer's exact payload files, including files present " +
                            "before Add. The remote client processes cleanup asynchronously; the operation is not complete until the " +
                            "actual files are gone. This choice cannot be undone.")
                        else capability?.reason ?: tr("transfer_session_remove_control.data_deletion_support_has_not_been_verified",
                            "Data-deletion support has not been verified. Session-only Remove remains available."),
                        style = MaterialTheme.typography.bodySmall)
                    if (!canRequestDataDeletion && !capabilityChecking) {
                        AccentCardOutlinedButton(
                            onClick = {
                                capability = null
                                capabilityChecking = true
                                scope.launch {
                                    try { capability = withTimeout(15_000L) { discoverDataDeletion() } }
                                    catch (cancel: CancellationException) {
                                        if (cancel !is TimeoutCancellationException) throw cancel
                                    } finally { capabilityChecking = false }
                                }
                            },
                            enabled = !pending && !checking,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text(tr("transfer_session_remove_control.recheck_data_deletion_support", "Recheck data-deletion support")) }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                scope.launchMutation(
                                    admit = {
                                        (environmentLabel != null && mainView && !snapshotStale && !pending && !checking &&
                                        onMutationStarted()).also { admitted ->
                                            if (!admitted) {
                                                // The gate refused BEFORE any remote command. Restore the
                                                // original actionable state rather than consuming an attempt.
                                                attempted = false
                                                verified = false
                                                pending = false
                                                confirming = false
                                                feedback = tr("transfer_session_remove_control.another_remote_action_is_still_running_refresh",
                                                    "Another remote action is still running. Refresh before trying again; no removal " +
                                                    "was sent.")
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
                                    attemptedIdentity = currentAttemptIdentity
                                    dataRemoval = false
                                    verified = false
                                    pending = true
                                    stage = RemoteRemovalStage.TARGET
                                    try {
                                        val response = withTimeout(45_000L) { performErase(
                                            transfer.hash, transfer.name, transfer.directory) }
                                        verified = response is SessionEraseOutcome.VerifiedRemoved ||
                                            response is SessionEraseOutcome.AlreadyAbsent
                                        feedback = sessionEraseFeedback(response)
                                    } catch (_: TimeoutCancellationException) {
                                        verified = false
                                        feedback = tr("transfer_session_remove_control.removal_timed_out_it_may_still_have",
                                            "Removal timed out. It may still have worked. Check the remote client's transfer list; " +
                                            "Chunks won't retry automatically.")
                                    } catch (cancel: CancellationException) {
                                        feedback = tr("transfer_session_remove_control.removal_was_interrupted_check_the_current_session_2",
                                            "Removal was interrupted. Check the current session; no automatic retry.")
                                        throw cancel
                                    } catch (refused: io.github.gamesbyian.chunks.rpc.ClientRefusedException) {
                                        verified = false
                                        feedback = refused.message
                                    } catch (_: Exception) {
                                        verified = false
                                        feedback = tr("transfer_session_remove_control.removal_could_not_be_verified_nothing_will",
                                            "Removal could not be verified. Nothing will be retried automatically. Check the exact " +
                                            "remote session before another attempt.")
                                    }
                                }
                            },
                            enabled = environmentLabel != null && !pending && mainView && !snapshotStale,
                            colors = RemovalColours.button(files = false),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        ) { Text(tr("common.remove_transfer_keep_data", "Remove transfer, keep data")) }
                        AccentCardOutlinedButton(
                            onClick = { confirming = false },
                            enabled = !pending,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text(tr("common.cancel", "Cancel")) }
                    }
                }
            }
        }
        if (attemptedForThisTarget) {
            Card(colors = CardDefaults.cardColors(
                containerColor = if (pending || verified) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.errorContainer
            )) {
                Column(Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("transfer_session_remove_control.removal_result", "Removal result"), fontWeight = FontWeight.Bold)
                    Text(if (pending) stage.label else
                        feedback ?: tr("transfer_session_remove_control.result_unavailable_inspect_the_remote_client",
                            "Result unavailable. Inspect the remote client."),
                        modifier = Modifier.testTag(ChunksSemantics.REMOTE_REMOVAL_STATUS).semantics {
                            liveRegion = LiveRegionMode.Polite
                            stateDescription = if (pending) tr("transfer_session_remove_control.removal_in_progress", "Removal in progress") else tr("transfer_session_remove_control.removal_result_available",
                                "Removal result available")
                        })
                    // A removed exact hash may later be re-added to the same
                    // account with the same name/path. Remembered UI state is
                    // never proof that the NEW session is still absent.
                    if (!pending) {
                        AccentCardOutlinedButton(
                            onClick = {
                                checking = true
                                scope.launch {
                                    try {
                                        when (recheck(transfer.hash, transfer.name, transfer.directory)) {
                                            SessionEraseRecheck.PresentMatching -> {
                                                // A re-added same-hash job must never inherit
                                                // an earlier success or attempted-operation lock.
                                                // Fresh name+path match only reopens REVIEW.
                                                verified = false
                                                attempted = false
                                                feedback = tr("transfer_session_remove_control.the_same_transfer_is_still_in_this",
                                                    "The same transfer is still in this remote client's session. You can review a new " +
                                                    "Remove attempt.")
                                            }
                                            SessionEraseRecheck.Absent -> {
                                                verified = !dataRemoval
                                                feedback = tr("transfer_session_remove_control.the_exact_transfer_is_now_absent_from",
                                                    "The exact transfer is now absent from rTorrent's session. No new Remove was " +
                                                    "sent; downloaded files were not inspected.{dataRemoval, select, yes { The " +
                                                    "earlier data-cleanup request still requires file-level verification in ruTorrent " +
                                                    "or remote storage.} other {}}",
                                                    dataRemoval)
                                            }
                                            SessionEraseRecheck.Changed ->
                                                feedback = tr("transfer_session_remove_control.that_hash_now_has_a_different_name",
                                                    "That hash now has a different name or directory. No retry is allowed from this " +
                                                    "old review. Refresh the transfer list.")
                                            SessionEraseRecheck.Unavailable ->
                                                feedback = tr("transfer_session_remove_control.could_not_verify_the_exact_remote_client",
                                                    "Could not verify the exact remote client identity. No retry is allowed until a " +
                                                    "new successful check.")
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        feedback = tr("transfer_session_remove_control.remote_client_check_failed_nothing_was_removed",
                                            "Remote client check failed. Nothing was removed or retried by this check.")
                                    } finally { checking = false }
                                }
                            },
                            enabled = !checking && !snapshotStale && mainView,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text(if (checking) tr("common.checking_remote_client", "Checking remote client…") else tr("transfer_session_remove_control.check_current_session_read_only",
                            "Check current session (read-only)")) }
                    }
                }
            }
        }
    }
}
