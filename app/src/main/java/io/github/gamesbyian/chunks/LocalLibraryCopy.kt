package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
 * Ask for one extra row to distinguish exactly 10,000 files from 10,001+.
 */
internal object LocalLibraryCopySelection {
    const val MAX_FILES = 10_000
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
            val complete = downloads && wanted.size == scanned.size && scanned.size in 2..8 &&
                engine.readFilePriorities(transfer.infoHash, 8)?.let { exact ->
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
    androidx.compose.material3.Card {
        androidx.compose.foundation.layout.Column(
            androidx.compose.ui.Modifier.padding(16.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
        ) {
            Text("Copy finished files", style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            Text("Save up to 8 completed wanted .txt, .json, .bin, .torrent or .chunksnap files as new documents in Downloads/Chunks Exports. Batches also support .mp4, .mkv, .srt and .vtt. Total limit is 64 MiB. For verified v2 and hybrid batches, files in subfolders can be copied into one folder when their names are distinct. Originals keep seeding.")
            androidx.compose.material3.Button(
                onClick = {
                    busy = true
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
                                    cancelled = { copyJob?.isActive == false })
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
                        busy = false
                    }
                },
                enabled = !busy && batchReview == null && plexReview == null && outcome == null &&
                    (batchOutcome == null || batchOutcome?.state == LocalMultiLibraryMediaStoreCopy.State.BLOCKED),
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) "Checking completed file…" else "Copy single file to Downloads") }
            batchReview?.let { review ->
                BatchDownloadsDialog(review, dismiss = { batchReview = null }) { skipped, plex ->
                    if (busy || batchReview !== review) return@BatchDownloadsDialog
                    busy = true
                    batchReview = null
                    scope.launch {
                        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val engine = reviewedEngine()
                            if (engine == null) LocalMultiLibraryMediaStoreCopy.Result(
                                LocalMultiLibraryMediaStoreCopy.State.BLOCKED, "The local transfer engine is unavailable.")
                            else {
                                val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                                LocalMultiLibraryMediaStoreCopy.copyReviewed(context, engine, review.copy(plex = plex), skipped) {
                                    job?.isActive == false
                                }
                            }
                        }
                        batchOutcome = result
                        onBatchResult?.invoke(result)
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
                                    flatten = transfer.verifiedV2Identity != null)
                            }
                        }
                        if (batchReview == null) {
                            batchOutcome = LocalMultiLibraryMediaStoreCopy.Result(
                                LocalMultiLibraryMediaStoreCopy.State.BLOCKED,
                                "Could not confirm 2–8 supported completed files with distinct names within 64 MiB. Nothing was copied.")
                            batchOutcome?.let { onBatchResult?.invoke(it) }
                        }
                        busy = false
                    }
                },
                enabled = !busy && batchReview == null && plexReview == null && batchOutcome == null &&
                    (outcome == null || outcome?.state == LocalSingleLibraryMediaStoreCopy.State.BLOCKED),
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) "Checking completed files…" else "Copy multiple files to Downloads") }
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
                                "This review supports one completed wanted MP4 or MKV file up to 64 MiB."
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
                result.skipped.forEach { Text("Skipped · $it") }
                result.published.forEach { Text("Created: " + it.publishedName) }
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

@Composable
private fun BatchDownloadsDialog(
    review: LocalMultiLibraryMediaStoreCopy.Review,
    dismiss: () -> Unit,
    confirm: (Set<String>, Boolean) -> Unit
) {
    var skipped by remember(review) { mutableStateOf(emptySet<String>()) }
    val shownSkipped = skipped
    val count = review.source.files.size - shownSkipped.size
    val proposed = remember(review, shownSkipped) {
        if (!review.source.allWanted) null else LocalMultiLibraryMediaStoreCopy.plexNames(review.source.sourceRoot.name, review.source.files.map { it.outputPath }.filterNot { it in shownSkipped }, review.source.files.map { it.outputPath })
    }
    var plex by remember(review, shownSkipped) { mutableStateOf(false) }
    val shownPlex = plex
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Keep both or skip files") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Checked files get unique names in Downloads/Chunks Exports. Uncheck a file to skip it. Existing files stay unchanged.")
                if (review.source.files.any { '/' in it.outputPath }) {
                    Text("All copies go into one folder. Subfolders are omitted. Review each source path and proposed name below.")
                }
                if (proposed != null) {
                    Text("Subtitle tags such as .en and .eng.forced follow the shared suffix.")
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(shownPlex, role = Role.Checkbox) { plex = it },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = shownPlex, onCheckedChange = null)
                        Text("Use Plex names and a shared unique suffix for matching videos and subtitles")
                    }
                }
                review.source.files.forEach { file ->
                    val name = file.outputPath
                    val include = name !in shownSkipped
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(include, role = Role.Checkbox) { checked ->
                            skipped = if (checked) skipped - name else skipped + name
                        }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = include, onCheckedChange = null)
                        val label = if (shownPlex && include) "$name\nCopy as ${proposed?.get(name)} with the shared suffix"
                            else if ('/' in name) "$name\nCopy as ${name.substringAfterLast('/')} with a unique suffix" else name
                        Text(label, Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = {
                if (skipped == shownSkipped && plex == shownPlex) confirm(shownSkipped, shownPlex)
            }, enabled = count > 0, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Copy selected ($count)")
            }
        },
        dismissButton = { OutlinedButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } }
    )
}
