package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun DeliveryFolderPanel(offered: List<LocalWebDavDelivery.Source>, destination: WebDavDelivery.ReviewedPlace,
                                lastMember: LocalWebDavDelivery.Source?,
                                sessionResults: Map<String, LocalWebDavDelivery.Outcome>,
                                recovered: (List<LocalWebDavReceiptJournal.Pending>) -> Unit,
                                current: () -> Boolean,
                                delivered: (String, LocalWebDavDelivery.Outcome) -> Unit = { _, _ -> },
                                selectionEnabled: Boolean = true,
                                choose: (LocalWebDavDelivery.Source) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    var find by remember(offered) { mutableStateOf("") }
    val sources = remember(offered, find) { DeliveryFileFinder.matching(offered, find) }
    val fence = remember(sources) { LocalMutationFence.revision.snapshot() }
    var start by remember(sources) { mutableStateOf(sources.indexOf(lastMember).coerceAtLeast(0) / 5 * 5) }
    var all by remember(sources) { mutableStateOf(false) }
    val shown = remember(sources, start, all) { if (all) sources else sources.drop(start).take(5) }
    var selected by remember(shown, TransferPrivacyRuntime.visibilityRevision, destination) { mutableStateOf(emptySet<String>()) }
    var syncing by remember { mutableStateOf(false) }
    var syncStatus by remember(shown, TransferPrivacyRuntime.visibilityRevision, destination) { mutableStateOf("") }
    var recovering by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var stopping by remember(shown, foreground, destination) { mutableStateOf(false) }
    var checking by remember { mutableStateOf<String?>(null) }
    var failed by remember(shown, TransferPrivacyRuntime.visibilityRevision, destination) { mutableStateOf(false) }
    var plan by remember(shown, foreground, destination) { mutableStateOf<List<DeliveryFolderCheck.Plan>?>(null) }
    var results by remember(shown, TransferPrivacyRuntime.visibilityRevision, destination) { mutableStateOf<List<DeliveryFolderCheck.Result>?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    val latestShown by rememberUpdatedState(shown)
    val latestDestination by rememberUpdatedState(destination)
    val enabledNow by rememberUpdatedState(selectionEnabled)
    fun active() = latestShown === shown && latestDestination === destination && current() && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        LocalMutationFence.revision.isCurrent(fence)
    fun run(review: List<DeliveryFolderCheck.Plan>?, recover: Boolean = false, includeSaved: Boolean = false) {
        if (busy || !active() || review !== plan) return
        recovering = recover
        busy = true
        stopping = false
        failed = false
        results = null
        scope.launch {
            try {
                val (rows, checked) = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun allowed() = job.isActive && !stopping && active()
                    val folder = DeliveryFolderCheck(LocalWebDavReceiptJournal(context), destination.place.scope)
                    val members = shown.map { DeliveryFolderCheck.Member(it.scope, it.size) }
                    val rows = review ?: folder.plan(members)
                    if (review == null) {
                        selected = DeliveryFolderSync(context, shown, destination).restore(rows)
                        rows to null
                    } else {
                        check(rows.map { it.member } == members)
                        val byScope = shown.associateBy { it.scope }
                        fun local(member: DeliveryFolderCheck.Member): String? {
                            val source = byScope.getValue(member.scope)
                            checking = source.memberPath
                            return LocalWebDavDelivery.localDigest(source, ::allowed)
                        }
                        fun remote(receipt: LocalWebDavReceiptJournal.Pending): WebDavDelivery.Readback {
                            val member = byScope.getValue(receipt.source)
                            fun unchanged() = allowed() && LocalWebDavDelivery.matches(member)
                            val result = destination.owner.readback(destination, receipt.name, receipt.size,
                                receipt.digest, receipt.etag, current = ::unchanged)
                            return if (unchanged()) result else WebDavDelivery.Readback.UNKNOWN
                        }
                        if (recover) {
                            val result = folder.recoverSelection(rows, includeSaved, ::allowed, ::local, ::remote)
                            if (result != null && allowed()) folder.afterRecovery(rows, result) to result else null to null
                        } else rows to folder.compare(rows, ::allowed, ::local, ::remote)
                    }
                }
                if (rows != null && !stopping && active() && (review == null || checked != null)) {
                    plan = rows
                    results = checked
                    if (review == null) {
                        // A stop can leave a confirmed receipt before the batch returns its results.
                        val confirmed = rows.mapNotNull { row ->
                            val held = sessionResults[row.member.scope] as? LocalWebDavDelivery.Outcome.Held
                            (row.choices + listOfNotNull(row.receipt)).singleOrNull { it.name == held?.name }
                        }
                        if (confirmed.isNotEmpty()) recovered(confirmed)
                    }
                    if (recover && checked != null) recovered(checked.mapNotNull { it.recovered })
                } else {
                    if (recover) plan = null
                    failed = !stopping
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (recover) plan = null
                failed = !stopping
            } finally { checking = null; busy = false }
        }
    }

    var requirements by remember(shown, TransferPrivacyRuntime.visibilityRevision, destination) { mutableStateOf(FolderRequirements()) }
    fun retrieve(rows: List<DeliveryFolderCheck.Plan>) {
        if (busy || !active() || rows !== plan || !selectionEnabled || rows.any { it.receipt == null }) return
        val guard = requirements.guard(context)
        syncing = true
        busy = true
        stopping = false
        results = null
        syncStatus = ""
        scope.launch {
            val copies = mutableListOf<String>()
            try {
                withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    DeliveryFolderSync(context, shown, destination).retrieve(rows,
                        { job.isActive && !stopping && plan === rows && enabledNow && active() && guard.permits() && active() },
                        { checking = it }) { path, copy ->
                        copies.add(tr("delivery_folder_panel.already_verified",
                            "{path} → {copyName}{recovered, select, yes { · already verified} other {}}",
                            path, copy.name, copy.recovered))
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A previous MediaStore claim can only be checked, never repeated.
            } finally {
                if (active()) {
                    syncStatus = tr("delivery_folder_panel.of_verified_in_downloads",
                        "{copiesCount} of {rowsCount} verified in Downloads.\n{copies}{copiesCount2, select, yes {} other {\nStopped. " +
                        "Find receipts again and review the same files to continue.}}",
                        copies.size, rows.size, copies.joinToString("\n"), copies.size == rows.size)
                }
                if (active()) syncStatus += guard.explanation()
                plan = null
                selected = emptySet()
                checking = null
                stopping = false
                syncing = false
                busy = false
            }
        }
    }

    var requireSpace by remember(shown, TransferPrivacyRuntime.visibilityRevision, destination) { mutableStateOf(false) }
    fun sync(rows: List<DeliveryFolderCheck.Plan>, approved: Set<String>, quota: Boolean) {
        if (quota != requireSpace) return
        if (busy || !active() || rows !== plan || approved.isEmpty() || approved != selected) return
        val guard = requirements.guard(context)
        syncing = true
        busy = true
        stopping = false
        results = null
        syncStatus = ""
        scope.launch {
            val outcomes = mutableMapOf<String, LocalWebDavDelivery.Outcome>()
            var verified = 0
            var quotaPending = quota
            var detail = tr("delivery_folder_panel.review_receipts_before_continuing", "Review receipts before continuing.")
            try {
                withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    if (quota) {
                        checking = tr("delivery_folder_panel.available_space", "available space")
                        detail = tr("delivery_folder_panel.could_not_confirm_available_space_no_upload",
                            "Could not confirm available space. No upload started.")
                        val needed = shown.filter { it.scope in approved }.sumOf { it.size }
                        val available = destination.owner.quota(destination.place) {
                            job.isActive && !stopping && active() && guard.permits() && active()
                        }.available ?: return@withContext
                        if (available < needed) {
                            detail = tr("delivery_folder_panel.webdav_reported_bytes_available_for_bytes_no",
                                "WebDAV reported {available} bytes available for {needed} bytes. No upload started.",
                                available, needed)
                            return@withContext
                        }
                        quotaPending = false
                        detail = tr("delivery_folder_panel.review_receipts_before_continuing", "Review receipts before continuing.")
                    }
                    DeliveryFolderSync(context, shown, destination).copy(rows, approved,
                        { job.isActive && !stopping && active() && guard.permits() && active() }, { checking = it }) { id, result ->
                        when (result) {
                            is LocalWebDavDelivery.Outcome.Verified -> verified++
                            is LocalWebDavDelivery.Outcome.Held -> detail = tr("delivery_folder_panel.check_before_continuing",
                                "Check {resultName} before continuing.",
                                result.name)
                            is LocalWebDavDelivery.Outcome.Refused -> detail = result.message
                            else -> Unit
                        }
                        if (result !is LocalWebDavDelivery.Outcome.Refused) outcomes[id] = result
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                detail = if (quotaPending) tr("delivery_folder_panel.could_not_confirm_available_space_no_upload",
                    "Could not confirm available space. No upload started.")
                    else tr("delivery_folder_panel.stopped_find_receipts_again_before_continuing",
                        "Stopped. Find receipts again before continuing.")
            } finally {
                if (active()) {
                    outcomes.forEach { (id, result) -> delivered(id, result) }
                    syncStatus = tr("delivery_folder_panel.of_new_copies_verified",
                        "{verified} of {approvedCount} new copies verified. {detail}",
                        verified, approved.size, if (verified == approved.size) tr("delivery_folder_panel.local_files_kept", "Local files kept.") else detail)
                }
                if (active()) syncStatus += guard.explanation()
                plan = null
                selected = emptySet()
                checking = null
                stopping = false
                syncing = false
                busy = false
            }
        }
    }

    KeepScreenOnWhile(busy)
    Text(tr("delivery_folder_panel.choose_one_completed_file_choosing_a_file",
        "Choose one completed file. Choosing a file does not upload it."))
    Text(destination.place.collection.toASCIIString() + " · " + destination.place.principal)
    DeliveryFileFinder.Field(offered.size, find, !busy) { if (!busy) find = it }
    if (sources.isEmpty()) {
        Text(tr("delivery_folder_panel.no_file_name_matches", "No file name matches."))
        return
    }
    if (sources.size in 6..DeliveryFileFinder.MAX_TOGETHER) OutlinedButton({ all = !all; start = 0 }, button, enabled = !busy) {
        Text(if (all) tr("delivery_folder_panel.show_five_at_a_time", "Show five at a time") else tr("delivery_folder_panel.show_all_eligible_files",
            "Show all {sourcesCount} eligible files",
            sources.size))
    }
    if (sessionResults.isNotEmpty()) {
        val verified = sessionResults.values.count { it is LocalWebDavDelivery.Outcome.Verified }
        Text(tr("delivery_folder_panel.this_review_verified_need_readback",
            "This review · {verified} verified · {sessionResultsCount} need readback",
            verified, sessionResults.size - verified))
    }
    Text(tr("delivery_folder_panel.manual_review_through_this_device_bytes_shown",
        "Manual review through this device · {sumOf} bytes shown. Find receipts to sync files without a saved copy.",
        shown.sumOf { it.size }))
    Text(tr("delivery_folder_panel.files_of", "Files {start}–{start2} of {sourcesCount}", start + 1, start + shown.size, sources.size))
    if (start > 0) OutlinedButton({ start -= 5 }, button, enabled = !busy) { Text(tr("common.previous_files", "Previous files")) }
    val displayedStart = start
    val displayedAll = all
    DeliverySelection(shown, selectionEnabled && !busy) { !busy && active() && displayedStart == start && displayedAll == all }
    val rows = plan
    val checked = results
    shown.forEachIndexed { index, source ->
        OutlinedButton({ if (!busy && active()) choose(source) }, button, enabled = !busy) {
            Text(tr("common.bytes_2", "{memberPath} · {sourceCount} bytes", source.memberPath, source.size))
        }
        when (val last = sessionResults[source.scope]) {
            is LocalWebDavDelivery.Outcome.Verified -> Text(tr("delivery_folder_panel.verified_earlier_this_review",
                "Verified earlier this review · {lastName}",
                last.name))
            is LocalWebDavDelivery.Outcome.Held -> Text(tr("delivery_folder_panel.needs_readback", "Needs readback · {lastName}", last.name))
            else -> Unit
        }
        rows?.get(index)?.let { row ->
            if (row.missing) {
                val included = source.scope in selected
                OutlinedButton({
                    if (!busy && active() && plan === rows) {
                        selected = if (included) selected - source.scope else selected + source.scope
                    }
                }, button, enabled = !busy && !failed) {
                    Text(if (included) tr("delivery_folder_panel.remove_from_sync", "Remove {memberPath} from sync", source.memberPath) else tr("delivery_folder_panel.include_in_sync",
                        "Include {memberPath} in sync",
                        source.memberPath))
                }
            }
            if (row.choices.isNotEmpty()) FolderVersions(row, !busy && !failed) { saved ->
                if (!busy && active() && plan == rows) {
                    results = null
                    plan = rows.toMutableList().apply { set(index, row.choose(saved)) }
                }
            }
            row.receipt?.let { Text(tr("delivery_folder_panel.saved_copy", "Saved copy · {name}", it.name)) }
            (checked?.get(index)?.message ?: row.reason)?.let { Text(it) }
        }
    }
    if (start + shown.size < sources.size) OutlinedButton({ start += 5 }, button, enabled = !busy) { Text(tr("delivery_folder_panel.more_files",
        "More files")) }
    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (syncStatus.isNotEmpty()) Text(syncStatus, feedback)
    if (stopping && !busy) Text(if (recovering) tr("delivery_folder_panel.stopped_confirmed_receipts_are_kept_find_receipts",
        "Stopped. Confirmed receipts are kept. Find receipts again to see current results.")
        else tr("delivery_folder_panel.stopped_no_files_changed_by_chunks", "Stopped. No files changed by Chunks."), feedback)
    when {
        syncing -> {
            Text(if (stopping) tr("delivery_folder_panel.stopping_sync_a_submitted_copy_may_still",
                "Stopping sync. A submitted copy may still finish.")
                else checking?.let { tr("delivery_folder_panel.syncing", "Syncing {value}…", it) } ?: tr("delivery_folder_panel.checking_selection", "Checking selection…"), feedback)
            OutlinedButton({ stopping = true }, button, enabled = !stopping) { Text(tr("delivery_folder_panel.stop_sync", "Stop sync")) }
        }
        busy -> {
            Text(if (stopping) tr("delivery_folder_panel.stopping_after_the_current_read", "Stopping after the current read…") else checking?.let { tr("delivery_folder_panel.checking",
                "Checking {value}…",
                it) } ?: tr("common.checking_files",
                "Checking files…"), feedback)
            OutlinedButton({ stopping = true }, button, enabled = !stopping) { Text(if (recovering) tr("delivery_folder_panel.stop_recovery",
                "Stop recovery") else tr("delivery_folder_panel.stop_comparison",
                "Stop comparison")) }
        }
        failed -> Text(tr("delivery_folder_panel.could_not_confirm_the_reviewed_files_reopen",
            "Could not confirm the reviewed files. Reopen the folder to check again."), feedback)
        rows == null -> OutlinedButton({ run(null) }, button) { Text(tr("delivery_folder_panel.find_saved_receipts_for_these_files",
            "Find saved receipts for these files")) }
        else -> {
            val displayed = selected
            val uploads = shown.filter { it.scope in displayed }
            if (uploads.isNotEmpty()) {
                Text(tr("delivery_folder_panel.sync_to",
                    "Sync to {toASCIIString} · {principal}",
                    destination.place.collection.toASCIIString(), destination.place.principal))
                FolderNetworkReview(FolderTransferCost.from(uploads.map { it.size to false }, false))
                FolderConditions(requirements, busy) { requirements = it }
                Text(uploads.joinToString("\n") { "${it.memberPath} → ${it.destinationPattern(false)}" })
                Text(tr("delivery_folder_panel.upload_and_read_back_up_to_bytes",
                    "Upload and read back up to {sumOf} bytes each way. Keep Local files and existing copies. Stop at the first " +
                    "unverified copy. Once upload begins, unsynced choices are saved for review when you reopen this selection.",
                    uploads.sumOf { it.size }))
                val quota = requireSpace
                androidx.compose.material3.FilterChip(quota, { requireSpace = !quota },
                    label = { Text(tr("delivery_folder_panel.require_enough_reported_space_before_upload",
                        "Require enough reported space before upload")) }, modifier = button)
                if (quota) Text(tr("delivery_folder_panel.check_the_folder_once_using_this_webdav",
                    "Check the folder once using this WebDAV delivery connection and sign-in. Missing or insufficient space stops " +
                    "this batch before saving your choices. Space is not reserved."))
                OutlinedButton({ sync(rows, displayed, quota) }, button) { Text(if (uploads.size == 1) tr("delivery_folder_panel.sync_1_missing_file_to_webdav",
                    "Sync 1 missing file to WebDAV") else tr("delivery_folder_panel.sync_missing_files_to_webdav",
                    "Sync {uploadsCount} missing files to WebDAV",
                    uploads.size)) }
            }
            val eligible = rows.mapNotNull { it.receipt }
            if (eligible.size >= 2 && eligible.size == rows.size && selectionEnabled) {
                if (shown.map { it.file } == shown.first().inventory) DavToSftpFolder(shown, destination, eligible, !busy) {
                    !busy && plan === rows && enabledNow && active()
                }
                else Text(tr("delivery_folder_panel.sftp_folder_copy_requires_the_complete_inventory",
                    "SFTP folder copy requires the complete inventory of up to {maxTOGETHER} files. Show all files or review " +
                    "individual copies.",
                    DeliveryFileFinder.MAX_TOGETHER))
                CopyToDav(shown.first(), "${destination.place.collection} · ${destination.place.principal}", eligible.first(),
                    tr("delivery_folder_panel.sync_saved_copies_to_another_webdav_folder",
                        "Sync {eligibleCount} saved copies to another WebDAV folder…",
                        eligible.size), !busy, {
                        !busy && plan === rows && enabledNow && active()
                    }, destination.place, batch = shown.zip(eligible)) { app, target, _, allowed ->
                    DeliveryFolderSync(app, shown, destination).relay(rows, target, allowed)
                }
                Text(tr("delivery_folder_panel.copy_all_saved_webdav_files_shown_above",
                    "Copy all {eligibleCount} saved WebDAV files shown above to shared Downloads as separate .bin files. Other apps " +
                    "may read these copies. Up to {sumOf} bytes. Recheck Local files. Reads of files up to 8 MiB resume from private " +
                    "cache; larger ones continue an interrupted read and need twice their size free. Check previous copies and stop " +
                    "on the first uncertain result. WebDAV and seeding stay unchanged.",
                    eligible.size, eligible.sumOf { it.size }))
                FolderNetworkReview()
                FolderConditions(requirements, busy) { requirements = it }
                OutlinedButton({ retrieve(rows) }, button) {
                    Text(tr("delivery_folder_panel.copy_or_resume_files_to_downloads",
                        "Copy or resume {eligibleCount} files to Downloads",
                        eligible.size))
                }
            }
            val pending = rows.mapNotNull { it.pending }
            if (pending.isNotEmpty()) {
                Text(tr("delivery_folder_panel.check_local_files_and_read_up_to",
                    "Check Local files and read up to {sumOf} bytes from {pendingCount} pending WebDAV copies. Only matching receipts " +
                    "are confirmed. No uploads or replacements.",
                    pending.sumOf { it.size }, pending.size))
                OutlinedButton({ run(rows, recover = true) }, button) { Text(tr("delivery_folder_panel.check_and_confirm_pending_deliveries",
                    "Check and confirm pending deliveries")) }
            }
            if (pending.isNotEmpty() && eligible.isNotEmpty()) {
                val selected = pending + eligible
                Text(tr("delivery_folder_panel.or_check_both_groups_together_read_up",
                    "Or check both groups together. Read up to {sumOf} bytes from {selectedCount} copies. Confirm only matching " +
                    "pending receipts.",
                    selected.sumOf { it.size }, selected.size))
                OutlinedButton({ run(rows, recover = true, includeSaved = true) }, button) {
                    Text(tr("delivery_folder_panel.compare_saved_copies_and_confirm_pending_deliveries",
                        "Compare saved copies and confirm pending deliveries"))
                }
            }
            if (checked != null && recovering) {
                Text(tr("delivery_folder_panel.deliveries_confirmed_in_this_check",
                    "{checkedCount} deliveries confirmed in this check.",
                    checked.count { it.recovered != null }), feedback)
                OutlinedButton({
                    if (!busy && active() && rows === plan) {
                        plan = null
                        run(null)
                    }
                }, button) { Text(tr("delivery_folder_panel.reload_verified_copies", "Reload verified copies")) }
            }
            if (checked != null) {
                Text(folderReviewSummary(rows, checked), feedback)
                if (checked.any { !it.matched }) FolderAttention(shown, checked, ::active, choose)
            }
            if (checked != null && checked.all { it.matched }) FolderChecksumTools(rows, checked,
                shown.associate { it.scope to it.memberPath }, ::active)
            if (eligible.isNotEmpty()) {
                Text(tr("delivery_folder_panel.verify_local_bytes_and_read_up_to",
                    "Verify Local bytes and read up to {sumOf} bytes from {eligibleCount} saved WebDAV copies. No uploads or " +
                    "replacements.",
                    eligible.sumOf { it.size }, eligible.size))
                OutlinedButton({ run(rows) }, button) { Text(tr("delivery_folder_panel.compare_these_files_with_webdav",
                    "Compare these files with WebDAV")) }
            }
        }
    }
}

@Composable
private fun FolderVersions(row: DeliveryFolderCheck.Plan, enabled: Boolean,
                           select: (LocalWebDavReceiptJournal.Pending) -> Unit) {
    var open by remember(row) { mutableStateOf(false) }
    var start by remember(row) { mutableIntStateOf(0) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button, enabled = enabled) {
        Text(if (open) tr("delivery_folder_panel.hide_saved_copies", "Hide saved copies") else tr("delivery_folder_panel.choose_from_saved_copies",
            "Choose from {choicesCount} saved copies",
            row.choices.size))
    }
    if (!open) return
    if (start > 0) OutlinedButton({ start -= 5 }, button, enabled = enabled) { Text(tr("common.previous_copies", "Previous copies")) }
    for (copy in row.choices.drop(start).take(5)) {
        OutlinedButton({ open = false; select(copy) }, button, enabled = enabled) {
            Text(tr("delivery_folder_panel.compare_sha_256", "Compare {copyName} · SHA-256 {digest}", copy.name, copy.digest))
        }
    }
    if (start + 5 < row.choices.size) OutlinedButton({ start += 5 }, button, enabled = enabled) { Text(tr("common.more_copies",
        "More copies")) }
}

@Composable
private fun FolderAttention(shown: List<LocalWebDavDelivery.Source>, results: List<DeliveryFolderCheck.Result>,
                            current: () -> Boolean, choose: (LocalWebDavDelivery.Source) -> Unit) {
    val issues = results.indices.filterNot { results[it].matched }
    var index by remember(shown, results) { mutableIntStateOf(0) }
    val row = issues[index]
    val button = Modifier.heightIn(min = 48.dp)
    Text(tr("delivery_folder_panel.needs_review_of",
        "Needs review · {index} of {issuesCount}\n{memberPath}\n{resultsMessage}",
        index + 1, issues.size, shown[row].memberPath, results[row].message),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ if (current()) choose(shown[row]) }, place) { Text(tr("delivery_folder_panel.review_this_file_separately",
            "Review this file separately")) }
        if (issues.size > 1) OutlinedButton({ index = (index + 1) % issues.size }, place) {
            Text(if (index == issues.lastIndex) tr("delivery_folder_panel.first_file_needing_review", "First file needing review") else tr("delivery_folder_panel.next_file_needing_review",
                "Next file needing review"))
        }
    }
}
