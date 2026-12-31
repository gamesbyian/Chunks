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

/**
 * Postconditions are exact-session hash reads, not membership of the named
 * `main` view. A torrent can remain in rTorrent's session while hidden from
 * `main`, so never misdescribe a hidden-view result as session removal.
 */
internal fun sessionEraseFeedback(response: SessionEraseOutcome): String = when (response) {
    is SessionEraseOutcome.VerifiedRemoved ->
        "Confirmed: this transfer is gone from the remote list. Its downloaded files weren't checked."
    is SessionEraseOutcome.AlreadyAbsent ->
        "This transfer is already absent from the remote client. No removal request was sent."
    is SessionEraseOutcome.PendingRemoval ->
        "rTorrent still reports this exact infohash in its session after the removal request. Refresh and inspect before another action."
    is SessionEraseOutcome.Uncertain ->
        "Chunks couldn't confirm removal. The remote client may have removed this transfer. Refresh its status before trying again."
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
        Text("Chunks can remove only torrents with a supported v1 identity.",
            style = MaterialTheme.typography.bodySmall)
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!attemptedForThisTarget && !reviewCurrent) {
            val reviewReady = environmentLabel != null && mainView && !snapshotStale && !pending && !checking
            val openReview = { reviewedIdentity = currentReview; confirming = true }
            ActionTile("Remove from rTorrent…", RemovalColours.Keep, ink = RemovalColours.Ink,
                onClick = openReview,
                enabled = reviewReady,
                modifier = Modifier.fillMaxWidth(),
                icon = R.drawable.chunks_glyph_remove, stacked = false)
            if (environmentLabel == null) {
                Text("The remote account could not be identified. Reconnect before removing a transfer.",
                    style = MaterialTheme.typography.bodySmall)
            } else if (!mainView) {
                Text("Switch to the main client view before removing a transfer.",
                    style = MaterialTheme.typography.bodySmall)
            } else if (snapshotStale) {
                Text("Refresh this stale remote snapshot before removing a transfer.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (reviewCurrent) {
            Card(colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer
            )) {
                Column(Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Confirm removal from rTorrent",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold)
                    Text(environmentLabel.orEmpty(), style = MaterialTheme.typography.bodySmall)
                    Text(transfer.name, style = MaterialTheme.typography.bodyMedium)
                    Text("Infohash: " + transfer.hash, style = MaterialTheme.typography.bodySmall)
                    Text("Current directory: " + transfer.directory,
                        style = MaterialTheme.typography.bodySmall)
                    Text("Choose what to remove. Removing the transfer keeps downloaded files on the remote client. Custom client hooks could still have additional effects.",
                        style = MaterialTheme.typography.bodySmall)
                    Button(
                        onClick = { confirmSensitive("Delete this transfer's files") {
                            scope.launchMutation(
                                admit = {
                                    (canRequestDataDeletion && environmentLabel != null &&
                                    mainView && !snapshotStale && !pending && !checking && onMutationStarted()).also { admitted ->
                                        if (!admitted) {
                                            feedback = "No delete-data command was sent. Refresh the connected remote client and review this transfer again."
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
                                            (if (response.sessionRemoved) "Verified: this exact rTorrent session is absent. " else "Session removal is still pending. ") +
                                                "The remote client accepted the file-deletion request, but Chunks hasn't confirmed the files are gone."
                                        is RemoteDeleteDataOutcome.Partial ->
                                            "Partial result: the exact session is absent, but data cleanup was not acknowledged. Inspect remote files; no request will be retried."
                                        RemoteDeleteDataOutcome.Unsupported ->
                                            "This remote client doesn't support deleting files through Chunks. No deletion request was sent."
                                        is RemoteDeleteDataOutcome.Refused ->
                                            "No deletion was accepted. " + response.reason.explanation
                                        is RemoteDeleteDataOutcome.Uncertain ->
                                            "Chunks couldn't confirm whether the files were deleted. Check the remote client's transfer list and files. Chunks won't retry automatically."
                                    }
                                } catch (_: TimeoutCancellationException) {
                                    feedback = "Removal timed out during: " + stage.label +
                                        " No request will be retried. Check the current session before another review; physical files were not verified."
                                } catch (cancel: CancellationException) {
                                    feedback = "Removal was interrupted. Check the current session and remote files; no request will be retried."
                                    throw cancel
                                } catch (_: Exception) {
                                    feedback = "Delete-data outcome could not be verified. The request may have reached the remote client. No automatic retry."
                                }
                            }
                        } },
                        enabled = canRequestDataDeletion && environmentLabel != null &&
                            !pending && !checking && mainView && !snapshotStale,
                        colors = RemovalColours.button(files = true),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text(if (capabilityChecking) "Checking data-deletion support…"
                        else if (canRequestDataDeletion) "Remove transfer and data"
                        else "Remove transfer and data (unavailable)") }
                    Text(if (canRequestDataDeletion)
                        "Requests ruTorrent erasedata to delete this transfer's exact payload files, including files present before Add. The remote client processes cleanup asynchronously; the operation is not complete until the actual files are gone. This choice cannot be undone."
                        else capability?.reason ?: "Data-deletion support has not been verified. Session-only Remove remains available.",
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
                        ) { Text("Recheck data-deletion support") }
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
                                                feedback = "Another remote action is still running. Refresh before trying again; no removal was sent."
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
                                        feedback = "Removal timed out. It may still have worked. Check the remote client's transfer list; Chunks won't retry automatically."
                                    } catch (cancel: CancellationException) {
                                        feedback = "Removal was interrupted. Check the current session; no automatic retry."
                                        throw cancel
                                    } catch (_: Exception) {
                                        verified = false
                                        feedback = "Removal could not be verified. Nothing will be retried automatically. Check the exact remote session before another attempt."
                                    }
                                }
                            },
                            enabled = environmentLabel != null && !pending && mainView && !snapshotStale,
                            colors = RemovalColours.button(files = false),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        ) { Text("Remove transfer, keep data") }
                        AccentCardOutlinedButton(
                            onClick = { confirming = false },
                            enabled = !pending,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text("Cancel") }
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
                    Text("Removal result", fontWeight = FontWeight.Bold)
                    Text(if (pending) stage.label else
                        feedback ?: "Result unavailable. Inspect the remote client.",
                        modifier = Modifier.testTag(ChunksSemantics.REMOTE_REMOVAL_STATUS).semantics {
                            liveRegion = LiveRegionMode.Polite
                            stateDescription = if (pending) "Removal in progress" else "Removal result available"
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
                                                feedback = "The same transfer is still in this remote client's session. You can review a new Remove attempt."
                                            }
                                            SessionEraseRecheck.Absent -> {
                                                verified = !dataRemoval
                                                feedback = "The exact transfer is now absent from rTorrent's session. No new Remove was sent; downloaded files were not inspected." +
                                                    if (dataRemoval) " The earlier data-cleanup request still requires file-level verification in ruTorrent or remote storage." else ""
                                            }
                                            SessionEraseRecheck.Changed ->
                                                feedback = "That hash now has a different name or directory. No retry is allowed from this old review. Refresh the transfer list."
                                            SessionEraseRecheck.Unavailable ->
                                                feedback = "Could not verify the exact remote client identity. No retry is allowed until a new successful check."
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        feedback = "Remote client check failed. Nothing was removed or retried by this check."
                                    } finally { checking = false }
                                }
                            },
                            enabled = !checking && !snapshotStale && mainView,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text(if (checking) "Checking remote client…" else "Check current session (read-only)") }
                    }
                }
            }
        }
    }
}
