package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation
import io.github.gamesbyian.chunks.rpc.RemoteHashRecheckOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RpcHttpStatusException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import io.github.gamesbyian.chunks.l10n.tr

/** The existing exact-target scheduling command, shared by All and server Details.
 * A scheduling ACK or an idle sample never certifies data. Recovery only reads;
 * it cannot silently schedule another check or issue Start/Stop. */
@Composable
internal fun RemoteHashRecheckControl(
    remote: RTorrentRemote,
    transfer: RemoteTransfer,
    aliasScope: String,
    snapshotStale: Boolean,
    mainView: Boolean,
    onMutationStarted: () -> Boolean,
    onSettled: () -> Unit,
    request: suspend (String, String, String) -> RemoteHashRecheckOutcome = remote::requestHashRecheck,
    observe: suspend (String, String, String) -> RemoteHashRecheckObservation = remote::observeHashRecheck
) {
    val eligible = canonicalRemoteFilesEligible(remote, transfer, aliasScope, snapshotStale, mainView) &&
        transfer.name.isNotBlank() && transfer.name.length <= 2048 &&
        transfer.directory.startsWith('/') && transfer.directory.length <= 4096
    // Save only a digest of account/hash/name/Place, never private review text.
    val identity = remember(remote, aliasScope, transfer.hash, transfer.name, transfer.directory) {
        val exact = listOf(remote.addAccountScope(), aliasScope, transfer.hash.uppercase(),
            transfer.name, transfer.directory).joinToString("") { "${it.length}:$it" }
        MessageDigest.getInstance("SHA-256").digest(exact.toByteArray()).toHexString()
    }
    val latestIdentity = rememberUpdatedState(identity)
    var attemptedIdentity by rememberSaveable { mutableStateOf<String?>(null) }
    // Result prose is fixed and contains no server-returned strings.
    var feedback by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingIdentity by remember { mutableStateOf<String?>(null) }
    var readingIdentity by remember { mutableStateOf<String?>(null) }
    var idleIdentity by remember { mutableStateOf<String?>(null) }
    var refusal by remember(identity) { mutableStateOf<String?>(null) }
    var nextGeneration by remember { mutableLongStateOf(0L) }
    var attemptGeneration by remember { mutableLongStateOf(0L) }
    var pendingGeneration by remember { mutableLongStateOf(0L) }
    var readingGeneration by remember { mutableLongStateOf(0L) }
    val pending = pendingIdentity == identity
    val reading = readingIdentity == identity
    val attempted = attemptedIdentity == identity
    val scope = rememberCoroutineScope()
    fun ownsResult(ticket: String, generation: Long) = latestIdentity.value == ticket &&
        attemptedIdentity == ticket && attemptGeneration == generation
    fun ownsRead(ticket: String, generation: Long, readGeneration: Long) =
        ownsResult(ticket, generation) && readingIdentity == ticket && readingGeneration == readGeneration

    val onDashboard = LocalDetailsNav.current != null
    DetailsColumn(spacing = 8.dp) {
        if (!attempted) {
            val recheck: () -> Unit = {
                scope.launchMutation(
                    admit = {
                        if (!eligible || pendingIdentity == identity || readingIdentity == identity || attemptedIdentity == identity)
                            false
                        else onMutationStarted().also {
                            if (!it) refusal = tr("remote_hash_recheck_control.recheck_was_not_submitted_refresh_this_remote",
                                "Recheck was not submitted. Refresh this remote client and wait for its current operation to finish.")
                        }
                    },
                    settle = onSettled
                ) {
                    val ticket = identity
                    val generation = ++nextGeneration
                    attemptGeneration = generation
                    pendingGeneration = generation
                    attemptedIdentity = ticket
                    idleIdentity = null
                    refusal = null
                    // Pending is deliberately not persisted as a current
                    // result. After process restoration only the attempt
                    // latch survives until a new read establishes status.
                    feedback = null
                    pendingIdentity = ticket
                    try {
                        val result = withTimeout(30_000) {
                            request(transfer.hash, transfer.name, transfer.directory)
                        }
                        if (ownsResult(ticket, generation)) feedback = when (result) {
                            is RemoteHashRecheckOutcome.AlreadyChecking ->
                                tr("remote_hash_recheck_control.the_remote_client_reported_this_exact_transfer",
                                    "The remote client reported this exact transfer already checking. No new Recheck was scheduled.")
                            is RemoteHashRecheckOutcome.AlreadyQueued ->
                                tr("remote_hash_recheck_control.the_remote_client_reported_a_pending_hash",
                                    "The remote client reported a pending hash check for this exact transfer. No new Recheck was " +
                                    "scheduled.")
                            is RemoteHashRecheckOutcome.HashingObserved ->
                                tr("remote_hash_recheck_control.hash_checking_observed_for_this_exact_transfer",
                                    "Hash checking observed for this exact transfer. Completion and file integrity are not yet " +
                                    "verified.")
                            is RemoteHashRecheckOutcome.SubmittedUnobserved ->
                                tr("remote_hash_recheck_control.recheck_acknowledged_checking_was_not_observed_it",
                                    "Recheck acknowledged; checking was not observed. It may be queued or already finished. File " +
                                    "integrity is not verified.")
                            is RemoteHashRecheckOutcome.Uncertain ->
                                tr("remote_hash_recheck_control.recheck_outcome_uncertain_the_remote_client_may",
                                    "Recheck outcome uncertain. The remote client may have scheduled it. Check status; no request " +
                                    "will be repeated.")
                        }
                    } catch (cancel: CancellationException) {
                        if (ownsResult(ticket, generation))
                            feedback = tr("remote_hash_recheck_control.recheck_was_interrupted_or_timed_out_check",
                                "Recheck was interrupted or timed out. Check status; no request will be repeated.")
                        throw cancel
                    } catch (failure: Exception) {
                        if (ownsResult(ticket, generation)) feedback =
                            if (failure is RpcHttpStatusException && failure.status in setOf(401, 403, 407))
                                tr("remote_hash_recheck_control.this_account_refused_recheck_preflight_access_reconnect",
                                    "This account refused Recheck preflight access. Reconnect and review its permissions. No Recheck " +
                                    "command was sent.")
                            else tr("remote_hash_recheck_control.this_exact_transfers_preflight_could_not_be",
                                "This exact transfer's preflight could not be verified. Refresh its name and location. No Recheck " +
                                "command was sent.")
                    } finally {
                        if (pendingIdentity == ticket && pendingGeneration == generation) pendingIdentity = null
                    }
                }
            }
            DashboardAction(DetailsAction.RECHECK, Modifier.fillMaxWidth()) { cell ->
                if (onDashboard) ActionTile(tr("common.recheck", "Recheck"), ChunksColors.Yellow, onClick = recheck, enabled = eligible && !pending && !reading,
                    modifier = cell.testTag(ChunksSemantics.DETAILS_REMOTE_RECHECK), icon = R.drawable.chunks_glyph_refresh, compact = true)
                else OutlinedButton(onClick = recheck, enabled = eligible && !pending && !reading,
                    modifier = cell.heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_REMOTE_RECHECK)) { Text(tr("common.recheck_files",
                        "Recheck files")) }
            }
            if (onDashboard) { if (eligible) Text(tr("remote_hash_recheck_control.recheck_reads_every_file_rtorrent_may_pause",
                "Recheck reads every file. rTorrent may pause this transfer while it checks."),
                style = MaterialTheme.typography.bodySmall) }
            else Text(tr("remote_hash_recheck_control.ask_this_remote_client_to_hash_the",
                "Ask this remote client to hash the transfer's existing files. rTorrent may pause activity while checking; this does " +
                "not repair storage access."),
                style = MaterialTheme.typography.bodySmall)
            refusal?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (!eligible && !(onDashboard && snapshotStale)) Text(when {
                snapshotStale -> tr("remote_hash_recheck_control.refresh_this_stale_transfer_before_recheck",
                    "Refresh this stale transfer before Recheck.")
                !mainView || aliasScope != remote.addAccountScope() ->
                    tr("remote_hash_recheck_control.recheck_requires_the_exact_authenticated_account_and",
                        "Recheck requires the exact authenticated account and its main client view.")
                !transfer.hash.matches(Regex("[0-9a-fA-F]{40}")) ->
                    tr("remote_hash_recheck_control.recheck_is_available_only_for_an_exact",
                        "Recheck is available only for an exact v1 torrent identity.")
                !transfer.directory.startsWith('/') ->
                    tr("remote_hash_recheck_control.the_remote_client_has_not_exposed_an",
                        "The remote client has not exposed an absolute location for this transfer. Inspect its folder in ruTorrent " +
                        "before Recheck.")
                else -> tr("remote_hash_recheck_control.this_transfer_has_no_usable_exact_name",
                    "This transfer has no usable exact name or location for Recheck.")
            }, style = MaterialTheme.typography.bodySmall)
        } else {
            Text(if (pending) tr("remote_hash_recheck_control.recheck_request_in_progress", "Recheck request in progress.") else feedback ?:
                tr("remote_hash_recheck_control.an_earlier_recheck_may_have_reached_the",
                    "An earlier Recheck may have reached the remote client. Inspect its current status."),
                modifier = Modifier.testTag(ChunksSemantics.REMOTE_RECHECK_STATUS).semantics {
                    liveRegion = LiveRegionMode.Polite
                })
            OutlinedButton(
                onClick = {
                    if (eligible && pendingIdentity != identity && readingIdentity != identity &&
                        attemptedIdentity == identity) {
                        val ticket = identity
                        val generation = attemptGeneration
                        val readGeneration = ++nextGeneration
                        readingGeneration = readGeneration
                        idleIdentity = null
                        readingIdentity = ticket
                        scope.launch {
                            try {
                                val result = withTimeout(15_000) {
                                    observe(transfer.hash, transfer.name, transfer.directory)
                                }
                                if (ownsRead(ticket, generation, readGeneration)) {
                                    idleIdentity = ticket.takeIf { result == RemoteHashRecheckObservation.NotChecking }
                                    feedback = when (result) {
                                        RemoteHashRecheckObservation.Checking ->
                                            tr("remote_hash_recheck_control.last_read_this_exact_transfer_was_hash",
                                                "Last read: this exact transfer was hash checking. File integrity is not yet " +
                                                "verified.")
                                        RemoteHashRecheckObservation.Queued ->
                                            tr("remote_hash_recheck_control.last_read_rtorrent_reported_a_pending_hash",
                                                "Last read: rTorrent reported a pending hash check. Active checking was not observed.")
                                        RemoteHashRecheckObservation.NotChecking ->
                                            tr("remote_hash_recheck_control.last_read_this_exact_transfer_was_neither",
                                                "Last read: this exact transfer was neither checking nor queued. This does not prove " +
                                                "the request completed or that files are intact.")
                                        RemoteHashRecheckObservation.Changed ->
                                            tr("remote_hash_recheck_control.the_transfer_identity_or_location_changed_reopen",
                                                "The transfer identity or location changed. Reopen its current Details before another " +
                                                "action.")
                                        RemoteHashRecheckObservation.Unavailable ->
                                            tr("remote_hash_recheck_control.the_exact_transfer_status_could_not_be",
                                                "The exact transfer status could not be read. Reconnect and refresh; no Recheck was " +
                                                "repeated.")
                                        RemoteHashRecheckObservation.AuthenticationRequired ->
                                            tr("remote_hash_recheck_control.this_exact_account_requires_authentication_reconnect_bef",
                                                "This exact account requires authentication. Reconnect before checking status; no " +
                                                "Recheck was repeated.")
                                    }
                                }
                            } catch (_: TimeoutCancellationException) {
                                if (ownsRead(ticket, generation, readGeneration))
                                    feedback = tr("remote_hash_recheck_control.the_status_read_timed_out_the_earlier",
                                        "The status read timed out. The earlier result is not a current observation. No Recheck was " +
                                        "repeated.")
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                if (ownsRead(ticket, generation, readGeneration))
                                    feedback = tr("remote_hash_recheck_control.the_exact_transfer_status_could_not_be_2",
                                        "The exact transfer status could not be read. No Recheck was repeated.")
                            } finally {
                                if (readingIdentity == ticket && readingGeneration == readGeneration) readingIdentity = null
                            }
                        }
                    }
                },
                enabled = eligible && !pending && !reading,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (reading) tr("remote_hash_recheck_control.reading_recheck_status", "Reading Recheck status…") else tr("remote_hash_recheck_control.check_recheck_status_read_only",
                "Check Recheck status (read-only)")) }
            if (idleIdentity == identity) {
                OutlinedButton(
                    onClick = {
                        if (eligible && pendingIdentity != identity && readingIdentity != identity &&
                            idleIdentity == identity && ownsResult(identity, attemptGeneration)) {
                            // A new explicit request still runs the RPC's fresh
                            // exact-identity and nonqueued preflight. Never resubmit here.
                            attemptedIdentity = null
                            feedback = null
                            idleIdentity = null
                        }
                    },
                    enabled = eligible && !pending && !reading,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(tr("remote_hash_recheck_control.review_a_new_recheck", "Review a new Recheck")) }
            }
        }
    }
}
