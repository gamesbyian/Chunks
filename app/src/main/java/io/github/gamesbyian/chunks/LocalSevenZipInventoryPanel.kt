package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.TorrentIdentity
import android.content.Context

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalVerifiedFileInventory
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import io.github.gamesbyian.chunks.l10n.tr

/** Read-only 7z inspection from the exact current Local torrent and pieces. */
internal object LocalSevenZipInventory {
    data class Review(val hash: String, val token: String, val place: String, val groups: List<SevenZipVolumeReview.Group>,
                      val full: TorrentIdentity? = null)

    fun review(engine: LocalTorrentEngine, infoHash: String): Review? =
        LocalArchiveInventory.observe(engine, infoHash)?.let(::review)

    fun review(inventory: LocalVerifiedFileInventory): Review? {
        val groups = SevenZipVolumeReview.groups(inventory.files) ?: return null
        val status = inventory.status
        return Review(status.infoHash, status.nativeReviewToken, status.savePath, groups, status.verifiedV2Identity)
    }

    fun matches(engine: LocalTorrentEngine, reviewed: Review, candidate: SevenZipVolumeReview.Group): Boolean {
        val current = review(engine, reviewed.hash) ?: return false
        return current.full == reviewed.full && current.token == reviewed.token && current.place == reviewed.place && candidate in current.groups
    }

    fun verifyContents(
        context: Context, engine: LocalTorrentEngine, reviewed: Review, candidate: SevenZipVolumeReview.Group,
        password: CharArray, authorized: () -> Boolean
    ): List<LocalArchiveOutputManifest.Member>? {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        fun current() = !cancelled() && matches(engine, reviewed, candidate)
        if (candidate !in reviewed.groups || !candidate.canExtract || !current()) return null
        val staged = LocalArchiveInventory.captureFilesInputStage(engine, reviewed.hash, reviewed.token,
            reviewed.place, reviewed.full, candidate.files, context.cacheDir, ::cancelled, ::current) ?: return null
        return staged.use {
            val verified = it.withReadOnlyVolumes { volumes ->
                LocalSevenZipAndroidWorker.verify(context, volumes, password, ::cancelled)
            }
            verified?.takeIf { current() && staged.intact() }
        }
    }

    fun inspect(engine: LocalTorrentEngine, review: Review, candidate: SevenZipVolumeReview.Group): SevenZipVolumeReview.Header {
        val unconfirmed = SevenZipVolumeReview.Header.UNAVAILABLE
        if (candidate !in review.groups || !candidate.canInspect) return unconfirmed
        val snap = LocalArchiveInventory.captureVerifiedSmallGroup(engine, review.hash, review.token, review.place,
            candidate.files, review.full) ?: return unconfirmed
        return SevenZipVolumeReview.inspect(snap.sources())
    }
}

