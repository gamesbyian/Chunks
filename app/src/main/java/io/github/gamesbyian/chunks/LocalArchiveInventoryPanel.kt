package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.RarVolumeStructure
import io.github.gamesbyian.chunks.model.Units
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Exact Local archive review and explicitly approved output actions. */
@Composable
internal fun LocalArchiveInventoryPanel(
    infoHash: String,
    copyOwner: DetailCopyOwner? = null,
    expected: UnifiedTransferObservation?,
    engine: () -> LocalDetailsPort?
) {
    val app = LocalContext.current.applicationContext
    var expanded by remember(infoHash) { mutableStateOf(false) }
    var busy by remember(infoHash) { mutableStateOf(false) }
    var review by remember(infoHash) { mutableStateOf<LocalArchiveInventory.Review?>(null) }
    var failed by remember(infoHash) { mutableStateOf(false) }
    var group by remember(infoHash) { mutableStateOf(0) }
    var page by remember(infoHash) { mutableStateOf(0) }
    var structure by remember(infoHash, review, group) { mutableStateOf<RarVolumeStructure?>(null) }
    var inspecting by remember(infoHash) { mutableStateOf(false) }
    var exactBytes by remember(infoHash, review, group) { mutableStateOf<Long?>(null) }
    var exactAttempted by remember(infoHash, review, group) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun read() {
        if (busy || inspecting) return
        expanded = true
        busy = true
        failed = false
        review = null
        group = 0
        page = 0
        scope.launch {
            try {
                review = withContext(Dispatchers.IO) { engine()?.archiveReview(infoHash) }
                    ?.takeIf { matchesFileOwner(expected, it.infoHash, it.nativeToken, it.savePath, it.full) }
                failed = review == null
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            if (expanded) { expanded = false; review = null; failed = false }
            else read()
        }, enabled = !busy && !inspecting, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            GlyphLabel(R.drawable.chunks_glyph_archive, if (expanded) "Hide RAR volume review" else "Review RAR archive volumes…")
        }
        if (!expanded) return@Column
        Text("Filename candidates and native hash-verified piece counts. Header review checks the selected group for volume order and an end marker. Archive identity and decoded data integrity require separate proof.",
            style = MaterialTheme.typography.bodySmall)
        if (busy) Text("Reading the transfer inventory…")
        if (failed) Text("A complete current file inventory could not be confirmed.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        review?.let { shown ->
            val candidates = shown.candidates
            Text("At last review: " + candidates.size + " RAR filename groups" +
                if (!shown.allFilesVerified) "; some torrent files are not fully verified." else "; all listed torrent files report verified pieces.",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (candidates.isEmpty()) Text("No supported RAR volume names found.")
            candidates.getOrNull(group)?.let { candidate ->
                Text("Group " + (group + 1) + " of " + candidates.size,
                    style = MaterialTheme.typography.titleSmall)
                Text(boldLeaf(listOf(candidate.folder, candidate.stem).filter { it.isNotEmpty() }.joinToString("/")))
                Text(when (candidate.form) {
                    RarVolumeCandidates.Form.MODERN -> "Modern numbered RAR names"
                    RarVolumeCandidates.Form.LEGACY_OR_SINGLE -> "Single or legacy-numbered RAR names"
                    RarVolumeCandidates.Form.MIXED -> "Mixed RAR naming conventions"
                })
                if (candidate.ambiguous) Text("Ambiguous names or duplicate volume numbers. No set confirmed.",
                    color = MaterialTheme.colorScheme.error)
                if (candidate.missingCount > 0) Text(
                    "Missing volume number " + candidate.firstMissing + " (" +
                        candidate.missingCount + (if (candidate.missingCount == 1) " gap" else " gaps") + " in listed numbering).",
                    color = MaterialTheme.colorScheme.error)
                Text(candidate.listedCompleteCount.toString() + " of " + candidate.volumes.size +
                    " listed files report all pieces verified.")
                if (candidate.allListedComplete && !candidate.ambiguous && candidate.missingCount == 0)
                    Text("All listed volumes report verified pieces; durable disk bytes, the final volume and archive integrity are unknown.")
                if (LocalArchiveInventory.canInspectHeaders(candidate)) {
                    OutlinedButton(onClick = {
                        inspecting = true
                        structure = null
                        scope.launch {
                            try {
                                structure = runInterruptible(Dispatchers.IO) {
                                    engine()?.inspectArchiveHeaders(shown, candidate) ?: RarVolumeStructure.UNCONFIRMED
                                }
                            } finally {
                                inspecting = false
                            }
                        }
                    }, enabled = !inspecting, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        GlyphLabel(R.drawable.chunks_glyph_scan, "Inspect this group’s volume headers")
                    }
                    val headerStatus = when (structure) {
                        RarVolumeStructure.TERMINAL_CHAIN ->
                            "Volume headers agree on order and a final volume. Archive identity and integrity are unknown."
                        RarVolumeStructure.MORE_VOLUMES_REQUIRED -> "The last listed volume expects another volume."
                        RarVolumeStructure.NUMBERS_UNCONFIRMED -> "A final-volume header was found, but some volume numbers are unconfirmed."
                        RarVolumeStructure.INCONSISTENT -> "The listed volume headers disagree on format, order or split boundaries."
                        RarVolumeStructure.ENCRYPTED_HEADERS -> "Headers are encrypted. Manual review needs a password."
                        RarVolumeStructure.ENCRYPTED_ENTRIES ->
                            "The archive contains encrypted entries. Manual review needs a password."
                        RarVolumeStructure.UNCONFIRMED -> "Volume headers could not be confirmed from the verified files."
                        null -> if (inspecting) "Inspecting volume headers…" else null
                    }
                    if (headerStatus != null) Text(headerStatus,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                if (LocalArchiveInventory.canStageExactBytes(candidate) || LocalArchiveInventory.canPinExactBytes(candidate)) {
                    OutlinedButton(onClick = {
                        inspecting = true
                        exactAttempted = false
                        exactBytes = null
                        scope.launch {
                            try {
                                exactBytes = runInterruptible(Dispatchers.IO) {
                                    engine()?.reviewExactArchiveBytes(shown, candidate, app.cacheDir)
                                }
                                exactAttempted = true
                            } finally { inspecting = false }
                        }
                    }, enabled = !inspecting, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        GlyphLabel(R.drawable.chunks_glyph_refresh, "Recheck exact archive source bytes")
                    }
                    Text("Checks every volume against the torrent's piece hashes, including shared piece boundaries. Groups up to 128 MiB are copied to temporary app storage; larger completed groups are read in place.",
                        style = MaterialTheme.typography.bodySmall)
                    if (exactAttempted) Text(exactBytes?.let {
                        "At last review: $it archive bytes matched torrent piece hashes. Decoded integrity is unknown."
                    } ?: "Exact source bytes could not be confirmed within this review’s limits.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (candidate.form != RarVolumeCandidates.Form.MIXED) {
                        androidx.compose.runtime.key(shown.nativeToken, candidate) {
                            LocalArchiveTransferActions(shown, candidate, engine, copyOwner,
                                encrypted = structure == RarVolumeStructure.ENCRYPTED_ENTRIES ||
                                    structure == RarVolumeStructure.ENCRYPTED_HEADERS)
                            LocalArchiveSourceCleanupAction(shown, candidate, engine)
                        }
                    }
                }
                val lastPage = (candidate.volumes.size - 1) / 8
                Text("Volumes " + (page * 8 + 1) + "–" +
                    minOf((page + 1) * 8, candidate.volumes.size) + " of " + candidate.volumes.size)
                val displayed = candidate.volumes.drop(page * 8).take(8)
                val reviewedGroup = group
                val reviewedPage = page
                val volumeCopy = copyOwner?.let { owner ->
                    DetailCopyOwner(listOf(owner.generation, shown.nativeToken, reviewedGroup, reviewedPage)) {
                        expanded && review === shown && group == reviewedGroup && page == reviewedPage &&
                            !busy && !inspecting && owner.current() && runCatching {
                                engine()?.status(infoHash)?.let { status ->
                                    status.verifiedV2Identity == shown.full && status.nativeReviewToken == shown.nativeToken && status.savePath == shown.savePath
                                } == true
                            }.getOrDefault(false)
                    }
                }
                SelectableDetailText(volumeCopy, displayed) {
                    Column {
                        displayed.forEach { volume ->
                            val file = volume.file
                            Text(file.path.substringAfterLast('/') + " · " + Units.bytes(file.doneBytes) +
                                " of " + Units.bytes(file.sizeBytes) + " verified" + if (!file.wanted) " · Skipped" else "",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.exactValues { bytes("Verified", file.doneBytes); bytes("Size", file.sizeBytes) })
                        }
                    }
                }
                CopyDetailValue(volumeCopy, "Copy displayed RAR volume names",
                    displayed.joinToString("\n") { it.file.path.substringAfterLast('/') })
                if (lastPage > 0) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { page-- }, enabled = page > 0,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Previous volumes") }
                    OutlinedButton(onClick = { page++ }, enabled = page < lastPage,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Next volumes") }
                }
                if (candidates.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { group--; page = 0 }, enabled = group > 0 && !inspecting,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Previous group") }
                    OutlinedButton(onClick = { group++; page = 0 }, enabled = group < candidates.lastIndex && !inspecting,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Next group") }
                }
            }
        }
        OutlinedButton(onClick = ::read, enabled = !busy && !inspecting,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh RAR volume review") }
    }
}
