package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.RemoteMovedFileRecovery.RestoreResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

private class ReviewedRecoveryRoute(val rule: RemotePathRule, val signInCurrent: () -> Boolean) {
    fun current(store: RemotePathRuleStore, clientId: String): Boolean =
        signInCurrent() && rule in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
}

@Composable
internal fun RemoteMovedFileRecoveryPanel(remote: RTorrentRemote, transfer: RemoteTransfer, files: RemoteFilesOwner,
                                          current: Boolean, acquire: () -> Boolean, settle: () -> Unit,
                                          ownerCurrent: () -> Boolean, activity: (StripItem?) -> Unit) {
    val binding = remember(remote, transfer.hash, transfer.name, transfer.directory) { RTorrentRecoveryBinding(remote, transfer) }
    RecoveryReviewPanel(binding, transfer, files, current, acquire, settle, ownerCurrent, activity,
        accountMatches = { RemoteVerifiedUiIdentity.aliasScopeOf(it) == remote.addAccountScope() })
}

@Composable
internal fun RecoveryReviewPanel(binding: RemoteRecoveryBinding, transfer: RemoteTransfer, files: RemoteFilesOwner,
                                 current: Boolean, acquire: () -> Boolean, settle: () -> Unit,
                                 ownerCurrent: () -> Boolean, activity: (StripItem?) -> Unit,
                                 accountMatches: (io.github.gamesbyian.chunks.rpc.RemoteCredentials) -> Boolean,
                                 beginWrite: () -> Boolean = { true }, settleReceipt: (RestoreResult) -> Unit = {}) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val store = remember(app) { RemotePathRuleStore(app) }
    val privacy = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val policy = TransferPrivacyPolicyStore.revision
    val ticket = RemoteCredentialLock.capture()
    val owner by rememberUpdatedState(files.owner)
    val sameSession by rememberUpdatedState(ownerCurrent)
    var active by remember(binding, transfer.hash, privacy) { mutableStateOf<Job?>(null) }
    var applying by remember(binding, transfer.hash, privacy) { mutableStateOf(false) }
    var terminalPublished by remember(binding, transfer.hash, privacy) { mutableStateOf(false) }
    var message by remember(binding, transfer.hash, privacy) { mutableStateOf<String?>(null) }
    var plans by remember(binding, transfer.hash, transfer.directory, privacy) {
        mutableStateOf<List<RemoteMovedFileRecovery.Plan>>(emptyList())
    }
    var route by remember(binding, transfer.hash, transfer.directory, privacy) { mutableStateOf<ReviewedRecoveryRoute?>(null) }
    var extended by remember(binding, transfer.hash, privacy) { mutableStateOf(false) }
    val publish by rememberUpdatedState(activity)
    val writing by rememberUpdatedState(beginWrite)
    val receipt by rememberUpdatedState(settleReceipt)
    val inProgress = active != null
    val activityId = tr("remote_moved_file_recovery_panel.recovery", "recovery {hash}", transfer.hash)
    LaunchedEffect(inProgress, applying, message) {
        if (inProgress) publish(StripItem(activityId,
            if (applying) tr("remote_moved_file_recovery_panel.restoring", "Restoring {transferName}", transfer.name.take(48)) else tr("remote_moved_file_recovery_panel.finding_files_for",
                "Finding files for {transferName}",
                transfer.name.take(48)),
            running = true, details = listOfNotNull(message)))
        else if (!terminalPublished) publish(null)
    }
    DisposableEffect(binding, transfer.hash, privacy) { onDispose { if (!terminalPublished) publish(null) } }

    fun authorized() = RemoteCredentialLock.current(ticket) && privacy == TransferPrivacyRuntime.visibilityRevision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision && policy == TransferPrivacyPolicyStore.revision && sameSession()

    fun finish(result: RestoreResult) {
        receipt(result)
        if (!authorized()) return
        terminalPublished = true
        message = null
        publish(StripItem(activityId, if (result.complete) result.message else tr("remote_moved_file_recovery_panel.restore_needs_attention",
            "Restore needs attention"),
            running = false, problem = !result.complete, justNow = result.complete,
            details = if (result.complete) listOf(transfer.name) else listOf(transfer.name, result.message),
            dismiss = if (result.complete) null else ({ publish(null) })))
    }

    fun find() {
        if (!current || !authorized() || owner?.current() != true || active != null) return
        terminalPublished = false
        plans = emptyList()
        route = null
        message = tr("remote_moved_file_recovery_panel.checking_the_reported_location", "Checking the reported location…")
        val budget = if (extended) RemoteMovedFileRecovery.Budget.EXTENDED else RemoteMovedFileRecovery.Budget.STANDARD
        active = scope.launch {
            try {
                val found = withTimeoutOrNull(budget.timeMillis) {
                    withContext(Dispatchers.IO) {
                        fun unavailable(message: String): Pair<ReviewedRecoveryRoute?, RemoteMovedFileRecovery.Search> =
                            null to RemoteMovedFileRecovery.Search(emptyList(), message)
                        val login = savedLogin(app, files.clientId)
                            ?: return@withContext unavailable(tr("remote_moved_file_recovery_panel.the_saved_client_is_unavailable_reconnect_and",
                                "The saved client is unavailable. Reconnect and search again."))
                        if (!accountMatches(login))
                            return@withContext unavailable(tr("remote_moved_file_recovery_panel.the_saved_account_changed_reconnect_and_search",
                                "The saved account changed. Reconnect and search again."))
                        val host = java.net.URI(login.endpoint).host
                            ?: return@withContext unavailable(tr("remote_moved_file_recovery_panel.the_saved_client_address_could_not_be",
                                "The saved client address could not be checked."))
                        val saved = (store.read(files.clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                        val rule = saved.firstOrNull { entry ->
                            val place = SftpReadRoutes.place(entry.treeUri)
                            val provider = SeedboxFileAccess.sftp(login, entry.remoteRoot)
                            val sameProviderAccount = provider != null &&
                                provider.server.substringBefore(':').equals(place?.host, true) && provider.user == place?.user
                            place != null && (place.host.equals(host, true) && place.user == login.username || sameProviderAccount) &&
                                place.root == entry.remoteRoot && RemotePaths.contains(place.root, transfer.directory)
                        } ?: return@withContext unavailable(tr("remote_moved_file_recovery_panel.set_up_a_verified_sftp_download_folder",
                            "Set up a verified SFTP download folder in File access to search for moved files."))
                        if (!authorized()) return@withContext unavailable(tr("remote_moved_file_recovery_panel.the_recovery_authorization_ended",
                            "The recovery authorization ended."))
                        KeptServerSignIns.resume(app, rule.treeUri)
                        val access = SftpReadRoutes.recoveryAccess(rule.treeUri)
                            ?: return@withContext unavailable(tr("remote_moved_file_recovery_panel.sign_in_to_the_verified_sftp_folder",
                                "Sign in to the verified SFTP folder in File access, then search again."))
                        val review = ReviewedRecoveryRoute(rule, access.current)
                        access.tree.use { tree ->
                            val result = RemoteMovedFileRecovery(binding, transfer.hash, transfer.name, transfer.sizeBytes, rule.remoteRoot, tree, budget) {
                                authorized() && review.current(store, files.clientId)
                            }.search { step -> message = step }
                            review to result
                        }
                    }
                }
                if (authorized()) {
                    route = found?.first
                    plans = found?.second?.plans.orEmpty()
                    message = found?.second?.message ?: if (found == null)
                        tr("remote_moved_file_recovery_panel.the_search_timed_out_some_possible_matches",
                            "The search timed out. Some possible matches remain unchecked.")
                    else null
                }
            } catch (cancel: CancellationException) {
                message = tr("common.search_cancelled", "Search cancelled.")
                throw cancel
            } catch (_: Exception) {
                message = tr("remote_moved_file_recovery_panel.could_not_finish_the_bounded_search_check",
                    "Could not finish the bounded search. Check the connection and its authorized download folder.")
            } finally {
                active = null
            }
        }
    }

    fun restore(plan: RemoteMovedFileRecovery.Plan, start: Boolean) {
        val reviewedRoute = route ?: return
        if (!current || !authorized() || owner?.current() != true || active != null || plan !in plans || !acquire()) return
        plans = emptyList()
        applying = true
        val retryDetail = plan.copy?.let { tr("remote_moved_file_recovery_panel.check_for_any_copies_before_trying_again",
            " Check {stagingRoot} for any copies before trying again.",
            it.stagingRoot) }.orEmpty()
        message = tr("remote_moved_file_recovery_panel.rechecking_the_reviewed_folder", "Rechecking the reviewed folder…")
        val budget = if (extended) RemoteMovedFileRecovery.Budget.EXTENDED else RemoteMovedFileRecovery.Budget.STANDARD
        active = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    fun admitted() = authorized() && reviewedRoute.current(store, files.clientId)
                    if (!admitted()) return@withContext RestoreResult(tr("remote_moved_file_recovery_panel.the_reviewed_sftp_access_ended_sign_in",
                        "The reviewed SFTP access ended. Sign in and search again."))
                    val rule = reviewedRoute.rule
                    val access = SftpReadRoutes.recoveryAccess(rule.treeUri)
                        ?: return@withContext RestoreResult(tr("remote_moved_file_recovery_panel.sign_in_to_the_sftp_folder_and",
                            "Sign in to the SFTP folder and search again."))
                    access.tree.use { tree ->
                        RemoteMovedFileRecovery(binding, transfer.hash, transfer.name, transfer.sizeBytes, rule.remoteRoot, tree, budget) {
                            admitted() && access.current()
                        }.restore(plan, start, writing) { step -> message = step }
                    }
                }
                finish(result)
            } catch (cancel: CancellationException) {
                finish(RestoreResult(tr("remote_moved_file_recovery_panel.restore_interrupted_refresh_and_check_the_transfer",
                    "Restore interrupted. Refresh and check the transfer before retrying.{retryDetail}",
                    retryDetail)))
                throw cancel
            } catch (_: Exception) {
                finish(RestoreResult(tr("remote_moved_file_recovery_panel.restore_could_not_be_confirmed_refresh_and",
                    "Restore could not be confirmed. Refresh and check the transfer before retrying.{retryDetail}",
                    retryDetail)))
            } finally {
                applying = false
                active = null
                settle()
            }
        }
    }

    if (transfer.started || transfer.metadataPending == true) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(::find, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            enabled = current && active == null) { Text(tr("common.find_moved_or_renamed_files", "Find moved or renamed files…")) }
        if (active == null && plans.isEmpty()) {
            Text(if (extended) tr("remote_moved_file_recovery_panel.extended_search_can_read_up_to_32",
                "Extended search can read up to 32 GiB over SFTP for up to 30 minutes.")
                else tr("remote_moved_file_recovery_panel.search_can_read_up_to_8_gib",
                    "Search can read up to 8 GiB over SFTP for up to 3 minutes."), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { extended = !extended }, enabled = current) {
                Text(if (extended) tr("remote_moved_file_recovery_panel.use_standard_search", "Use standard search") else tr("remote_moved_file_recovery_panel.allow_a_longer_search",
                    "Allow a longer search"))
            }
        }
        if (active == null && !terminalPublished) message?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        }
        if (active != null && !applying) TextButton(onClick = { active?.cancel() }) { Text(tr("common.cancel_search", "Cancel search")) }
        if (active != null && applying && message?.startsWith(RecoveryVerificationWatch.PREFIX) == true) {
            TextButton(onClick = { active?.cancel() }) { Text(tr("remote_moved_file_recovery_panel.stop_waiting_for_verification",
                "Stop waiting for verification")) }
            Text(tr("remote_moved_file_recovery_panel.the_client_can_continue_checking_stop_waiting",
                "The client can continue checking. Stop waiting also ends this review’s permission to start the transfer."),
                style = MaterialTheme.typography.bodySmall)
        }
        if (plans.isNotEmpty()) Text(tr("remote_moved_file_recovery_panel.restore_points_at_the_verified_layout_and",
            "Restore points {engineName} at the verified layout and checks its files again.",
            binding.engineName))
        for (plan in plans) {
            Text(plan.folder, style = MaterialTheme.typography.titleSmall)
            Text(tr("remote_moved_file_recovery_panel.files_pieces_matched",
                "{files} files · {pieces} pieces matched",
                plan.files, plan.pieces), style = MaterialTheme.typography.bodySmall)
            if (plan.copyPaths.isNotEmpty()) {
                Text(tr("remote_moved_file_recovery_panel.this_creates_of_server_side_copies_under",
                    "This creates {copyBytes} of server-side copies under the folder shown above. Your original files keep their " +
                    "names. Any copies that remain after an interruption stay in this new folder.",
                    Units.bytes(plan.copyBytes)))
                for ((source, target) in plan.copyPaths) Text("$source → $target", style = MaterialTheme.typography.bodySmall)
            }
            if (plan.missingFiles.isNotEmpty())
                Text(tr("remote_moved_file_recovery_panel.the_transfer_will_stay_stopped_still_missing",
                    "The transfer will stay stopped. Still missing or unverified: {missingFiles}.",
                    plan.missingFiles.joinToString()))
            ResponsiveActionGroup(maxColumns = 2) { cell ->
                OutlinedButton({ restore(plan, false) }, modifier = cell, enabled = current) {
                    Text(if (plan.copyPaths.isEmpty()) tr("remote_moved_file_recovery_panel.restore_and_keep_stopped",
                        "Restore and keep stopped") else tr("remote_moved_file_recovery_panel.copy_and_restore_stopped",
                        "Copy and restore stopped"))
                }
                if (plan.missingFiles.isEmpty()) OutlinedButton({ restore(plan, true) }, modifier = cell, enabled = current) {
                    Text(if (plan.copyPaths.isEmpty()) tr("remote_moved_file_recovery_panel.restore_and_start", "Restore and start") else tr("remote_moved_file_recovery_panel.copy_restore_and_start",
                        "Copy, restore and start"))
                }
            }
        }
    }
}