@Composable
internal fun LocalSevenZipInventoryPanel(infoHash: String, engine: () -> LocalDetailsPort?, copyOwner: DetailCopyOwner?,
                                         expected: UnifiedTransferObservation?) {
    var open by remember(infoHash) { mutableStateOf(false) }
    var busy by remember(infoHash) { mutableStateOf(false) }
    var review by remember(infoHash) { mutableStateOf<LocalSevenZipInventory.Review?>(null) }
    var group by remember(infoHash, review) { mutableStateOf(0) }
    var selection by remember(infoHash) { mutableStateOf(Any()) }
    var headers by remember(infoHash, review, selection) { mutableStateOf<SevenZipVolumeReview.Header?>(null) }
    val scope = rememberCoroutineScope()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (open) {
                open = false
                review = null
            } else {
                open = true
                busy = true
                scope.launch {
                    try {
                        review = runInterruptible(Dispatchers.IO) { engine()?.sevenZipReview(infoHash) }
                            ?.takeIf { matchesFileOwner(expected, it.hash, it.token, it.place, it.full) }
                    } finally {
                        busy = false
                    }
                }
            }
        }) { GlyphLabel(R.drawable.chunks_glyph_archive, if (open) tr("local_seven_zip_inventory_panel.hide_7z_archive_review",
            "Hide 7z archive review") else tr("local_seven_zip_inventory_panel.review_7z_archive_volumes",
            "Review 7z archive volumes…")) }
        val current = review
        if (!open) return@Column
        if (current == null) {
            Text(if (busy) tr("common.reading_the_transfer_inventory", "Reading the transfer inventory…") else tr("local_seven_zip_inventory_panel.could_not_confirm_a_bounded_complete_7z",
                "Could not confirm a bounded, complete 7z inventory."),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            return@Column
        }
        val candidate = current.groups.getOrNull(group)
        if (candidate == null) {
            Text(tr("local_seven_zip_inventory_panel.no_7z_archive_names_found", "No 7z archive names found."), style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        val reviewedSelection = selection
        val archiveOwner = copyOwner?.let { owner ->
            DetailCopyOwner(listOf(owner.generation, current.token, reviewedSelection)) {
                open && review === current && selection === reviewedSelection && owner.current()
            }
        }
        val clipboard = archiveOwner?.let { owner ->
            rememberInformationClipboard(owner.generation, sensitive = true, authorized = owner.current)
        }
        val archiveName = Modifier.testTag("chunks.local.7z.selected-archive")
        if (clipboard != null) {
            SelectableInformation(clipboard) {
                Text(candidate.path, style = MaterialTheme.typography.titleSmall, modifier = archiveName)
            }
            OutlinedButton(onClick = { clipboard.copy(candidate.path) },
                modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_copy, tr("local_seven_zip_inventory_panel.copy_archive_name",
                    "Copy archive name")) }
        } else Text(candidate.path, style = MaterialTheme.typography.titleSmall, modifier = archiveName)
        val volumes = tr("local_seven_zip_inventory_panel.verified_volume",
            "{filesCount} verified volume{filesCount, plural, one {} other {s}}",
            candidate.files.size)
        // Large sets skip the in-memory header check; the isolated contents check decodes the whole archive.
        val large = candidate.canExtract && !candidate.canInspect
        Text(if (!candidate.consecutive) tr("local_seven_zip_inventory_panel.the_listed_names_do_not_identify_a",
            "The listed names do not identify a consecutive set of up to 256 volumes.")
            else if (!candidate.canExtract) tr("local_seven_zip_inventory_panel.contents_checks_need_wanted_completely_verified_volumes",
                "Contents checks need wanted, completely verified volumes totalling at most 64 GiB.")
            else if (large) tr("local_seven_zip_inventory_panel.the_contents_check_decodes_the_whole_archive",
                "{volumes} · {unitsBytes}. The contents check decodes the whole archive privately and can take several minutes.",
                volumes, io.github.gamesbyian.chunks.model.Units.bytes(candidate.files.sumOf { it.sizeBytes }))
            else volumes,
            style = MaterialTheme.typography.bodySmall)
        if (candidate.canInspect) OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            busy = true
            headers = null
            scope.launch {
                try {
                    headers = runInterruptible(Dispatchers.IO) {
                        engine()?.inspectSevenZipHeaders(current, candidate) ?: SevenZipVolumeReview.Header.UNAVAILABLE
                    }
                } finally {
                    busy = false
                }
            }
        }) { GlyphLabel(R.drawable.chunks_glyph_scan, if (busy) tr("local_seven_zip_inventory_panel.checking_the_7z_headers",
            "Checking the 7z headers…") else tr("local_seven_zip_inventory_panel.check_7z_headers",
            "Check 7z headers")) }
        val status = when (headers) {
            SevenZipVolumeReview.Header.CHECKED -> tr("local_seven_zip_inventory_panel.both_header_checksums_match_entry_contents_and",
                "Both header checksums match. Entry contents and passwords remain unverified.")
            SevenZipVolumeReview.Header.INCOMPLETE -> tr("local_seven_zip_inventory_panel.the_recorded_header_needs_bytes_beyond_the",
                "The recorded header needs bytes beyond the listed volumes.")
            SevenZipVolumeReview.Header.INVALID -> tr("local_seven_zip_inventory_panel.the_7z_signature_or_a_header_checksum",
                "The 7z signature or a header checksum did not match.")
            SevenZipVolumeReview.Header.UNAVAILABLE -> tr("local_seven_zip_inventory_panel.the_exact_source_bytes_or_a_supported",
                "The exact source bytes or a supported header could not be confirmed.")
            null -> null
        }
        status?.let {
            if (clipboard == null) Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            else SelectableInformation(clipboard) {
                Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        if ((headers == SevenZipVolumeReview.Header.CHECKED || large) && archiveOwner != null && clipboard != null) {
            androidx.compose.runtime.key(archiveOwner.generation) {
                LocalSevenZipContentsPanel(current, candidate, engine, archiveOwner, clipboard)
            }
        }
        androidx.compose.runtime.key(current) {
            LocalArchiveAutomaticApproval(current.hash, current.place, current.token, current.full, engine,
                tr("local_seven_zip_inventory_panel.automatic_extraction_verifies_each_complete_7z_set",
                    "Automatic extraction verifies each complete 7z set that needs no password and saves the supported files at its " +
                    "top level, under their exact names, when Auto-extract archives is on."))
        }
        if (candidate.canExtract)
            LocalArchiveSourceCleanupAction(LocalArchiveSourceCleanup.Origin.SevenZip(current, candidate), engine)
        if (current.groups.size > 1) {
            Text(tr("local_seven_zip_inventory_panel.archive_of", "Archive {group} of {groupsCount}", group + 1, current.groups.size), style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy && group > 0, onClick = {
                    selection = Any()
                    group--
                },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_seven_zip_inventory_panel.previous_archive",
                        "Previous archive")) }
                OutlinedButton(enabled = !busy && group < current.groups.lastIndex, onClick = {
                    selection = Any()
                    group++
                },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_seven_zip_inventory_panel.next_archive", "Next archive")) }
            }
        }
    }
}
