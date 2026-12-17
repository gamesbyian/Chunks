package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * O054 entry point beside Remove from this device: lists the transfer's complete archive sets, each
 * with the same checked, separately confirmed cleanup action as its archive review. Finding them
 * reads only the transfer's file lists; nothing is checked or deleted until the person asks.
 */
@Composable
internal fun LocalRemoveArchiveCleanup(infoHash: String, locked: Boolean, engine: () -> LocalDetailsPort?) {
    val scope = rememberCoroutineScope()
    var reading by remember(infoHash) { mutableStateOf(false) }
    var found by remember(infoHash) { mutableStateOf<List<LocalArchiveSourceCleanup.Origin>?>(null) }
    val origins = found
    if (origins == null) {
        Text("Archives that were already extracted can be deleted on their own, keeping this transfer and its other files.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(
            onClick = {
                reading = true
                scope.launch {
                    found = try {
                        runInterruptible(Dispatchers.IO) { engine()?.let { cleanupOrigins(it, infoHash) } } ?: emptyList()
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        emptyList()
                    } finally { reading = false }
                }
            },
            enabled = !locked && !reading,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) { Text(if (reading) "Finding archives…" else "Find archives to delete after extraction") }
    } else if (origins.isEmpty()) {
        Text("This transfer has no complete archive set that can be checked for deletion after extraction.",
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

/** The same sets each archive review offers cleanup for. */
internal fun cleanupOrigins(port: LocalDetailsPort, infoHash: String): List<LocalArchiveSourceCleanup.Origin> {
    val rar = port.archiveReview(infoHash)?.let { review ->
        if (review.full != null) emptyList() else review.candidates.filter {
            it.form != RarVolumeCandidates.Form.MIXED && it.volumes.size >= 2 && it.allListedComplete &&
                !it.ambiguous && it.missingCount == 0
        }.map { LocalArchiveSourceCleanup.Origin.Rar(review, it) }
    }.orEmpty()
    val zip = port.zipReview(infoHash)?.let { review ->
        review.zips.filter(LocalZipTransferExtraction::complete).map { LocalArchiveSourceCleanup.Origin.Zip(review, it) }
    }.orEmpty()
    val sevenZip = port.sevenZipReview(infoHash)?.let { review ->
        if (review.full != null) emptyList()
        else review.groups.filter { it.canExtract }.map { LocalArchiveSourceCleanup.Origin.SevenZip(review, it) }
    }.orEmpty()
    return rar + zip + sevenZip
}

internal fun cleanupOriginLabel(origin: LocalArchiveSourceCleanup.Origin): String = when (origin) {
    is LocalArchiveSourceCleanup.Origin.Rar -> "RAR · " + origin.candidate.volumes.first().file.path
    is LocalArchiveSourceCleanup.Origin.Zip -> "ZIP · " + origin.file.path
    is LocalArchiveSourceCleanup.Origin.SevenZip -> "7z · " + origin.group.files.first().path
}
