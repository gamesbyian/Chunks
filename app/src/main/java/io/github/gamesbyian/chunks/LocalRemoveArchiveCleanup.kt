package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O054 entry point beside Remove from this device: lists the transfer's complete archive sets, each
 * with the same checked, separately confirmed cleanup action as its archive review. Finding them
 * reads only the transfer's file lists; nothing is checked or deleted until the person asks.
 */
@Composable
internal fun LocalRemoveArchiveCleanup(infoHash: String, locked: Boolean, engine: () -> LocalDetailsPort?) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var reading by remember(infoHash) { mutableStateOf(false) }
    var found by remember(infoHash) { mutableStateOf<List<LocalArchiveSourceCleanup.Origin>?>(null) }
    val origins = found
    if (origins == null) {
        Text(tr("local_remove_archive_cleanup.archives_that_were_already_extracted_can_be",
            "Archives that were already extracted can be deleted on their own, keeping this transfer and its other files."),
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(
            onClick = {
                reading = true
                scope.launch {
                    found = try {
                        runInterruptible(Dispatchers.IO) { engine()?.let { cleanupOrigins(app, it, infoHash) } } ?: emptyList()
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        emptyList()
                    } finally { reading = false }
                }
            },
            enabled = !locked && !reading,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) { Text(if (reading) tr("local_remove_archive_cleanup.finding_archives", "Finding archives…") else tr("local_remove_archive_cleanup.find_archives_to_delete_after_extraction",
            "Find archives to delete after extraction")) }
    } else if (origins.isEmpty()) {
        Text(tr("local_remove_archive_cleanup.this_transfer_has_no_complete_archive_set",
            "This transfer has no complete archive set that can be checked for deletion after extraction."),
            style = MaterialTheme.typography.bodySmall)
    } else {
        origins.forEach { origin ->
            key(origin) {
                Text(cleanupOriginLabel(origin), style = MaterialTheme.typography.bodyMedium)
                LocalArchiveSourceCleanupAction(origin, engine)
            }
        }
    }
}

/** Deletions that did not finish, then the same sets each archive review offers cleanup for. */
internal fun cleanupOrigins(context: android.content.Context, port: LocalDetailsPort, infoHash: String):
    List<LocalArchiveSourceCleanup.Origin> {
    val interrupted = port.interruptedArchiveCleanups(context, infoHash)
    val unfinished = interrupted.flatMap { origin -> origin.record.volumes.map { it.index } }.toSet()
    val rar = port.archiveReview(infoHash)?.let { review ->
        review.candidates.filter {
            it.form != RarVolumeCandidates.Form.MIXED && it.allListedComplete &&
                !it.ambiguous && it.missingCount == 0 && it.volumes.none { volume -> volume.file.index in unfinished }
        }.map { LocalArchiveSourceCleanup.Origin.Rar(review, it) }
    }.orEmpty()
    val zip = port.zipReview(infoHash)?.let { review ->
        review.zips.filter { LocalZipTransferExtraction.complete(it) && it.index !in unfinished }.map { LocalArchiveSourceCleanup.Origin.Zip(review, it) } +
            LocalArchiveRoot.splitZips(review).filter { it.ready() && it.files.none { file -> file.index in unfinished } }
                .map { LocalArchiveSourceCleanup.Origin.SplitZip(it) }
    }.orEmpty()
    val sevenZip = port.sevenZipReview(infoHash)?.let { review ->
        review.groups.filter { it.canExtract && it.files.none { file -> file.index in unfinished } }.map { LocalArchiveSourceCleanup.Origin.SevenZip(review, it) }
    }.orEmpty()
    return interrupted + rar + zip + sevenZip
}

internal fun cleanupOriginLabel(origin: LocalArchiveSourceCleanup.Origin): String = when (origin) {
    is LocalArchiveSourceCleanup.Origin.Rar -> tr("local_remove_archive_cleanup.rar",
        "RAR · {path}",
        origin.candidate.volumes.first().file.path)
    is LocalArchiveSourceCleanup.Origin.Zip -> tr("local_remove_archive_cleanup.zip", "ZIP · {path}", origin.file.path)
    is LocalArchiveSourceCleanup.Origin.SplitZip -> tr("local_remove_archive_cleanup.split_zip",
        "Split ZIP · {path}",
        origin.root.files.last().path)
    is LocalArchiveSourceCleanup.Origin.SevenZip -> tr("local_remove_archive_cleanup.7z", "7z · {path}", origin.group.files.first().path)
    is LocalArchiveSourceCleanup.Origin.Interrupted -> tr("local_remove_archive_cleanup.unfinished_deletion",
        "Unfinished deletion · {path}",
        origin.record.volumes.first().path)
}
