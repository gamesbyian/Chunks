package io.github.gamesbyian.chunks

import androidx.compose.material3.Text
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
internal class LocalLibraryCopySource(val sourceRoot: File, val files: List<LibraryCopyFile>) {
    val bytes: Long = requireNotNull(LibraryCopyByteTotals.checked(files)) {
        "A library copy cannot exceed the supported total file size"
    }

    companion object {
        /**
         * Null unless every wanted file is complete. A multi-file torrent's own top
         * folder becomes the new folder, so its contents are not nested twice.
         */
        fun of(engine: LocalTorrentEngine, transfer: LocalTransferStatus): LocalLibraryCopySource? {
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
            return LocalLibraryCopySource(root, selected)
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
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var busy by androidx.compose.runtime.remember(transfer.infoHash, transfer.nativeReviewToken) {
        androidx.compose.runtime.mutableStateOf(false)
    }
    var outcome by androidx.compose.runtime.remember(transfer.infoHash, transfer.nativeReviewToken) {
        androidx.compose.runtime.mutableStateOf<LocalSingleLibraryMediaStoreCopy.Result?>(null)
    }
    var batchOutcome by androidx.compose.runtime.remember(transfer.infoHash, transfer.nativeReviewToken) {
        androidx.compose.runtime.mutableStateOf<LocalMultiLibraryMediaStoreCopy.Result?>(null)
    }
    var plexReview by androidx.compose.runtime.remember(transfer.infoHash, transfer.nativeReviewToken) {
        androidx.compose.runtime.mutableStateOf<LocalSingleLibraryMediaStoreCopy.PlexReview?>(null)
    }
    var plexNotice by androidx.compose.runtime.remember(transfer.infoHash, transfer.nativeReviewToken) {
        androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    androidx.compose.material3.Card {
        androidx.compose.foundation.layout.Column(
            androidx.compose.ui.Modifier.padding(16.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
        ) {
            Text("Copy finished files", style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            Text("Save up to 8 completed wanted .txt, .json, .bin, .torrent or .chunksnap files as new documents in Downloads/Chunks Exports. Files must be in one folder and total at most 64 MiB. Originals keep seeding.")
            androidx.compose.material3.Button(
                onClick = {
                    busy = true
                    batchOutcome = null
                    scope.launch {
                        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val engine = engineProvider()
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
                enabled = !busy && plexReview == null && outcome == null &&
                    (batchOutcome == null || batchOutcome?.state == LocalMultiLibraryMediaStoreCopy.State.BLOCKED),
                modifier = androidx.compose.ui.Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) "Checking completed file…" else "Copy single file to Downloads") }
            androidx.compose.material3.Button(
                onClick = {
                    busy = true
                    outcome = null
                    scope.launch {
                        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val engine = engineProvider()
                            if (engine == null) LocalMultiLibraryMediaStoreCopy.Result(
                                LocalMultiLibraryMediaStoreCopy.State.BLOCKED,
                                "The local transfer engine is unavailable; no copy was attempted.")
                            else try {
                                val copyJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                                LocalMultiLibraryMediaStoreCopy.copyNew(context, engine, transfer.infoHash,
                                    expectedNativeReviewToken = transfer.nativeReviewToken,
                                    cancelled = { copyJob?.isActive == false })
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                LocalMultiLibraryMediaStoreCopy.Result(
                                    LocalMultiLibraryMediaStoreCopy.State.NEEDS_ATTENTION,
                                    "The batch result is uncertain. Review saved operation records; no automatic cleanup or retry occurred.")
                            }
                        }
                        batchOutcome = result
                        onBatchResult?.invoke(result)
                        busy = false
                    }
                },
                enabled = !busy && plexReview == null && batchOutcome == null &&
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
                    !busy && plexReview === reviewed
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
                                val engine = engineProvider() ?: return@withContext LocalSingleLibraryMediaStoreCopy.Result(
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
                                engineProvider()?.let { LocalSingleLibraryMediaStoreCopy.reviewPlexCopy(it, transfer) }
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
                }, enabled = !busy && (outcome == null || outcome?.state == LocalSingleLibraryMediaStoreCopy.State.BLOCKED) &&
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
