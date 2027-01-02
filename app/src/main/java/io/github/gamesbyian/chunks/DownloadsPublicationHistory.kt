package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.DownloadsSpaceChange
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.LocalPrivacyControls
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.OwnedDownloadsReplace
import io.github.gamesbyian.chunks.storage.OwnedReplacement
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.PriorityQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal object DownloadsPublicationHistory {
    private val receiptName = Regex("[0-9a-f]{32}\\.log")
    /** Only names and dates are read for all of these: one archive alone can publish a thousand files. */
    private const val MAX_SCANNED = 20_000
    private const val MAX_DISPLAYED = 12

    data class Row(val operationId: String, val recorded: OwnedMediaStorePublicationJournal.Evidence?)
    data class Inventory(val rows: List<Row>, val limited: Boolean)

    private data class Receipt(val path: Path, val modified: Long)

    private val newestFirst = compareByDescending<Receipt> { it.modified }.thenBy { it.path.fileName }

    fun recent(context: Context, shown: Int = MAX_DISPLAYED, current: () -> Boolean = { true }): Inventory? =
        scan(context, shown, current, filtered = false) { it }?.let { (rows, limited) -> Inventory(rows, limited) }

    /** Selects from the complete bounded metadata window, opening newer receipts first. */
    fun <T : Any> recentMatching(context: Context, shown: Int, current: () -> Boolean, select: (Row) -> T?):
        Pair<List<T>, Boolean>? = scan(context, shown, current, filtered = true, select)

    private fun <T : Any> scan(context: Context, shown: Int, current: () -> Boolean, filtered: Boolean,
        select: (Row) -> T?): Pair<List<T>, Boolean>? {
        require(shown >= 0)
        val capacity = minOf(shown, MAX_SCANNED) + 1
        return try {
            if (!current()) return null
            val root = OwnedMediaStorePublicationJournal.journalRoot(context)
            if (!Files.exists(root, NOFOLLOW_LINKS)) return emptyList<T>() to false
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return null
            // Filters inspect receipt contents, so they need candidates beyond the newest page.
            val all = if (filtered) ArrayList<Receipt>() else null
            val newest = if (filtered) null else PriorityQueue(newestFirst.reversed())
            var scanned = 0
            val limited = Files.newDirectoryStream(root).use { entries ->
                val iterator = entries.iterator()
                while (scanned < MAX_SCANNED && iterator.hasNext()) {
                    if (!current()) return null
                    val path = iterator.next()
                    scanned++
                    if (!receiptName.matches(path.fileName.toString())) continue
                    val receipt = receipt(path) ?: continue
                    if (all != null) {
                        all.add(receipt)
                    } else if (newest != null) {
                        if (newest.size < capacity) {
                            newest.add(receipt)
                        } else if (newestFirst.compare(receipt, newest.peek()) < 0) {
                            newest.poll()
                            newest.add(receipt)
                        }
                    }
                }
                iterator.hasNext()
            }
            if (!current()) return null
            val candidates = (all ?: checkNotNull(newest)).sortedWith(newestFirst)
            val rows = ArrayList<T>(minOf(shown, candidates.size))
            for (receipt in candidates) {
                if (!current()) return null
                val id = receipt.path.fileName.toString().removeSuffix(".log")
                val row = select(Row(id, OwnedMediaStorePublicationJournal.readEvidence(context, id))) ?: continue
                if (rows.size == shown) return if (current()) rows to true else null
                rows.add(row)
            }
            if (current()) rows to limited else null
        } catch (_: IOException) {
            null
        } catch (_: DirectoryIteratorException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** Removal reviews need every Local transfer's save folder from one complete inventory. */
    fun localSavePaths(): List<String>? =
        LocalEngineHolder.current()?.completeSavePathInventory()

    fun checkedText(row: Row, checked: OwnedMediaStorePublicationJournal.Assessment,
                    replacement: OwnedReplacement.Result? = null): String? {
        val evidence = row.recorded ?: return null
        if (row.operationId != checked.operationId || evidence.operationId != row.operationId) return null
        return listOf(tr("downloads_publication_history.downloads_export_receipt", "Downloads export receipt"), tr("downloads_publication_history.operation_id",
            "Operation ID: {operationId}",
            row.operationId),
            tr("downloads_publication_history.recorded_name", "Recorded name: {requestedName}", evidence.requestedName), tr("downloads_publication_history.recorded_size_bytes",
                "Recorded size: {expectedSize} bytes",
                evidence.expectedSize),
            tr("downloads_publication_history.recorded_sha_256", "Recorded SHA-256: {expectedSha256}", evidence.expectedSha256), tr("downloads_publication_history.current_check",
                "Current check: {statusText}",
                statusText(checked.verdict, replacement)))
            .joinToString("\n")
    }

    fun removalReviewText(target: OwnedMediaStoreCopyRemoval.Reviewed): String =
        tr("downloads_publication_history.remove_bytes_from_downloads_this_is_a",
            "Remove {targetName} ({sizeBytes} bytes) from Downloads/{exportFOLDER}? This is a separate copy Chunks made. No transfer " +
            "on this device saves into that folder, so sharing isn't affected and your transfer's own files stay. " +
            "{allocatedBytes}Chunks can't undo this.",
            target.name, target.sizeBytes, io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication.EXPORT_FOLDER, (target.allocatedBytes?.let { tr("downloads_publication_history.android_reports_bytes_of_storage_allocated_to",
                "Android reports {value} bytes of storage allocated to it; the space freed can differ. ",
                it) }
                ?: tr("downloads_publication_history.android_doesnt_report_how_much_storage_it",
                    "Android doesn't report how much storage it uses. ")))

    fun statusText(verdict: OwnedMediaStorePublicationJournal.Verdict,
                   replacement: OwnedReplacement.Result? = null): String =
        if (replacement == OwnedReplacement.Result.PREFIX) replacement.label
        else if (replacement == OwnedReplacement.Result.MATCH)
            tr("downloads_publication_history.the_replacement_matches_its_receipt_the_original",
                "The replacement matches its receipt. The original digest above is historical.")
        else when (verdict) {
        OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED ->
            tr("downloads_publication_history.the_published_downloads_file_matches_the_verified",
                "The published Downloads file matches the verified bytes.")
        OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING ->
            tr("downloads_publication_history.the_verified_file_is_still_pending_in", "The verified file is still pending in Downloads.")
        OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION ->
            tr("downloads_publication_history.the_current_downloads_file_could_not_be",
                "The current Downloads file could not be confirmed.")
    }

    private fun receipt(path: Path): Receipt? = try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (attrs.isRegularFile) Receipt(path, attrs.lastModifiedTime().toMillis()) else null
    } catch (_: IOException) {
        null
    }
}

@Composable
internal fun DownloadsPublicationHistoryPanel(modifier: Modifier = Modifier) {
    // This section is hosted by the exact Local transfer privacy gate.
    if (LocalPrivacyControls.current == null) return
    val context = LocalContext.current.applicationContext
    val revision = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    fun canShow() = revision == TransferPrivacyPolicyStore.revision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
        visibility == TransferPrivacyRuntime.visibilityRevision &&
        TransferPrivacyRuntime.session.mayView(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    val scope = rememberCoroutineScope()
    var open by remember(revision, visibility) { mutableStateOf(false) }
    var inventory by remember(revision, visibility) { mutableStateOf<DownloadsPublicationHistory.Inventory?>(null) }
    var checked by remember(revision, lifecycle, visibility) { mutableStateOf<OwnedMediaStorePublicationJournal.Assessment?>(null) }
    var verifying by remember(revision, lifecycle, visibility) { mutableStateOf(false) }
    var loaded by remember(revision, visibility) { mutableStateOf(false) }
    // O104: removal review, explicit confirmation and outcome for one exact receipt at a time.
    var removalReview by remember(revision, lifecycle, visibility) {
        mutableStateOf<Pair<String, OwnedMediaStoreCopyRemoval.Review>?>(null) }
    var replacement by remember(revision, lifecycle, visibility) {
        mutableStateOf<Pair<String, OwnedReplacement.Result>?>(null) }
    var removalResult by remember(revision, lifecycle, visibility) {
        mutableStateOf<Pair<String, OwnedMediaStoreCopyRemoval.Result>?>(null) }
    LaunchedEffect(open, revision, lifecycle, visibility) {
        if (open && canShow()) {
            loaded = false
            val result = withContext(Dispatchers.IO) {
                val task = currentCoroutineContext()
                DownloadsPublicationHistory.recent(context) { task.isActive && canShow() }
            }
            if (canShow()) {
                inventory = result
                loaded = true
            }
        }
    }
    if (!canShow()) return

    OutlinedButton(onClick = {
        open = !open
        inventory = null
        replacement = null
        checked = null
        removalReview = null
        removalResult = null
        loaded = false
    }, enabled = !verifying, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (open) tr("downloads_publication_history.hide_downloads_export_receipts", "Hide Downloads export receipts") else tr("downloads_publication_history.review_downloads_export_receipts",
            "Review Downloads export receipts"))
    }
    if (!open) return
    val available = inventory
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            !loaded -> Text(tr("downloads_publication_history.reading_saved_downloads_export_receipts",
                "Reading saved Downloads export receipts…"))
            available == null -> Text(tr("common.the_saved_downloads_export_receipts_are_unavailable",
                "The saved Downloads export receipts are unavailable."))
            available.rows.isEmpty() -> Text(tr("downloads_publication_history.no_downloads_export_receipts_were_found",
                "No Downloads export receipts were found."))
            else -> {
                if (available.limited) Text(tr("downloads_publication_history.showing_up_to_12_receipts_from_the",
                    "Showing up to 12 receipts from the bounded local history."))
                var chosen by remember(available, revision, visibility) { mutableStateOf<String?>(null) }
                val selected = chosen
                if (selected != null) {
                    OutlinedButton(onClick = {
                        if (verifying) return@OutlinedButton
                        checked = null
                        replacement = null
                        removalReview = null
                        removalResult = null
                        chosen = null
                    }, enabled = !verifying, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("downloads_publication_history.back_to_all_receipts_and_new_estimate",
                            "Back to all receipts and new estimate"))
                    }
                } else if (!verifying && checked == null && android.os.Build.VERSION.SDK_INT >= 29) {
                    DownloadsCleanupEstimate(available, { chosen = it }) {
                        open && canShow() && inventory === available && !verifying && checked == null && chosen == null
                    }
                }
                if (selected == null && checked == null && android.os.Build.VERSION.SDK_INT >= 29)
                    DownloadsCleanupBatchPanel(verifying, { verifying = it }) {
                        open && canShow() && inventory === available && checked == null && chosen == null
                    }
                available.rows.filter { selected == null || selected == it.operationId }.forEach { row ->
                    val evidence = row.recorded
                    val owner = DetailCopyOwner(listOf(row, revision, lifecycle, visibility, selected)) {
                        open && canShow() && inventory === available && chosen == selected
                    }
                    SelectableDetailText(owner, row) {
                        Text(evidence?.let { tr("downloads_publication_history.bytes",
                            "{requestedName} · {expectedSize} bytes",
                            it.requestedName, it.expectedSize) }
                            ?: tr("downloads_publication_history.unrecognized_export_receipt", "Unrecognized export receipt"))
                    }
                    CopyDetailValue(owner, tr("downloads_publication_history.copy_export_operation_id", "Copy export operation ID"), row.operationId)
                    OutlinedButton(onClick = {
                        if (!owner.current() || verifying) return@OutlinedButton
                        verifying = true
                        checked = null
                        replacement = null
                        removalReview = null
                        removalResult = null
                        scope.launch {
                            try {
                                val (status, removal, replaced) = withContext(Dispatchers.IO) {
                                    Triple(OwnedMediaStorePublicationJournal.assess(context, row.operationId),
                                        OwnedMediaStoreCopyRemoval.status(context, row.operationId),
                                        OwnedDownloadsReplace.inspect(context, row.operationId))
                                }
                                if (owner.current()) {
                                    checked = status
                                    replacement = replaced?.let { row.operationId to it }
                                    removalResult = removal?.let { row.operationId to it }
                                }
                            } finally {
                                verifying = false
                            }
                        }
                    }, enabled = !verifying, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(tr("downloads_publication_history.check_export",
                            "Check export {requestedName}",
                            (evidence?.requestedName ?: row.operationId)))
                    }
                    val previous = replacement?.takeIf { it.first == row.operationId }?.second
                    if (previous != null) Text(tr("downloads_publication_history.replacement",
                        "Replacement · {previousLabel}",
                        previous.label),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    val status = checked?.takeIf { it.operationId == row.operationId }
                    if (status != null) {
                        val receipt = DownloadsPublicationHistory.checkedText(row, status, previous)
                        val checkedOwner = DetailCopyOwner(owner.generation to status) {
                            owner.current() && checked === status
                        }
                        if (receipt == null) {
                            Text(DownloadsPublicationHistory.statusText(status.verdict),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        } else {
                            SelectableDetailText(checkedOwner, receipt) {
                                Text(receipt.substringBeforeLast('\n'), style = MaterialTheme.typography.bodySmall)
                                Text(DownloadsPublicationHistory.statusText(status.verdict, previous),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            }
                            CopyDetailValue(checkedOwner, tr("downloads_publication_history.copy_checked_export_receipt",
                                "Copy checked export receipt"), receipt)
                        }
                    }
                    removalResult?.takeIf { it.first == row.operationId }?.let { (_, result) ->
                        Text(result.message, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    if (status?.verdict == OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED &&
                        removalResult?.first != row.operationId) {
                        val review = removalReview?.takeIf { it.first == row.operationId }?.second
                        if (review == null) {
                            if (evidence != null && previous == null) ReplacePublishedCopy(
                                DetailCopyOwner(owner.generation to status) {
                                    owner.current() && checked === status && removalReview == null
                                }, evidence, available, verifying, { verifying = it }) { outcome ->
                                checked = null
                                replacement = row.operationId to outcome
                            }
                            OutlinedButton(onClick = {
                                if (!owner.current() || verifying) return@OutlinedButton
                                verifying = true
                                scope.launch {
                                    try {
                                        val reviewed = withContext(Dispatchers.IO) {
                                            OwnedMediaStoreCopyRemoval.review(context, row.operationId,
                                                DownloadsPublicationHistory.localSavePaths())
                                        }
                                        if (owner.current() && checked === status) removalReview = row.operationId to reviewed
                                    } finally {
                                        verifying = false
                                    }
                                }
                            }, enabled = !verifying, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text(tr("downloads_publication_history.review_removing_this_downloads_copy",
                                    "Review removing this Downloads copy"))
                            }
                        } else when (review) {
                            is OwnedMediaStoreCopyRemoval.Review.Blocked ->
                                Text(review.reason, style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            is OwnedMediaStoreCopyRemoval.Review.Ready -> {
                                val target = review.target
                                Text(DownloadsPublicationHistory.removalReviewText(target),
                                    style = MaterialTheme.typography.bodyMedium)
                                Button(onClick = {
                                    if (!owner.current() || verifying) return@Button
                                    verifying = true
                                    scope.launch {
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                val paths = DownloadsPublicationHistory.localSavePaths()
                                                val before = DownloadsSpaceChange.sample()
                                                val task = currentCoroutineContext()
                                                val removed = OwnedMediaStoreCopyRemoval.remove(context, target, paths, current = {
                                                    task.isActive && owner.current()
                                                })
                                                DownloadsSpaceChange.report(removed, before, DownloadsSpaceChange.sample())
                                            }
                                            removalReview = null
                                            if (owner.current()) removalResult = row.operationId to result
                                        } finally {
                                            verifying = false
                                        }
                                    }
                                }, enabled = !verifying,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                    Text(tr("downloads_publication_history.remove_this_copy_from_downloads",
                                        "Remove this copy from Downloads"))
                                }
                                OutlinedButton(onClick = { removalReview = null }, enabled = !verifying,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                    Text(tr("downloads_publication_history.keep_this_copy", "Keep this copy"))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Only after a fresh, successful check of the original target. No destination chosen by default. */
@Composable
private fun ReplacePublishedCopy(
    owner: DetailCopyOwner, target: OwnedMediaStorePublicationJournal.Evidence,
    inventory: DownloadsPublicationHistory.Inventory, busy: Boolean, setBusy: (Boolean) -> Unit,
    finished: (OwnedReplacement.Result) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val candidates = inventory.rows.mapNotNull { it.recorded }.filter {
        it.operationId != target.operationId && it.phase == OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED &&
            it.expectedSize in target.expectedSize..OwnedReplacement.LIMIT.toLong() && it.mime == target.mime && it.expectedSha256 != target.expectedSha256 &&
            it.requestedName.substringAfterLast('.') == target.requestedName.substringAfterLast('.')
    }
    if (candidates.isEmpty() || target.expectedSize !in 1L..OwnedReplacement.LIMIT.toLong() ||
        target.phase != OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED) return
    var open by remember(owner.generation) { mutableStateOf(false) }
    var choice by remember(owner.generation) { mutableStateOf<OwnedReplacement.Review?>(null) }
    var checkedEngine by remember(owner.generation) { mutableStateOf<io.github.gamesbyian.chunks.engine.LocalTorrentEngine?>(null) }
    var problem by remember(owner.generation) { mutableStateOf(false) }
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (!open) {
        OutlinedButton(onClick = { open = true }, enabled = !busy, modifier = touch) {
            Text(tr("downloads_publication_history.review_replacing_this_downloads_copy", "Review replacing this Downloads copy"))
        }
        return
    }
    val review = choice
    val engine = checkedEngine
    if (review == null || engine == null) {
        Text(tr("downloads_publication_history.choose_another_chunks_export_in_downloads_chunks",
            "Choose another Chunks export in Downloads/Chunks Exports as the source. Only recent copies of the same file type, at " +
            "least as large as the target and up to 8 MiB, can be checked. No file will change during review."))
        if (problem) Text(tr("downloads_publication_history.could_not_verify_both_copies_and_their",
            "Could not verify both copies and their independence from Local transfers. The Local engine must be running."), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        for (candidate in candidates) {
            OutlinedButton(enabled = !busy, modifier = touch, onClick = {
                if (busy || !owner.current()) return@OutlinedButton
                setBusy(true)
                scope.launch {
                    try {
                        val live = LocalEngineHolder.current()
                        val pair = withContext(Dispatchers.IO) {
                            live?.let { OwnedDownloadsReplace.review(context, it, candidate.operationId, target.operationId,
                                grow = candidate.expectedSize > target.expectedSize) }
                        }
                        if (owner.current()) {
                            checkedEngine = live
                            choice = pair
                            problem = pair == null
                        }
                    } finally { setBusy(false) }
                }
            }) { Text(tr("downloads_publication_history.check_source_bytes",
                "Check source · {requestedName} · {expectedSize} bytes",
                candidate.requestedName, candidate.expectedSize)) }
        }
    } else {
        val details = tr("downloads_publication_history.downloads_chunks_exports_keep_source_bytes_sha",
            "Downloads/Chunks Exports\nKeep source · {sourceName} · {sourceCount} bytes\nSHA-256 · {sha}\nReplace contents of · " +
            "{targetName} · {targetCount} bytes\nCurrent SHA-256 · {sha2}",
            review.source.name, review.source.size, review.source.sha, review.target.name, review.target.size, review.target.sha)
        SelectableDetailText(owner, details) { Text(details) }
        if (review.grow) Text(tr("downloads_publication_history.the_target_will_grow_by_bytes_running",
            "The target will grow by {sourceCount} bytes. Running out of space can leave a partial file.",
            review.source.size - review.target.size))
        Text(tr("downloads_publication_history.this_overwrites_the_target_in_place_other",
            "This overwrites the target in place. Other apps can see partial contents. An interruption can leave a damaged file. " +
            "There is no undo. The source stays unchanged."))
        Button(enabled = !busy, modifier = touch, colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            onClick = {
                if (busy || !owner.current()) return@Button
                choice = null
                setBusy(true)
                scope.launch {
                    try {
                        val outcome = withContext(Dispatchers.IO) {
                            OwnedDownloadsReplace.replace(context, engine, review) {
                                owner.current() && LocalEngineHolder.current() === engine
                            }
                        }
                        if (owner.current()) finished(outcome)
                    } finally { setBusy(false) }
                }
            }) { Text(if (review.grow) tr("downloads_publication_history.replace_and_enlarge_target_now", "Replace and enlarge target now") else tr("downloads_publication_history.replace_target_contents_now",
                "Replace target contents now")) }
    }
    OutlinedButton(onClick = { open = false; choice = null; problem = false },
        enabled = !busy, modifier = touch) { Text(tr("downloads_publication_history.cancel_replacement_and_keep_both",
            "Cancel replacement and keep both")) }
}