/** Review each selected registration separately, through the same live rTorrent mutation lease. */
@Composable
internal fun SelectedRemoteRecovery(
    remote: RTorrentRemote, rows: List<RemoteTransfer>, selection: Set<io.github.gamesbyian.chunks.model.UnifiedTransferKey>,
    clientId: String, lease: CombinedServerLifecycle, fresh: Boolean, activity: StripItem?, publish: (StripItem?) -> Unit,
    ownerCurrent: () -> Boolean
) {
    val latestOwner by rememberUpdatedState(ownerCurrent)
    SelectedRecoveryReview(remote, rows, selection, fresh, activity) { row, eligible ->
        val owner = remember(remote, row.hash) { DetailCopyOwner(remote) { latestOwner() } }
        val files = remember(owner, clientId) { RemoteFilesOwner(clientId, "rTorrent", owner) }
        RemoteMovedFileRecoveryPanel(remote, row, files, eligible && ownerCurrent(), lease.begin, lease.settled,
            ownerCurrent, publish)
    }
}

/** The existing one-at-a-time review, independent of the native client and its mutation lease. */
@Composable
internal fun SelectedRecoveryReview(
    binding: Any, rows: List<RemoteTransfer>, selection: Set<io.github.gamesbyian.chunks.model.UnifiedTransferKey>,
    fresh: Boolean, activity: StripItem?, content: @Composable (RemoteTransfer, Boolean) -> Unit
) {
    var reviewed by remember(binding, selection) { mutableStateOf(emptyList<RemoteTransfer>()) }
    var index by remember(binding, selection) { mutableIntStateOf(0) }
    if (reviewed.isEmpty()) {
        if (rows.size > 1) OutlinedButton(onClick = { reviewed = rows; index = 0 }, enabled = fresh,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("remote_moved_file_recovery_panel.find_moved_files_for_selected_transfers", "Find moved files for selected transfers…"))
        }
        return
    }
    val row = reviewed[index]
    val stillListed = rows.any { it.hash == row.hash && it.directory == row.directory && it.name == row.name }
    val busy = activity?.running == true
    AlertDialog(
        onDismissRequest = { if (!busy) reviewed = emptyList() },
        title = { Text(tr("remote_moved_file_recovery_panel.review_recovery_of",
            "Review recovery · {index} of {reviewedCount}",
            index + 1, reviewed.size)) },
        text = {
            key(row.hash) {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(row.name, style = MaterialTheme.typography.titleSmall)
                    content(row, fresh && stillListed)
                }
            }
        },
        confirmButton = {
            if (index < reviewed.lastIndex) TextButton(onClick = { index++ }, enabled = !busy) { Text(tr("remote_moved_file_recovery_panel.next_transfer",
                "Next transfer")) }
        },
        dismissButton = { TextButton(onClick = { reviewed = emptyList() }, enabled = !busy) { Text(tr("common.close", "Close")) } }
    )
}
