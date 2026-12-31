package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import io.github.gamesbyian.chunks.model.checkedByteTotal
import java.io.File
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The torrent engine intentionally bounds file enumeration. A published copy
 * must never infer "all wanted files are complete" from a truncated prefix.
 * Ask for one extra row to distinguish exactly 20,000 files from 20,001+.
 */
internal object LocalLibraryCopySelection {
    const val MAX_FILES = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_FILES
    const val PROBE_LIMIT = MAX_FILES + 1

    /** The torrent folder is omitted only when it is shared by every wanted file. */
    fun topFolderPrefix(files: List<io.github.gamesbyian.chunks.engine.LocalTransferFile>): String {
        val first = files.firstOrNull { it.wanted }?.path ?: return ""
        val separator = first.indexOf('/')
        if (separator <= 0) return ""
        val prefix = first.substring(0, separator + 1)
        return prefix.takeIf { files.all { !it.wanted || it.path.startsWith(prefix) } }.orEmpty()
    }

    fun completeWanted(files: List<io.github.gamesbyian.chunks.engine.LocalTransferFile>):
        List<io.github.gamesbyian.chunks.engine.LocalTransferFile>? {
        if (files.size > MAX_FILES) return null
        return buildList {
            for (file in files) {
                if (!file.wanted) continue
                if (file.sizeBytes < 0L || file.doneBytes != file.sizeBytes) return null
                add(file)
            }
        }.takeIf { it.isNotEmpty() }
    }
}

/** The finished, wanted files of one transfer, laid out relative to a new library folder. */
internal class LocalLibraryCopySource private constructor(
    val sourceRoot: File, val files: List<LibraryCopyFile>, val proof: LocalLibraryPieceProof?,
    val allWanted: Boolean, val bytes: Long
) {
    constructor(
        sourceRoot: File, files: List<LibraryCopyFile>, proof: LocalLibraryPieceProof? = null,
        allWanted: Boolean = false
    ) : this(sourceRoot, files, proof, allWanted, requireNotNull(files.checkedByteTotal(LibraryCopyFile::sizeBytes)) {
        tr("local_library_copy.a_library_copy_cannot_exceed_the_supported", "A library copy cannot exceed the supported total file size")
    })

    /** Skip only exact reviewed names. The full inventory remains the authority for revalidation. */
    fun excluding(skipped: Set<String>): LocalLibraryCopySource? {
        val names = files.map { it.outputPath }.toSet()
        if (names.size != files.size || !names.containsAll(skipped) || names.size == skipped.size) return null
        return LocalLibraryCopySource(sourceRoot, files.filterNot { it.outputPath in skipped }, proof, allWanted)
    }

    companion object {
        /**
         * Null unless every wanted file is complete. A multi-file torrent's own top
         * folder becomes the new folder, so its contents are not nested twice.
         */
        fun of(engine: LocalTorrentEngine, transfer: LocalTransferStatus,
            outputNames: ((List<String>) -> Map<String, String>)? = null): LocalLibraryCopySource? =
            inventory(engine, transfer, downloads = false, outputNames)

        fun forDownloads(engine: LocalTorrentEngine, transfer: LocalTransferStatus): LocalLibraryCopySource? =
            inventory(engine, transfer, downloads = true)

        private fun inventory(engine: LocalTorrentEngine, transfer: LocalTransferStatus,
                              downloads: Boolean, outputNames: ((List<String>) -> Map<String, String>)? = null): LocalLibraryCopySource? {
            // A 10,000-row response is ambiguous unless the 10,001st row is
            // probed. Fail closed if an extra row exists; never publish a
            // possibly incomplete multi-file collection.
            val scanned = engine.files(transfer.infoHash, LocalLibraryCopySelection.PROBE_LIMIT) ?: return null
            val wanted = LocalLibraryCopySelection.completeWanted(scanned) ?: return null
            val save = File(transfer.savePath)
            val prefix = LocalLibraryCopySelection.topFolderPrefix(scanned)
            val root = if (prefix.isNotEmpty()) File(save, prefix.dropLast(1)) else save
            val names = outputNames?.invoke(scanned.map { it.path.removePrefix(prefix) }).orEmpty()
            val selected = wanted.map {
                val relative = it.path.removePrefix(prefix)
                LibraryCopyFile(File(root, relative), names[relative] ?: relative, it.sizeBytes)
            }
            val bytes = selected.checkedByteTotal(LibraryCopyFile::sizeBytes) ?: return null
            val proof = transfer.verifiedV2Identity?.let { identity ->
                if (!engine.registrationCurrent(transfer)) return null
                val bytes = engine.comparisonMetainfo(transfer.infoHash) ?: return null
                LocalLibraryPieceProof.bind(bytes, identity, save, scanned)
                    ?: if (downloads) LocalLibraryPieceProof.bindConfirmedLayout(engine, transfer, bytes, scanned)
                        ?: return null
                    else return null
            }
            // files() is a display-oriented read and may default a missing priority to wanted.
            // Plex pairing needs every sibling accounted for, even ones omitted in the dialog.
            val complete = downloads && wanted.size == scanned.size && scanned.size in 2..LocalMultiLibraryMediaStoreCopy.MAX_FILES &&
                engine.readFilePriorities(transfer.infoHash, LocalMultiLibraryMediaStoreCopy.MAX_FILES)?.let { exact ->
                    exact.size == scanned.size && exact.indices.all { index ->
                        val row = exact[index]
                        val registration = row.registration
                        registration != null && registration.token == transfer.nativeReviewToken &&
                            registration.place == transfer.savePath && row.wanted && row.priority in 1..7 &&
                            row == scanned[index].copy(doneBytes = 0L)
                    }
                } == true && engine.registrationCurrent(transfer)
            return LocalLibraryCopySource(root, selected, proof, complete, bytes)
        }
    }
}

