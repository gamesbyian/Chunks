package io.github.gamesbyian.chunks

import androidx.compose.runtime.produceState
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.CompositionLocalProvider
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

internal const val RECOVERY_STRIP_CANCEL = "chunks.recovery.strip.cancel"

private class ReviewedRecoveryRoute(val rule: RemotePathRule, val signInCurrent: () -> Boolean) {
    fun current(store: RemotePathRuleStore, clientId: String): Boolean =
        signInCurrent() && rule in (store.read(clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
}

/** Call off the main thread. */
private fun clues(app: android.content.Context, files: RemoteFilesOwner, transfer: RemoteTransfer, rule: RemotePathRule) =
    RecoveryClues.of(app, runCatching { io.github.gamesbyian.chunks.model.UnifiedTransferKey.restore(
        io.github.gamesbyian.chunks.model.EnvironmentId(files.clientId), transfer.hash) }.getOrNull(), files.shownAs)
        .copy(dates = listOfNotNull(transfer.addedAtEpochMillis, transfer.finishedAtEpochMillis),
            earlier = RecoveryPlaceMemory(app).earlier(RecoveryPlaceMemory.remote(files.clientId, rule), rule.remoteRoot),
            moved = RecoveryPlaceMemory(app).moved(RecoveryPlaceMemory.remote(files.clientId, rule), rule.remoteRoot))

@Composable
internal fun RemoteMovedFileRecoveryPanel(remote: RTorrentRemote, transfer: RemoteTransfer, files: RemoteFilesOwner,
                                          current: Boolean, acquire: () -> Boolean, settle: () -> Unit,
                                          ownerCurrent: () -> Boolean, activity: (StripItem?) -> Unit) {
    val binding = remember(remote, transfer.hash, transfer.name, transfer.directory) { RTorrentRecoveryBinding(remote, transfer) }
    RecoveryReviewPanel(binding, transfer, files, current, acquire, settle, ownerCurrent, activity,
        accountMatches = { RemoteVerifiedUiIdentity.aliasScopeOf(it) == remote.addAccountScope() },
        setup = { connected -> FileAccessContent(files.clientId, current = true, recoveryDirectory = transfer.directory, ready = connected) })
}

/** Whether a search for files of [directory] may read [root] by this SFTP route: only this client's own server and account. */
internal fun recoveryRouteFits(account: io.github.gamesbyian.chunks.rpc.RemoteCredentials, root: String, route: String, directory: String): Boolean {
    val place = SftpReadRoutes.place(route) ?: return false
    val host = try { java.net.URI(account.endpoint).host } catch (_: java.net.URISyntaxException) { null }
    val provider = SeedboxFileAccess.sftp(account, root)
    val sameProviderAccount = provider != null &&
        provider.server.substringBefore(':').equals(place.host, true) && provider.user == place.user
    return (place.host.equals(host, true) && place.user == account.username || sameProviderAccount) &&
        place.root == root && RemotePaths.contains(place.root, directory)
}

/** The saved route that a search for files of [directory] reads by. */
internal fun recoveryRule(saved: List<RemotePathRule>, account: io.github.gamesbyian.chunks.rpc.RemoteCredentials, directory: String): RemotePathRule? =
    saved.firstOrNull { recoveryRouteFits(account, it.remoteRoot, it.treeUri, directory) }

/** What is known, without contacting anything, about whether a search can begin. */
private sealed interface SearchAccess {
    data object Checking : SearchAccess
    class Ready(val root: String) : SearchAccess
    /** SFTP is not set up for this folder, or is signed out. */
    data object Connect : SearchAccess
    class Unavailable(val why: String) : SearchAccess
}

@Composable
internal fun RecoveryReviewPanel(binding: RemoteRecoveryBinding, transfer: RemoteTransfer, files: RemoteFilesOwner,
                                 current: Boolean, acquire: () -> Boolean, settle: () -> Unit,
                                 ownerCurrent: () -> Boolean, activity: (StripItem?) -> Unit,
                                 accountMatches: (io.github.gamesbyian.chunks.rpc.RemoteCredentials) -> Boolean,
                                 beginWrite: () -> Boolean = { true }, settleReceipt: (RestoreResult) -> Unit = {},
                                 /**
                                  * The client's File access editor for this folder, shown inside the search's window where it is
                                  * needed. It reports each route it has just connected; only one this search can use continues it.
                                  */
                                 setup: @Composable (connected: (String) -> Unit) -> Unit = {},
                                 login: (android.content.Context) -> io.github.gamesbyian.chunks.rpc.RemoteCredentials? =
                                     { savedLogin(it, files.clientId) }) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val store = remember(app) { RemotePathRuleStore(app) }
    val privacy = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val policy = TransferPrivacyPolicyStore.revision
    val ticket = RemoteCredentialLock.capture()
    val listings = LocalRecoveryListings.current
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
    var asking by remember(binding, transfer.hash, privacy) { mutableStateOf(false) }
    var settingUp by remember(binding, transfer.hash, privacy) { mutableStateOf(false) }
    var deeperAvailable by remember(binding, transfer.hash, privacy) { mutableStateOf(false) }
    var access by remember(binding, transfer.hash, privacy) { mutableStateOf<SearchAccess>(SearchAccess.Checking) }
    var accessCheck by remember(binding, transfer.hash, privacy) { mutableIntStateOf(0) }
    var needsAccessReview by remember(binding, transfer.hash, transfer.directory, privacy) { mutableStateOf(false) }
    /** Names the one search that setting up access may continue. Used up by starting it, and by closing the window. */
    val request = remember(binding, transfer.hash, privacy) { java.util.concurrent.atomic.AtomicInteger() }
    val alive = remember(binding, transfer.hash, privacy) { mutableStateOf(true) }
    val publish by rememberUpdatedState(activity)
    val writing by rememberUpdatedState(beginWrite)
    val receipt by rememberUpdatedState(settleReceipt)
    val inProgress = active != null
    val activityId = tr("remote_moved_file_recovery_panel.recovery", "recovery {hash}", transfer.hash)
    /** Brings back this exact search: its progress, its review or how it ended. */
    fun reopen() { if (active == null) publish(null); asking = true }
    val opening = StripOpening({ alive.value }, tr("remote_moved_file_recovery_panel.open_search_for",
        "Open the search for {transferName}", transfer.name)) { reopen() }
    LaunchedEffect(inProgress, applying, message) {
        // This runs a frame late. A search that has ended since has already said how; don't cover that with its progress.
        if (terminalPublished) return@LaunchedEffect
        if (inProgress) publish(StripItem(activityId,
            if (applying) tr("remote_moved_file_recovery_panel.restoring", "Restoring {transferName}", transfer.name.take(48)) else tr("remote_moved_file_recovery_panel.finding_files_for",
                "Finding files for {transferName}",
                transfer.name.take(48)),
            running = true, details = listOfNotNull(message), open = opening,
            action = if (applying) null else StripAction(tr("common.cancel_search", "Cancel search"),
                tr("remote_moved_file_recovery_panel.cancel_the_search_for", "Cancel the search for {transferName}", transfer.name),
                tag = RECOVERY_STRIP_CANCEL) { active?.cancel() }))
        else publish(null)
    }
    DisposableEffect(binding, transfer.hash, privacy) { onDispose {
        alive.value = false
        // What was found goes with this review; why a search ended may still be read.
        if (!terminalPublished || plans.isNotEmpty()) publish(null)
    } }

    fun authorized() = RemoteCredentialLock.current(ticket) && privacy == TransferPrivacyRuntime.visibilityRevision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision && policy == TransferPrivacyPolicyStore.revision && sameSession()

    fun finish(result: RestoreResult) {
        receipt(result)
        if (!authorized()) return
        terminalPublished = true
        message = result.message
        publish(StripItem(activityId, if (result.complete) result.message else tr("remote_moved_file_recovery_panel.restore_needs_attention",
            "Restore needs attention"),
            running = false, problem = !result.complete, justNow = result.complete,
            details = if (result.complete) listOf(transfer.name) else listOf(transfer.name, result.message),
            open = opening.takeUnless { result.complete },
            dismiss = if (result.complete) null else ({ publish(null) })))
    }

    /** Every search ends in words that stay long enough to read, even one that could not begin. */
    fun conclude(text: String, problem: Boolean, named: Boolean = true, lasting: Boolean = problem) {
        terminalPublished = true
        publish(StripItem(activityId, text, running = false, problem = problem, justNow = !lasting,
            details = if (named) listOf(transfer.name) else emptyList(), open = opening,
            dismiss = if (lasting) ({ publish(null) }) else null))
    }

    /** Held as the active work before it can run, so its own ending is never overwritten by its start. */
    fun begin(work: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY, block = work)
        active = job
        job.start()
    }

