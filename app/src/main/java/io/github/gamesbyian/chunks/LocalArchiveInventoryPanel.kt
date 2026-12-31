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
import io.github.gamesbyian.chunks.l10n.tr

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
            GlyphLabel(R.drawable.chunks_glyph_archive, if (expanded) tr("local_archive_inventory_panel.hide_rar_volume_review",
                "Hide RAR volume review") else tr("local_archive_inventory_panel.review_rar_archive_volumes",
                "Review RAR archive volumes…"))
        }
        if (!expanded) return@Column
        Text(tr("local_archive_inventory_panel.filename_candidates_and_native_hash_verified_piece",
            "Filename candidates and native hash-verified piece counts. Header review checks the selected group for volume order and " +
            "an end marker. Archive identity and decoded data integrity require separate proof."),
            style = MaterialTheme.typography.bodySmall)
        if (busy) Text(tr("common.reading_the_transfer_inventory", "Reading the transfer inventory…"))
        if (failed) Text(tr("local_archive_inventory_panel.a_complete_current_file_inventory_could_not",
            "A complete current file inventory could not be confirmed."),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        review?.let { shown ->
            val candidates = shown.candidates
            Text(tr("local_archive_inventory_panel.at_last_review_rar_filename_groups_some",
                "At last review: {candidatesCount} RAR filename groups{allFilesVerified, select, yes {; some torrent files are not " +
                "fully verified.} other {; all listed torrent files report verified pieces.}}",
                candidates.size, !shown.allFilesVerified),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (candidates.isEmpty()) Text(tr("local_archive_inventory_panel.no_supported_rar_volume_names_found",
                "No supported RAR volume names found."))
            candidates.getOrNull(group)?.let { candidate ->
                Text(tr("local_archive_inventory_panel.group_of", "Group {group} of {candidatesCount}", (group + 1), candidates.size),
                    style = MaterialTheme.typography.titleSmall)
                Text(boldLeaf(listOf(candidate.folder, candidate.stem).filter { it.isNotEmpty() }.joinToString("/")))
                Text(when (candidate.form) {
                    RarVolumeCandidates.Form.MODERN -> tr("local_archive_inventory_panel.modern_numbered_rar_names",
                        "Modern numbered RAR names")
                    RarVolumeCandidates.Form.LEGACY_OR_SINGLE -> tr("local_archive_inventory_panel.single_or_legacy_numbered_rar_names",
                        "Single or legacy-numbered RAR names")
                    RarVolumeCandidates.Form.MIXED -> tr("local_archive_inventory_panel.mixed_rar_naming_conventions",
                        "Mixed RAR naming conventions")
                })
                if (candidate.ambiguous) Text(tr("local_archive_inventory_panel.ambiguous_names_or_duplicate_volume_numbers_no",
                    "Ambiguous names or duplicate volume numbers. No set confirmed."),
                    color = MaterialTheme.colorScheme.error)
                if (candidate.missingCount > 0) Text(
                    tr("local_archive_inventory_panel.missing_volume_number_gap_in_listed_numbering",
                        "Missing volume number {firstMissing} ({missingCount}{missingCount, plural, one { gap} other { gaps}} in " +
                        "listed numbering).",
                        candidate.firstMissing, candidate.missingCount),
                    color = MaterialTheme.colorScheme.error)
                Text(tr("local_archive_inventory_panel.of_listed_files_report_all_pieces_verified",
                    "{listedCompleteCount} of {volumesCount} listed files report all pieces verified.",
                    candidate.listedCompleteCount.toString(), candidate.volumes.size))
                if (candidate.allListedComplete && !candidate.ambiguous && candidate.missingCount == 0)
                    Text(tr("local_archive_inventory_panel.all_listed_volumes_report_verified_pieces_durable",
                        "All listed volumes report verified pieces; durable disk bytes, the final volume and archive integrity are " +
                        "unknown."))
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
                        GlyphLabel(R.drawable.chunks_glyph_scan, tr("local_archive_inventory_panel.inspect_this_groups_volume_headers",
                            "Inspect this group’s volume headers"))
                    }
                    val headerStatus = when (structure) {
                        RarVolumeStructure.TERMINAL_CHAIN ->
                            tr("local_archive_inventory_panel.volume_headers_agree_on_order_and_a",
                                "Volume headers agree on order and a final volume. Archive identity and integrity are unknown.")
                        RarVolumeStructure.MORE_VOLUMES_REQUIRED -> tr("local_archive_inventory_panel.the_last_listed_volume_expects_another_volume",
                            "The last listed volume expects another volume.")
                        RarVolumeStructure.NUMBERS_UNCONFIRMED -> tr("local_archive_inventory_panel.a_final_volume_header_was_found_but",
                            "A final-volume header was found, but some volume numbers are unconfirmed.")
                        RarVolumeStructure.INCONSISTENT -> tr("local_archive_inventory_panel.the_listed_volume_headers_disagree_on_format",
                            "The listed volume headers disagree on format, order or split boundaries.")
                        RarVolumeStructure.ENCRYPTED_HEADERS -> tr("local_archive_inventory_panel.headers_are_encrypted_manual_review_needs_a",
                            "Headers are encrypted. Manual review needs a password.")
                        RarVolumeStructure.ENCRYPTED_ENTRIES ->
                            tr("local_archive_inventory_panel.the_archive_contains_encrypted_entries_manual_review",
                                "The archive contains encrypted entries. Manual review needs a password.")
                        RarVolumeStructure.UNCONFIRMED -> tr("local_archive_inventory_panel.volume_headers_could_not_be_confirmed_from",
                            "Volume headers could not be confirmed from the verified files.")
                        null -> if (inspecting) tr("local_archive_inventory_panel.inspecting_volume_headers", "Inspecting volume headers…") else null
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
                        GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_archive_inventory_panel.recheck_exact_archive_source_bytes",
                            "Recheck exact archive source bytes"))
                    }
                    Text(tr("local_archive_inventory_panel.checks_every_volume_against_the_torrents_piece",
                        "Checks every volume against the torrent's piece hashes, including shared piece boundaries. Groups up to 128 " +
                        "MiB are copied to temporary app storage; larger completed groups are read in place."),
                        style = MaterialTheme.typography.bodySmall)
                    if (exactAttempted) Text(exactBytes?.let {
                        tr("local_archive_inventory_panel.at_last_review_archive_bytes_matched_torrent",
                            "At last review: {value} archive bytes matched torrent piece hashes. Decoded integrity is unknown.",
                            it)
                    } ?: tr("local_archive_inventory_panel.exact_source_bytes_could_not_be_confirmed",
                        "Exact source bytes could not be confirmed within this review’s limits."),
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
                Text(tr("local_archive_inventory_panel.volumes_of",
                    "Volumes {page}–{minOf} of {volumesCount}",
                    (page * 8 + 1), minOf((page + 1) * 8, candidate.volumes.size), candidate.volumes.size))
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
                            Text(tr("local_archive_inventory_panel.of_verified_skipped",
                                "{substringAfterLast} · {doneBytes} of {sizeBytes} verified{wanted, select, yes { · Skipped} other " +
                                "{}}",
                                file.path.substringAfterLast('/'), Units.bytes(file.doneBytes), Units.bytes(file.sizeBytes), !file.wanted),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.exactValues { bytes(tr("common.verified", "Verified"), file.doneBytes); bytes(tr("common.size", "Size"), file.sizeBytes) })
                        }
                    }
                }
                CopyDetailValue(volumeCopy, tr("local_archive_inventory_panel.copy_displayed_rar_volume_names",
                    "Copy displayed RAR volume names"),
                    displayed.joinToString("\n") { it.file.path.substringAfterLast('/') })
                if (lastPage > 0) ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = { page-- }, enabled = page > 0,
                        modifier = place) { Text(tr("local_archive_inventory_panel.previous_volumes", "Previous volumes")) }
                    OutlinedButton(onClick = { page++ }, enabled = page < lastPage,
                        modifier = place) { Text(tr("local_archive_inventory_panel.next_volumes", "Next volumes")) }
                }
                if (candidates.size > 1) ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(onClick = { group--; page = 0 }, enabled = group > 0 && !inspecting,
                        modifier = place) { Text(tr("local_archive_inventory_panel.previous_group", "Previous group")) }
                    OutlinedButton(onClick = { group++; page = 0 }, enabled = group < candidates.lastIndex && !inspecting,
                        modifier = place) { Text(tr("local_archive_inventory_panel.next_group", "Next group")) }
                }
            }
        }
        OutlinedButton(onClick = ::read, enabled = !busy && !inspecting,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_archive_inventory_panel.refresh_rar_volume_review",
                "Refresh RAR volume review")) }
    }
}
