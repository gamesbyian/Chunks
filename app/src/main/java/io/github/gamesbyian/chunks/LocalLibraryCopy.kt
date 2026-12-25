package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.OutlinedButton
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
import io.github.gamesbyian.chunks.model.LibraryCopyByteTotals
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import java.io.File

/**
 * The torrent engine intentionally bounds file enumeration. A published copy
 * must never infer "all wanted files are complete" from a truncated prefix.
 * Ask for one extra row to distinguish exactly 20,000 files from 20,001+.
 */
internal object LocalLibraryCopySelection {
    const val MAX_FILES = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_FILES
    const val PROBE_LIMIT = MAX_FILES + 1

    fun completeWanted(files: List<io.github.gamesbyian.chunks.engine.LocalTransferFile>):
        List<io.github.gamesbyian.chunks.engine.LocalTransferFile>? {
        if (files.size > MAX_FILES) return null
        return files.filter { it.wanted }.takeIf { wanted ->
            wanted.isNotEmpty() && wanted.all { it.sizeBytes >= 0L && it.doneBytes == it.sizeBytes }
        }
    }
}

/** The finished, wanted files of one transfer, laid out relative to a new library folder. */
internal class LocalLibraryCopySource(
    val sourceRoot: File, val files: List<LibraryCopyFile>, val proof: LocalLibraryPieceProof? = null,
    val allWanted: Boolean = false
) {
    val bytes: Long = requireNotNull(LibraryCopyByteTotals.checked(files)) {
        "A library copy cannot exceed the supported total file size"
    }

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
        fun of(engine: LocalTorrentEngine, transfer: LocalTransferStatus): LocalLibraryCopySource? =
            inventory(engine, transfer, downloads = false)

        fun forDownloads(engine: LocalTorrentEngine, transfer: LocalTransferStatus): LocalLibraryCopySource? =
            inventory(engine, transfer, downloads = true)

        private fun inventory(engine: LocalTorrentEngine, transfer: LocalTransferStatus,
                              downloads: Boolean): LocalLibraryCopySource? {
            // A 10,000-row response is ambiguous unless the 10,001st row is
            // probed. Fail closed if an extra row exists; never publish a
            // possibly incomplete multi-file collection.
            val scanned = engine.files(transfer.infoHash, LocalLibraryCopySelection.PROBE_LIMIT) ?: return null
            val wanted = LocalLibraryCopySelection.completeWanted(scanned) ?: return null
            val save = File(transfer.savePath)
            val top = wanted.map { it.path.substringBefore('/', "") }.distinct().singleOrNull()
            val nested = !top.isNullOrEmpty() && wanted.all { it.path.contains('/') }
            val root = if (nested) File(save, top!!) else save
            val selected = wanted.map {
                val relative = if (nested) it.path.substringAfter('/') else it.path
                LibraryCopyFile(File(root, relative), relative, it.sizeBytes)
            }
            if (LibraryCopyByteTotals.checked(selected) == null) return null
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
            return LocalLibraryCopySource(root, selected, proof, complete)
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
    var busy by remember {
        mutableStateOf(false)
    }
    var outcome by remember {
        mutableStateOf<LocalSingleLibraryMediaStoreCopy.Result?>(null)
    }
    var batchOutcome by remember {
        mutableStateOf<LocalMultiLibraryMediaStoreCopy.Result?>(null)
    }
    var plexReview by remember {
        mutableStateOf<LocalSingleLibraryMediaStoreCopy.PlexReview?>(null)
    }
    var plexNotice by remember {
        mutableStateOf<String?>(null)
    }
    var stopping by remember { mutableStateOf(false) }
    var copying by remember { mutableStateOf<String?>(null) }
    KeepScreenOnWhile(busy)
    androidx.compose.material3.Card {
        androidx.compose.foundation.layout.Column(
            androidx.compose.ui.Modifier.padding(16.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
        ) {
            Text("Copy finished files", style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            Text("Save finished files as new documents in Downloads/Chunks Exports. Where Downloads would not keep a name or type, you see the plain name first. " +
                "Files in subfolders go into the same folder. Originals keep seeding. Keep this screen open while files are copied. " +
                "For a whole large download, Deliver when finished can use a folder on this device and continues in the background.")
            androidx.compose.material3.Button(
                onClick = {
                    busy = true
                    stopping = false
                    copying = "Checking and saving the file"
                    batchOutcome = null
                    scope.launch {
                        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val engine = reviewedEngine()
                            if (engine == null) LocalSingleLibraryMediaStoreCopy.Result(
                                LocalSingleLibraryMediaStoreCopy.State.BLOCKED,
                                "The local transfer engine is unavailable; no copy was attempted.")
                            else try {
                                val copyJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                                LocalSingleLibraryMediaStoreCopy.copyNew(context, engine, transfer.infoHash,
                                    expectedNativeReviewToken = transfer.nativeReviewToken,
                                    cancelled = { stopping || copyJob?.isActive == false })
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                LocalSingleLibraryMediaStoreCopy.Result(
                                    LocalSingleLibraryMediaStoreCopy.State.NEEDS_ATTENTION,
                                    "Could not confirm the Downloads copy; no automatic deletion or retry occurred.")
                            }
                        }
                        outcome = result
                        onResult?.invoke(result)
                        copying = null
                        busy = false
                    }
                },
                enabled = !busy && batchReview == null && plexReview == null && outcome == null &&
                    (batchOutcome == null || batchOutcome?.state == LocalMultiLibraryMediaStoreCopy.State.BLOCKED),
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) "Checking completed file…" else "Copy single file to Downloads") }
            batchReview?.let { review ->
                LocalDownloadsCopyDialog.Dialog(review.source, review.names, dismiss = { batchReview = null }) { skipped, plex ->
                    if (busy || batchReview !== review) return@Dialog
                    busy = true
                    stopping = false
                    copying = "Checking the selected files"
                    batchReview = null
                    scope.launch {
                        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val engine = reviewedEngine()
                            if (engine == null) LocalMultiLibraryMediaStoreCopy.Result(
                                LocalMultiLibraryMediaStoreCopy.State.BLOCKED, "The local transfer engine is unavailable.")
                            else {
                                val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                                LocalMultiLibraryMediaStoreCopy.copyReviewed(context, engine, review.copy(plex = plex), skipped, { copying = it }) {
                                    stopping || job?.isActive == false
                                }
                            }
                        }
                        batchOutcome = result
                        onBatchResult?.invoke(result)
                        copying = null
                        busy = false
                    }
                }
            }
            androidx.compose.material3.Button(
                onClick = {
                    if (busy || batchReview != null) return@Button
                    busy = true
                    outcome = null
                    scope.launch {
                        batchReview = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            reviewedEngine()?.let {
                                LocalMultiLibraryMediaStoreCopy.review(it, transfer.infoHash, transfer.nativeReviewToken,
                                    flatten = true)
                            }
                        }
                        if (batchReview == null) {
                            batchOutcome = LocalMultiLibraryMediaStoreCopy.Result(
                                LocalMultiLibraryMediaStoreCopy.State.BLOCKED,
                                "Could not confirm 2 to 1,000 completed files of this transfer. Nothing was copied.")
                            batchOutcome?.let { onBatchResult?.invoke(it) }
                        }
                        busy = false
                    }
                },
                enabled = !busy && batchReview == null && plexReview == null && batchOutcome == null &&
                    (outcome == null || outcome?.state == LocalSingleLibraryMediaStoreCopy.State.BLOCKED),
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) "Checking completed files…" else "Copy multiple files to Downloads") }
            copying?.let { now ->
                Text(if (stopping) "Stopping…" else "$now…")
                OutlinedButton(onClick = { stopping = true }, enabled = !stopping,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Stop copying") }
            }
            Text("Multiple-file copies are independent: if a later file fails, earlier verified copies remain and an uncertain file needs review.")
            val reviewed = plexReview
            if (reviewed != null) {
                val details = "Source file · ${reviewed.source.outputPath}\n" +
                    "Suggested copy name · ${reviewed.proposedName}\n" +
                    "Exact bytes · ${reviewed.source.sizeBytes}"
                val clipboard = rememberInformationClipboard(reviewed, sensitive = true) {
                    !busy && batchReview == null && plexReview === reviewed
                }
                SelectableInformation(clipboard) { Text(details) }
                Text("Create a new file in Downloads/Chunks Exports with a unique suffix. The original keeps seeding.")
                OutlinedButton(onClick = {
                    if (busy || plexReview !== reviewed) return@OutlinedButton
                    plexReview = null
                    busy = true
                    scope.launch {
                        try {
                            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val engine = reviewedEngine() ?: return@withContext LocalSingleLibraryMediaStoreCopy.Result(
                                    LocalSingleLibraryMediaStoreCopy.State.BLOCKED,
                                    "The local transfer engine is unavailable. Try again when it is ready.")
                                val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                                try {
                                    LocalSingleLibraryMediaStoreCopy.copyReviewedPlex(context, engine, reviewed) {
                                        job?.isActive == false
                                    }
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    LocalSingleLibraryMediaStoreCopy.Result(LocalSingleLibraryMediaStoreCopy.State.NEEDS_ATTENTION,
                                        "The Downloads copy is unconfirmed. Review the saved operation record.")
                                }
                            }
                            outcome = result
                            onResult?.invoke(result)
                        } finally {
                            busy = false
                        }
                    }
                }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Create named Downloads copy") }
                OutlinedButton(onClick = { plexReview = null }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel name review") }
            } else {
                OutlinedButton(onClick = {
                    if (busy) return@OutlinedButton
                    busy = true
                    plexNotice = null
                    outcome = null
                    batchOutcome = null
                    scope.launch {
                        try {
                            plexReview = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                reviewedEngine()?.let { LocalSingleLibraryMediaStoreCopy.reviewPlexCopy(it, transfer) }
                            }
                            if (plexReview == null) plexNotice = "A suggested Downloads name is unavailable for this transfer. " +
                                "This review supports one completed wanted MP4 or MKV file."
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            plexNotice = "The current media file could not be checked."
                        } finally {
                            busy = false
                        }
                    }
                }, enabled = !busy && batchReview == null && (outcome == null || outcome?.state == LocalSingleLibraryMediaStoreCopy.State.BLOCKED) &&
                    (batchOutcome == null || batchOutcome?.state == LocalMultiLibraryMediaStoreCopy.State.BLOCKED),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review a copy with a suggested Plex name") }
            }
            plexNotice?.let { Text(it, style = androidx.compose.material3.MaterialTheme.typography.bodySmall) }
            batchOutcome?.let { result ->
                Text(result.message + " Verified files: " + result.published.size +
                    ". Not confirmed: " + result.remaining + ".",
                    color = if (result.state == LocalMultiLibraryMediaStoreCopy.State.COPIED)
                        androidx.compose.material3.MaterialTheme.colorScheme.primary
                    else androidx.compose.material3.MaterialTheme.colorScheme.error,
                    modifier = androidx.compose.ui.Modifier.padding(top = 4.dp))
                val shown = LocalDownloadsCopyDialog.RESULTS_SHOWN
                result.skipped.take(shown).forEach { Text("Skipped · $it") }
                if (result.skipped.size > shown) Text("${result.skipped.size - shown} more skipped.")
                result.published.take(shown).forEach { Text("Created: " + it.publishedName) }
                if (result.published.size > shown) Text("${result.published.size - shown} more created. See the Downloads export receipts in Options.")
            }
            outcome?.let { result ->
                Text(result.message + (result.publishedName?.let { " Name: " + it } ?: ""),
                    color = if (result.state == LocalSingleLibraryMediaStoreCopy.State.COPIED)
                        androidx.compose.material3.MaterialTheme.colorScheme.primary
                    else androidx.compose.material3.MaterialTheme.colorScheme.error)
            }
            LocalWebDavDeliveryEntry(transfer, engineProvider, enabled = !busy)
        }
    }
}