    /** [visited]: the server has just been asked and answered. */
    fun find(visited: Boolean = false, thorough: Boolean = false) {
        if (active != null) return
        // A refused tap says why. Without authority the transfer is not named.
        val refusal = when {
            !authorized() || owner?.current() != true -> tr("remote_moved_file_recovery_panel.this_review_is_no_longer_current",
                "This review is no longer current. Open the transfer again, then search.")
            !current -> tr("remote_moved_file_recovery_panel.refresh_the_transfer_list_then_search",
                "Refresh the transfer list, then search again.")
            else -> null
        }
        if (refusal != null) {
            message = refusal
            terminalPublished = false
            conclude(refusal, problem = true, named = false)
            return
        }
        terminalPublished = false
        needsAccessReview = false
        deeperAvailable = false
        settingUp = false
        extended = thorough
        plans = emptyList()
        route = null
        message = tr("remote_moved_file_recovery_panel.checking_the_reported_location", "Checking the reported location…")
        val budget = if (thorough) RemoteMovedFileRecovery.Budget.EXTENDED else RemoteMovedFileRecovery.Budget.STANDARD
        var missingAccess = false
        var scanning = false
        begin {
            val job = coroutineContext[Job]
            try {
                val found = withTimeoutOrNull(budget.timeMillis) {
                    withContext(Dispatchers.IO) {
                        fun unavailable(message: String): Pair<ReviewedRecoveryRoute?, RemoteMovedFileRecovery.Search> =
                            null to RemoteMovedFileRecovery.Search(emptyList(), message)
                        val account = login(app)
                            ?: return@withContext unavailable(tr("remote_moved_file_recovery_panel.the_saved_client_is_unavailable_reconnect_and",
                                "The saved client is unavailable. Reconnect and search again."))
                        if (!accountMatches(account))
                            return@withContext unavailable(tr("remote_moved_file_recovery_panel.the_saved_account_changed_reconnect_and_search",
                                "The saved account changed. Reconnect and search again."))
                        val saved = (store.read(files.clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                        val rule = recoveryRule(saved, account, transfer.directory) ?: return@withContext unavailable(tr("remote_moved_file_recovery_panel.set_up_a_verified_sftp_download_folder",
                            "Set up a verified SFTP download folder in File access to search for moved files.")).also { missingAccess = true }
                        if (!authorized()) return@withContext unavailable(tr("remote_moved_file_recovery_panel.the_recovery_authorization_ended",
                            "The recovery authorization ended."))
                        KeptServerSignIns.resume(app, rule.treeUri)
                        val access = SftpReadRoutes.recoveryAccess(rule.treeUri)
                            ?: return@withContext unavailable(tr("remote_moved_file_recovery_panel.sign_in_to_the_verified_sftp_folder",
                                "Sign in to the verified SFTP folder in File access, then search again.")).also { missingAccess = true }
                        val review = ReviewedRecoveryRoute(rule, access.current)
                        // Ask the server now: a sign-in from earlier is not proof that it still answers.
                        if (!visited) SftpReadRoutes.visit(rule.treeUri, { job?.isActive != false && authorized() }) { seen ->
                            FileAccessStep.entries.getOrNull(seen.ordinal + 1)?.takeIf { it <= FileAccessStep.FOLDER }?.let { message = it.running() }
                        }?.let { refusal ->
                            access.tree.close()
                            if (refusal.signIn) KeptServerSignIns.refused(app, rule.treeUri)
                            return@withContext unavailable(refusal.why).also { missingAccess = true }
                        }
                        access.tree.use { tree ->
                            scanning = true
                            val result = RemoteMovedFileRecovery(binding, transfer.hash, transfer.name, transfer.sizeBytes, rule.remoteRoot, tree, budget,
                                clues(app, files, transfer, rule), listings?.view(listOf(files.clientId, rule, ticket, privacy, lifecycle, policy),
                                    transfer.hash, access.current)) {
                                // Cancel takes effect at the next check, also inside a read.
                                job?.isActive != false && authorized() && review.current(store, files.clientId)
                            }.search { step -> message = step }
                            review to result
                        }
                    }
                }
                if (authorized()) {
                    route = found?.first
                    plans = found?.second?.plans.orEmpty()
                    deeperAvailable = !thorough && plans.isEmpty() && (found?.second?.moreDataMayHelp ?: scanning)
                    message = found?.second?.message ?: if (found == null)
                        tr("remote_moved_file_recovery_panel.the_search_timed_out_some_possible_matches",
                            "The search timed out. Some possible matches remain unchecked.")
                    else null
                    accessCheck++
                    if (missingAccess) {
                        needsAccessReview = true
                        access = SearchAccess.Connect
                    }
                    if (plans.isNotEmpty()) conclude(tr("remote_moved_file_recovery_panel.found_files_open_to_review",
                        "Found files. Open to review them."), problem = false, lasting = true)
                    else conclude(message ?: tr("remote_moved_file_recovery_panel.no_matching_files_were_found",
                        "No matching files were found in the searched folder."), problem = true)
                }
            } catch (cancel: CancellationException) {
                message = tr("common.search_cancelled", "Search cancelled.")
                if (authorized()) conclude(message!!, problem = false)
                throw cancel
            } catch (_: Exception) {
                message = tr("remote_moved_file_recovery_panel.could_not_finish_the_bounded_search_check",
                    "Could not finish the bounded search. Check the connection and its authorized download folder.")
                if (authorized()) conclude(message!!, problem = true)
            } finally {
                active = null
            }
        }
    }

    /** The route just connected from this window. Any other route, such as one for streaming, starts nothing. */
    fun connected(tree: String) {
        if (!asking || !settingUp || active != null || access !is SearchAccess.Connect) return
        val asked = request.get()
        scope.launch {
            val usable = withContext(Dispatchers.IO) { login(app)?.takeIf(accountMatches)?.let { account ->
                val saved = (store.read(files.clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                recoveryRule(saved, account, transfer.directory)?.treeUri == tree && serverSignedIn(tree)
            } == true }
            // The window stays the permission to go on. Closing it, or a second report, ends that.
            if (usable && asking && settingUp && active == null && request.compareAndSet(asked, asked + 1)) {
                // The setup that reported this has done its part. Another report needs the setup to be asked for again.
                access = SearchAccess.Checking
                find(visited = true)
            }
        }
    }

    LaunchedEffect(asking, accessCheck, active == null, transfer.directory, needsAccessReview) {
        if (!asking || active != null || needsAccessReview) return@LaunchedEffect
        val found = withContext(Dispatchers.IO) {
            val account = login(app)
            if (account == null) SearchAccess.Unavailable(tr("remote_moved_file_recovery_panel.the_saved_client_is_unavailable_reconnect_and",
                "The saved client is unavailable. Reconnect and search again."))
            else if (!accountMatches(account)) SearchAccess.Unavailable(tr("remote_moved_file_recovery_panel.the_saved_account_changed_reconnect_and_search",
                "The saved account changed. Reconnect and search again."))
            else {
                val saved = (store.read(files.clientId) as? RemotePathRuleStore.Read.Rules)?.rules.orEmpty()
                val rule = recoveryRule(saved, account, transfer.directory)
                if (rule != null) KeptServerSignIns.resume(app, rule.treeUri)
                if (rule != null && serverSignedIn(rule.treeUri)) SearchAccess.Ready(rule.remoteRoot) else SearchAccess.Connect
            }
        }
        access = found
    }

    fun restore(plan: RemoteMovedFileRecovery.Plan, start: Boolean) {
        val reviewedRoute = route ?: return
        if (!current || !authorized() || owner?.current() != true || active != null || plan !in plans || !acquire()) return
        plans = emptyList()
        terminalPublished = false
        applying = true
        listings?.clear()
        val retryDetail = plan.copy?.let { tr("remote_moved_file_recovery_panel.check_for_any_copies_before_trying_again",
            " Check {stagingRoot} for any copies before trying again.",
            it.stagingRoot) }.orEmpty()
        message = tr("remote_moved_file_recovery_panel.rechecking_the_reviewed_folder", "Rechecking the reviewed folder…")
        val budget = if (extended) RemoteMovedFileRecovery.Budget.EXTENDED else RemoteMovedFileRecovery.Budget.STANDARD
        begin {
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
                        }.restore(plan, start, writing) { step -> message = step }.also {
                            if (it.complete && admitted()) RecoveryPlaceMemory(app)
                                .remember(RecoveryPlaceMemory.remote(files.clientId, rule), rule.remoteRoot, plan.foundIn, plan.movedAlong)
                        }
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
        OutlinedButton({ asking = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(when {
                active != null -> tr("remote_moved_file_recovery_panel.show_progress", "Show progress…")
                plans.isNotEmpty() -> tr("remote_moved_file_recovery_panel.review_found_files", "Review found files…")
                else -> tr("common.find_moved_or_renamed_files", "Find moved or renamed files…")
            })
        }
        if (!asking && active == null) message?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (asking) RecoveryWindow(transfer, files, engine = binding.engineName, active != null, applying, message, plans, access,
        settingUp, deeperAvailable, current,
        close = { asking = false; settingUp = false; request.incrementAndGet() },
        startSetup = { settingUp = true }, search = { find(thorough = it) },
        again = { plans = emptyList(); message = null },
        cancel = { active?.cancel() }, restore = ::restore, setup = { setup(::connected) })
}

/** One window for one transfer's search: what it may read, what is still needed for that, how far it is and what it found. */
@Composable
private fun RecoveryWindow(
    transfer: RemoteTransfer, files: RemoteFilesOwner, engine: String, working: Boolean, applying: Boolean, message: String?,
    plans: List<RemoteMovedFileRecovery.Plan>, access: SearchAccess, settingUp: Boolean, deeperAvailable: Boolean,
    current: Boolean, close: () -> Unit, startSetup: () -> Unit, search: (thorough: Boolean) -> Unit,
    again: () -> Unit, cancel: () -> Unit,
    restore: (RemoteMovedFileRecovery.Plan, Boolean) -> Unit, setup: @Composable () -> Unit
) {
    val verifying = applying && message?.startsWith(RecoveryVerificationWatch.PREFIX) == true
    val reviewing = !working && plans.isNotEmpty()
    val setupFooter = remember { RecoverySetupFooter() }
    ChunksModal(tr("remote_moved_file_recovery_panel.find_missing_files", "Find missing files"), close, tall = false, footer = {
        val closing = tr("common.close", "Close")
        when {
            working && !applying -> ModalActions(closing, close, tr("common.cancel_search", "Cancel search"), true, cancel)
            reviewing -> ModalActions(closing, close, tr("remote_moved_file_recovery_panel.search_again", "Search again"), true, again)
            !working && access is SearchAccess.Ready -> ModalActions(tr("common.cancel", "Cancel"), close,
                if (deeperAvailable) tr("remote_moved_file_recovery_panel.search_more_thoroughly", "Search more thoroughly")
                else tr("remote_moved_file_recovery_panel.search", "Search"), true) { search(deeperAvailable) }
            !working && access is SearchAccess.Connect && !settingUp -> ModalActions(tr("common.cancel", "Cancel"), close,
                tr("remote_moved_file_recovery_panel.set_up_and_search", "Set up and search"), current, startSetup)
            !working && access is SearchAccess.Connect -> {
                val action = setupFooter.action
                if (action == null) OutlinedButton(close, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("common.cancel", "Cancel"))
                } else {
                    androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(close, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                        androidx.compose.material3.Button(action.run, enabled = action.enabled,
                            modifier = action.testModifier.then(Modifier.weight(1.6f).heightIn(min = 48.dp))) {
                            Text(action.label)
                        }
                    }
                }
            }
            else -> OutlinedButton(close, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(closing) }
        }
    }) { place ->
        Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("remote_moved_file_recovery_panel.on", "{transferName} on {clientLabel}", transfer.name, shortClientName(files.label)))
            if (working) {
                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth(), color = ChunksColors.Cyan, trackColor = ChunksColors.Muted)
                Text(message.orEmpty(), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (!applying) Text(tr("remote_moved_file_recovery_panel.goes_on_while_open",
                    "You can close this window. The search goes on while this transfer’s Details stay open."),
                    style = MaterialTheme.typography.bodySmall)
                if (verifying) {
                    TextButton(onClick = cancel) { Text(tr("remote_moved_file_recovery_panel.stop_waiting_for_verification",
                        "Stop waiting for verification")) }
                    Text(tr("remote_moved_file_recovery_panel.the_client_can_continue_checking_stop_waiting",
                        "The client can continue checking. Stop waiting also ends this review’s permission to start the transfer."),
                        style = MaterialTheme.typography.bodySmall)
                }
                return@Column
            }
            message?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            if (reviewing) {
                RecoveryPlans(plans, engine, current, restore)
                return@Column
            }
            when (access) {
                SearchAccess.Checking -> Text(tr("remote_moved_file_recovery_panel.checking_search_access", "Checking search access…"),
                    style = MaterialTheme.typography.bodySmall)
                is SearchAccess.Unavailable -> Text(access.why)
                is SearchAccess.Ready -> {
                    Text(tr("remote_moved_file_recovery_panel.ready_to_search", "Ready to search your downloads folder."))
                    var details by remember(access.root) { mutableStateOf(false) }
                    DisclosureHeading(tr("remote_moved_file_recovery_panel.search_folder", "Search folder"), details) { details = !details }
                    if (details) Text(access.root, style = MaterialTheme.typography.bodySmall)
                }
                SearchAccess.Connect -> if (!settingUp) Text(tr("remote_moved_file_recovery_panel.permission_to_search",
                    "Chunks needs permission to look through your downloads folder. The search only reads files."))
            }
            if (access is SearchAccess.Ready || access is SearchAccess.Connect && !settingUp) {
                Text(if (deeperAvailable && access is SearchAccess.Ready)
                    tr("remote_moved_file_recovery_panel.thorough_cost", "A longer search can read about 34 GB of file data and take up to 30 minutes.")
                else tr("remote_moved_file_recovery_panel.standard_cost", "The search can read about 9 GB of file data and take up to 3 minutes."),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (access is SearchAccess.Connect && settingUp) CompositionLocalProvider(LocalRecoverySetupFooter provides setupFooter) {
                setup()
            }
        }
    }
}

/** What was found. Nothing changes until one of these is chosen. */
@Composable
private fun RecoveryPlans(plans: List<RemoteMovedFileRecovery.Plan>, engine: String, current: Boolean,
                          restore: (RemoteMovedFileRecovery.Plan, Boolean) -> Unit) {
    Text(tr("remote_moved_file_recovery_panel.restore_points_at_the_verified_layout_and",
        "Restore points {engineName} at the verified layout and checks its files again.",
        engine))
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
    // Gone with this dialog. Each transfer is still searched, reviewed and restored by itself.
    val listings = remember(binding, reviewed) { RecoveryListings() }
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
                    CompositionLocalProvider(LocalRecoveryListings provides listings) { content(row, fresh && stillListed) }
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
