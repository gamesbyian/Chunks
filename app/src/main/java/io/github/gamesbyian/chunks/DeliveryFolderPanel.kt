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
                        copies.add("$path → ${copy.name}" + if (copy.recovered) " · already verified" else "")
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A previous MediaStore claim can only be checked, never repeated.
            } finally {
                if (active()) {
                    syncStatus = "${copies.size} of ${rows.size} verified in Downloads.\n" +
                        copies.joinToString("\n") + if (copies.size == rows.size) "" else
                            "\nStopped. Find receipts again and review the same files to continue."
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
            var detail = "Review receipts before continuing."
            try {
                withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    if (quota) {
                        checking = "available space"
                        detail = "Could not confirm available space. No upload started."
                        val needed = shown.filter { it.scope in approved }.sumOf { it.size }
                        val available = destination.owner.quota(destination.place) {
                            job.isActive && !stopping && active() && guard.permits() && active()
                        }.available ?: return@withContext
                        if (available < needed) {
                            detail = "WebDAV reported $available bytes available for $needed bytes. No upload started."
                            return@withContext
                        }
                        quotaPending = false
                        detail = "Review receipts before continuing."
                    }
                    DeliveryFolderSync(context, shown, destination).copy(rows, approved,
                        { job.isActive && !stopping && active() && guard.permits() && active() }, { checking = it }) { id, result ->
                        when (result) {
                            is LocalWebDavDelivery.Outcome.Verified -> verified++
                            is LocalWebDavDelivery.Outcome.Held -> detail = "Check ${result.name} before continuing."
                            is LocalWebDavDelivery.Outcome.Refused -> detail = result.message
                            else -> Unit
                        }
                        if (result !is LocalWebDavDelivery.Outcome.Refused) outcomes[id] = result
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                detail = if (quotaPending) "Could not confirm available space. No upload started."
                    else "Stopped. Find receipts again before continuing."
            } finally {
                if (active()) {
                    outcomes.forEach { (id, result) -> delivered(id, result) }
                    syncStatus = "$verified of ${approved.size} new copies verified. " +
                        if (verified == approved.size) "Local files kept." else detail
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
    Text("Choose one completed file. Choosing a file does not upload it.")
    Text(destination.place.collection.toASCIIString() + " · " + destination.place.principal)
    DeliveryFileFinder.Field(offered.size, find, !busy) { if (!busy) find = it }
    if (sources.isEmpty()) {
        Text("No file name matches.")
        return
    }
    if (sources.size in 6..DeliveryFileFinder.MAX_TOGETHER) OutlinedButton({ all = !all; start = 0 }, button, enabled = !busy) {
        Text(if (all) "Show five at a time" else "Show all ${sources.size} eligible files")
    }
    if (sessionResults.isNotEmpty()) {
        val verified = sessionResults.values.count { it is LocalWebDavDelivery.Outcome.Verified }
        Text("This review · $verified verified · ${sessionResults.size - verified} need readback")
    }
    Text("Manual review through this device · ${shown.sumOf { it.size }} bytes shown. Find receipts to sync files without a saved copy.")
    Text("Files ${start + 1}–${start + shown.size} of ${sources.size}")
    if (start > 0) OutlinedButton({ start -= 5 }, button, enabled = !busy) { Text("Previous files") }
    val displayedStart = start
    val displayedAll = all
    DeliverySelection(shown, selectionEnabled && !busy) { !busy && active() && displayedStart == start && displayedAll == all }
    val rows = plan
    val checked = results
    shown.forEachIndexed { index, source ->
        OutlinedButton({ if (!busy && active()) choose(source) }, button, enabled = !busy) {
            Text("${source.memberPath} · ${source.size} bytes")
        }
        when (val last = sessionResults[source.scope]) {
            is LocalWebDavDelivery.Outcome.Verified -> Text("Verified earlier this review · ${last.name}")
            is LocalWebDavDelivery.Outcome.Held -> Text("Needs readback · ${last.name}")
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
                    Text(if (included) "Remove ${source.memberPath} from sync" else "Include ${source.memberPath} in sync")
                }
            }
            if (row.choices.isNotEmpty()) FolderVersions(row, !busy && !failed) { saved ->
                if (!busy && active() && plan == rows) {
                    results = null
                    plan = rows.toMutableList().apply { set(index, row.choose(saved)) }
                }
            }
            row.receipt?.let { Text("Saved copy · ${it.name}") }
            (checked?.get(index)?.message ?: row.reason)?.let { Text(it) }
        }
    }
    if (start + shown.size < sources.size) OutlinedButton({ start += 5 }, button, enabled = !busy) { Text("More files") }
    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (syncStatus.isNotEmpty()) Text(syncStatus, feedback)
    if (stopping && !busy) Text(if (recovering) "Stopped. Confirmed receipts are kept. Find receipts again to see current results."
        else "Stopped. No files changed by Chunks.", feedback)
    when {
        syncing -> {
            Text(if (stopping) "Stopping sync. A submitted copy may still finish."
                else checking?.let { "Syncing $it…" } ?: "Checking selection…", feedback)
            OutlinedButton({ stopping = true }, button, enabled = !stopping) { Text("Stop sync") }
        }
        busy -> {
            Text(if (stopping) "Stopping after the current read…" else checking?.let { "Checking $it…" } ?: "Checking files…", feedback)
            OutlinedButton({ stopping = true }, button, enabled = !stopping) { Text(if (recovering) "Stop recovery" else "Stop comparison") }
        }
        failed -> Text("Could not confirm the reviewed files. Reopen the folder to check again.", feedback)
        rows == null -> OutlinedButton({ run(null) }, button) { Text("Find saved receipts for these files") }
        else -> {
            val displayed = selected
            val uploads = shown.filter { it.scope in displayed }
            if (uploads.isNotEmpty()) {
                Text("Sync to ${destination.place.collection.toASCIIString()} · ${destination.place.principal}")
                FolderNetworkReview(FolderTransferCost.from(uploads.map { it.size to false }, false))
                FolderConditions(requirements, busy) { requirements = it }
                Text(uploads.joinToString("\n") { "${it.memberPath} → ${it.destinationPattern(false)}" })
                Text("Upload and read back up to ${uploads.sumOf { it.size }} bytes each way. " +
                    "Keep Local files and existing copies. Stop at the first unverified copy. " +
                    "Once upload begins, unsynced choices are saved for review when you reopen this selection.")
                val quota = requireSpace
                androidx.compose.material3.FilterChip(quota, { requireSpace = !quota },
                    label = { Text("Require enough reported space before upload") }, modifier = button)
                if (quota) Text("Check the folder once using this WebDAV delivery connection and sign-in. " +
                    "Missing or insufficient space stops this batch before saving your choices. Space is not reserved.")
                OutlinedButton({ sync(rows, displayed, quota) }, button) { Text(if (uploads.size == 1) "Sync 1 missing file to WebDAV" else "Sync ${uploads.size} missing files to WebDAV") }
            }
            val eligible = rows.mapNotNull { it.receipt }
            if (eligible.size >= 2 && eligible.size == rows.size && selectionEnabled) {
                if (shown.map { it.file } == shown.first().inventory) DavToSftpFolder(shown, destination, eligible, !busy) {
                    !busy && plan === rows && enabledNow && active()
                }
                else Text("SFTP folder copy requires the complete inventory of up to ${DeliveryFileFinder.MAX_TOGETHER} files. Show all files or review individual copies.")
                CopyToDav(shown.first(), "${destination.place.collection} · ${destination.place.principal}", eligible.first(),
                    "Sync ${eligible.size} saved copies to another WebDAV folder…", !busy, {
                        !busy && plan === rows && enabledNow && active()
                    }, destination.place, batch = shown.zip(eligible)) { app, target, _, allowed ->
                    DeliveryFolderSync(app, shown, destination).relay(rows, target, allowed)
                }
                Text("Copy all ${eligible.size} saved WebDAV files shown above to shared Downloads as separate .bin files. " +
                    "Other apps may read these copies. Up to ${eligible.sumOf { it.size }} bytes. " +
                    "Recheck Local files. Reads of files up to 8 MiB resume from private cache; larger ones continue an interrupted read and need twice their size free. " +
                    "Check previous copies and stop on the first uncertain result. WebDAV and seeding stay unchanged.")
                FolderNetworkReview()
                FolderConditions(requirements, busy) { requirements = it }
                OutlinedButton({ retrieve(rows) }, button) {
                    Text("Copy or resume ${eligible.size} files to Downloads")
                }
            }
            val pending = rows.mapNotNull { it.pending }
            if (pending.isNotEmpty()) {
                Text("Check Local files and read up to ${pending.sumOf { it.size }} bytes from ${pending.size} pending WebDAV copies. Only matching receipts are confirmed. No uploads or replacements.")
                OutlinedButton({ run(rows, recover = true) }, button) { Text("Check and confirm pending deliveries") }
            }
            if (pending.isNotEmpty() && eligible.isNotEmpty()) {
                val selected = pending + eligible
                Text("Or check both groups together. Read up to ${selected.sumOf { it.size }} bytes from ${selected.size} copies. Confirm only matching pending receipts.")
                OutlinedButton({ run(rows, recover = true, includeSaved = true) }, button) {
                    Text("Compare saved copies and confirm pending deliveries")
                }
            }
            if (checked != null && recovering) {
                Text("${checked.count { it.recovered != null }} deliveries confirmed in this check.", feedback)
                OutlinedButton({
                    if (!busy && active() && rows === plan) {
                        plan = null
                        run(null)
                    }
                }, button) { Text("Reload verified copies") }
            }
            if (checked != null) {
                Text(folderReviewSummary(rows, checked), feedback)
                if (checked.any { !it.matched }) FolderAttention(shown, checked, ::active, choose)
            }
            if (checked != null && checked.all { it.matched }) FolderChecksumTools(rows, checked,
                shown.associate { it.scope to it.memberPath }, ::active)
            if (eligible.isNotEmpty()) {
                Text("Verify Local bytes and read up to ${eligible.sumOf { it.size }} bytes from ${eligible.size} saved WebDAV copies. No uploads or replacements.")
                OutlinedButton({ run(rows) }, button) { Text("Compare these files with WebDAV") }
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
        Text(if (open) "Hide saved copies" else "Choose from ${row.choices.size} saved copies")
    }
    if (!open) return
    if (start > 0) OutlinedButton({ start -= 5 }, button, enabled = enabled) { Text("Previous copies") }
    for (copy in row.choices.drop(start).take(5)) {
        OutlinedButton({ open = false; select(copy) }, button, enabled = enabled) {
            Text("Compare ${copy.name} · SHA-256 ${copy.digest}")
        }
    }
    if (start + 5 < row.choices.size) OutlinedButton({ start += 5 }, button, enabled = enabled) { Text("More copies") }
}

@Composable
private fun FolderAttention(shown: List<LocalWebDavDelivery.Source>, results: List<DeliveryFolderCheck.Result>,
                            current: () -> Boolean, choose: (LocalWebDavDelivery.Source) -> Unit) {
    val issues = results.indices.filterNot { results[it].matched }
    var index by remember(shown, results) { mutableIntStateOf(0) }
    val row = issues[index]
    val button = Modifier.heightIn(min = 48.dp)
    Text("Needs review · ${index + 1} of ${issues.size}\n${shown[row].memberPath}\n${results[row].message}",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ if (current()) choose(shown[row]) }, place) { Text("Review this file separately") }
        if (issues.size > 1) OutlinedButton({ index = (index + 1) % issues.size }, place) {
            Text(if (index == issues.lastIndex) "First file needing review" else "Next file needing review")
        }
    }
}