/**
 * First bounded completed-file path uses a genuinely new platform Downloads row.
 * Do not enable legacy generic SAF library-copy or recursive folder publication.
 */
@Composable
internal fun LocalLibraryCopyPanel(
    transfer: LocalTransferStatus,
    engineProvider: () -> LocalTorrentEngine? = { LocalEngineHolder.current() },
    onResult: ((LocalSingleLibraryMediaStoreCopy.Result) -> Unit)? = null,
    onBatchResult: ((LocalMultiLibraryMediaStoreCopy.Result) -> Unit)? = null
) = key(transfer.infoHash, transfer.nativeReviewToken, transfer.verifiedV2Identity, transfer.savePath) {
    fun reviewedEngine(): LocalTorrentEngine? {
        val engine = engineProvider() ?: return null
        if (transfer.verifiedV2Identity == null) return engine
        return engine.takeIf { it.registrationCurrent(transfer) }
    }
    var batchReview by remember { mutableStateOf<LocalMultiLibraryMediaStoreCopy.Review?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val copyKey = remember { LocalDownloadsCopyRuns.key(transfer) }
    val run = LocalDownloadsCopyRuns.running[copyKey]
    val done = LocalDownloadsCopyRuns.outcomes[copyKey]
    val outcome = done?.single
    val batchOutcome = done?.batch
    // Only the review before a copy needs this screen. The copy itself is held by LocalDownloadsCopyRuns.
    var reviewing by remember { mutableStateOf(false) }
    val busy = reviewing || run != null
    androidx.compose.runtime.LaunchedEffect(done) {
        done?.single?.let { onResult?.invoke(it) }
        done?.batch?.let { onBatchResult?.invoke(it) }
    }
    androidx.compose.runtime.DisposableEffect(copyKey) { onDispose { LocalDownloadsCopyRuns.forget(copyKey) } }
    fun copySingle(doing: String, copy: (LocalTorrentEngine, () -> Boolean) -> LocalSingleLibraryMediaStoreCopy.Result) {
        fun result(state: LocalSingleLibraryMediaStoreCopy.State, message: String) =
            LocalDownloadsCopyRuns.Outcome(single = LocalSingleLibraryMediaStoreCopy.Result(state, message))
        LocalDownloadsCopyRuns.begin(context, copyKey, doing,
            stopped = result(LocalSingleLibraryMediaStoreCopy.State.BLOCKED, tr("local_library_copy.stopped_before_the_copy_began_nothing_was",
                "Stopped before the copy began. Nothing was copied.")),
            failed = result(LocalSingleLibraryMediaStoreCopy.State.NEEDS_ATTENTION,
                tr("local_library_copy.could_not_confirm_the_downloads_copy_no",
                    "Could not confirm the Downloads copy; no automatic deletion or retry occurred."))) { _, cancelled ->
            val engine = reviewedEngine()
            if (engine == null) result(LocalSingleLibraryMediaStoreCopy.State.BLOCKED,
                tr("local_library_copy.the_local_transfer_engine_is_unavailable_no",
                    "The local transfer engine is unavailable; no copy was attempted."))
            else LocalDownloadsCopyRuns.Outcome(single = copy(engine, cancelled))
        }
    }
    var plexReview by remember {
        mutableStateOf<LocalSingleLibraryMediaStoreCopy.PlexReview?>(null)
    }
    var plexNotice by remember {
        mutableStateOf<String?>(null)
    }
    KeepScreenOnWhile(reviewing)
    androidx.compose.material3.Card {
        androidx.compose.foundation.layout.Column(
            androidx.compose.ui.Modifier.padding(16.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
        ) {
            Text(tr("local_library_copy.copy_finished_files", "Copy finished files"), style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            Text(tr("local_library_copy.save_finished_files_as_new_documents_in",
                "Save finished files as new documents in Downloads/Chunks Exports. Where Downloads would not keep a name or type, you " +
                "see the plain name first. Files in subfolders go into the same folder. Originals keep seeding. A copy continues when " +
                "you leave this screen, with a notification while it runs. For a whole large download, Deliver when finished can use " +
                "a folder on this device and continues after a restart."))
            Button(
                onClick = {
                    copySingle(tr("local_library_copy.checking_and_saving_the_file", "Checking and saving the file")) { engine, cancelled ->
                        LocalSingleLibraryMediaStoreCopy.copyNew(context, engine, transfer.infoHash,
                            expectedNativeReviewToken = transfer.nativeReviewToken, cancelled = cancelled)
                    }
                },
                enabled = !busy && batchReview == null && plexReview == null && outcome == null &&
                    (batchOutcome == null || batchOutcome?.state == LocalMultiLibraryMediaStoreCopy.State.BLOCKED),
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) tr("local_library_copy.checking_completed_file", "Checking completed file…") else tr("local_library_copy.copy_single_file_to_downloads",
                "Copy single file to Downloads")) }
            batchReview?.let { review ->
                LocalDownloadsCopyDialog.Dialog(review.source, review.names, dismiss = { batchReview = null }) { skipped, plex ->
                    if (busy || batchReview !== review) return@Dialog
                    batchReview = null
                    fun result(state: LocalMultiLibraryMediaStoreCopy.State, message: String) =
                        LocalDownloadsCopyRuns.Outcome(batch = LocalMultiLibraryMediaStoreCopy.Result(state, message))
                    LocalDownloadsCopyRuns.begin(context, copyKey, tr("local_library_copy.checking_the_selected_files",
                        "Checking the selected files"),
                        stopped = result(LocalMultiLibraryMediaStoreCopy.State.BLOCKED, tr("local_library_copy.stopped_before_the_copy_began_nothing_was",
                            "Stopped before the copy began. Nothing was copied.")),
                        failed = result(LocalMultiLibraryMediaStoreCopy.State.NEEDS_ATTENTION,
                            tr("common.check_downloads_and_the_saved_batch_record",
                                "Check Downloads and the saved batch record to confirm which copies were created."))) { progress, cancelled ->
                        val engine = reviewedEngine()
                        if (engine == null) result(LocalMultiLibraryMediaStoreCopy.State.BLOCKED, tr("local_library_copy.the_local_transfer_engine_is_unavailable",
                            "The local transfer engine is unavailable."))
                        else LocalDownloadsCopyRuns.Outcome(batch = LocalMultiLibraryMediaStoreCopy.copyReviewed(context, engine,
                            review.copy(plex = plex), skipped, progress, cancelled))
                    }
                }
            }
            Button(
                onClick = {
                    if (busy || batchReview != null) return@Button
                    reviewing = true
                    LocalDownloadsCopyRuns.forget(copyKey)
                    scope.launch {
                        batchReview = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            reviewedEngine()?.let {
                                LocalMultiLibraryMediaStoreCopy.review(it, transfer.infoHash, transfer.nativeReviewToken,
                                    flatten = true)
                            }
                        }
                        if (batchReview == null) {
                            LocalDownloadsCopyRuns.outcomes[copyKey] = LocalDownloadsCopyRuns.Outcome(batch = LocalMultiLibraryMediaStoreCopy.Result(
                                LocalMultiLibraryMediaStoreCopy.State.BLOCKED,
                                tr("local_library_copy.could_not_confirm_2_to_1_000",
                                    "Could not confirm 2 to 1,000 completed files of this transfer. Nothing was copied.")))
                        }
                        reviewing = false
                    }
                },
                enabled = !busy && batchReview == null && plexReview == null && batchOutcome == null &&
                    (outcome == null || outcome?.state == LocalSingleLibraryMediaStoreCopy.State.BLOCKED),
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) tr("local_library_copy.checking_completed_files", "Checking completed files…") else tr("local_library_copy.copy_multiple_files_to_downloads",
                "Copy multiple files to Downloads")) }
            run?.let { now ->
                Text(if (now.stopping) tr("common.stopping", "Stopping…") else "${now.doing}…")
                OutlinedButton(onClick = { LocalDownloadsCopyRuns.stop(copyKey) }, enabled = !now.stopping,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.stop_copying", "Stop copying")) }
            }
            Text(tr("local_library_copy.multiple_file_copies_are_independent_if_a",
                "Multiple-file copies are independent: if a later file fails, earlier verified copies remain and an uncertain file " +
                "needs review."))
            val reviewed = plexReview
            if (reviewed != null) {
                val details = tr("local_library_copy.source_file_suggested_copy_name_exact_bytes",
                    "Source file · {outputPath}\nSuggested copy name · {proposedName}\nExact bytes · {sizeBytes}",
                    reviewed.source.outputPath, reviewed.proposedName, reviewed.source.sizeBytes)
                val clipboard = rememberInformationClipboard(reviewed, sensitive = true) {
                    !busy && batchReview == null && plexReview === reviewed
                }
                SelectableInformation(clipboard) { Text(details) }
                Text(tr("local_library_copy.create_a_new_file_in_downloads_chunks",
                    "Create a new file in Downloads/Chunks Exports with a unique suffix. The original keeps seeding."))
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = {
                        if (busy || plexReview !== reviewed) return@OutlinedButton
                        plexReview = null
                        copySingle(tr("local_library_copy.checking_and_saving_the_file", "Checking and saving the file")) { engine, cancelled ->
                            LocalSingleLibraryMediaStoreCopy.copyReviewedPlex(context, engine, reviewed, cancelled)
                        }
                    }, enabled = !busy, modifier = place) { Text(tr("local_library_copy.create_named_downloads_copy",
                        "Create named Downloads copy")) }
                    OutlinedButton(onClick = { plexReview = null }, enabled = !busy,
                        modifier = place) { Text(tr("local_library_copy.cancel_name_review", "Cancel name review")) }
                }
            } else {
                OutlinedButton(onClick = {
                    if (busy) return@OutlinedButton
                    reviewing = true
                    plexNotice = null
                    LocalDownloadsCopyRuns.forget(copyKey)
                    scope.launch {
                        try {
                            plexReview = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                reviewedEngine()?.let { LocalSingleLibraryMediaStoreCopy.reviewPlexCopy(it, transfer) }
                            }
                            if (plexReview == null) plexNotice = tr("local_library_copy.a_suggested_downloads_name_is_unavailable_for",
                                "A suggested Downloads name is unavailable for this transfer. This review supports one completed " +
                                "wanted MP4 or MKV file.")
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            plexNotice = tr("local_library_copy.the_current_media_file_could_not_be",
                                "The current media file could not be checked.")
                        } finally {
                            reviewing = false
                        }
                    }
                }, enabled = !busy && batchReview == null && (outcome == null || outcome?.state == LocalSingleLibraryMediaStoreCopy.State.BLOCKED) &&
                    (batchOutcome == null || batchOutcome?.state == LocalMultiLibraryMediaStoreCopy.State.BLOCKED),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_library_copy.review_a_copy_with_a_suggested_plex",
                        "Review a copy with a suggested Plex name")) }
            }
            plexNotice?.let { Text(it, style = androidx.compose.material3.MaterialTheme.typography.bodySmall) }
            batchOutcome?.let { result ->
                Text(tr("common.verified_files_not_confirmed",
                    "{resultMessage} Verified files: {publishedCount}. Not confirmed: {remaining}.",
                    result.message, result.published.size, result.remaining),
                    color = if (result.state == LocalMultiLibraryMediaStoreCopy.State.COPIED)
                        androidx.compose.material3.MaterialTheme.colorScheme.primary
                    else androidx.compose.material3.MaterialTheme.colorScheme.error,
                    modifier = androidx.compose.ui.Modifier.padding(top = 4.dp))
                val shown = LocalDownloadsCopyDialog.RESULTS_SHOWN
                result.skipped.take(shown).forEach { Text(tr("local_library_copy.skipped", "Skipped · {value}", it)) }
                if (result.skipped.size > shown) Text(tr("local_library_copy.more_skipped",
                    "{skippedCount} more skipped.",
                    result.skipped.size - shown))
                result.published.take(shown).forEach { Text(tr("common.created", "Created: {publishedName}", it.publishedName)) }
                if (result.published.size > shown) Text(tr("common.more_created_see_the_downloads_export_receipts",
                    "{publishedCount} more created. See the Downloads export receipts in Options.",
                    result.published.size - shown))
            }
            outcome?.let { result ->
                Text(result.message + (result.publishedName?.let { tr("common.name_2", " Name: {value}", it) } ?: ""),
                    color = if (result.state == LocalSingleLibraryMediaStoreCopy.State.COPIED)
                        androidx.compose.material3.MaterialTheme.colorScheme.primary
                    else androidx.compose.material3.MaterialTheme.colorScheme.error)
            }
            LocalWebDavDeliveryEntry(transfer, engineProvider, enabled = !busy)
        }
    }
}
