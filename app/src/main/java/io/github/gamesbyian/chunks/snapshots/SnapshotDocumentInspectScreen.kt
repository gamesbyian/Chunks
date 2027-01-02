package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.material3.Card
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.ColumnScope
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.ProviderDocumentRead
import io.github.gamesbyian.chunks.SharedTorrentDocument
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import androidx.compose.runtime.key
import io.github.gamesbyian.chunks.LocalAddAvailability
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import io.github.gamesbyian.chunks.rememberGuardedSettingApply
import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.l10n.tr

private val SnapshotManifestV1.Item.canMatchSeparateDocument: Boolean
    get() = recovery == SnapshotManifestV1.Recovery.INVENTORY || recovery == SnapshotManifestV1.Recovery.MAGNET

/** Source with optional display name and unselected file suggestions. No account, location, original-document permission or command. */
internal sealed interface SnapshotAddDraft {
    val alias: String?
    class Definition private constructor(val reviewed: PendingLocalAdd, override val alias: String?) : SnapshotAddDraft {
        companion object {
            /** A separately supplied torrent is the only source. An inventory does not
             * authenticate outer tracker URLs, give location authority or supply any settings. */
            fun matchInventory(source: SnapshotManifestV1.Verified, bytes: ByteArray,
                item: SnapshotManifestV1.Item? = null, row: SnapshotManifestV1.Bep52Inventory? = null): Definition {
                require((item == null) != (row == null))
                require(bytes.size in 1..TorrentMetainfoReader.MAX_BYTES)
                val frozen = bytes.copyOf()
                val preview = TorrentMetainfoReader.reviewLocalFile(frozen)
                if (item != null) {
                    require(item.canMatchSeparateDocument &&
                        source.manifest.items.singleOrNull { it.infoHashV1 == item.infoHashV1 } === item &&
                        preview.name == item.originalName && preview.v2InfoHash == null &&
                        preview.infoHashV1 == item.infoHashV1)
                } else {
                    requireNotNull(row)
                    require(!row.hasDefinition && preview.identity == row.identity && preview.name == row.originalName &&
                        source.manifest.bep52.singleOrNull { it.identity == row.identity } === row)
                }
                return Definition(PendingLocalAdd(preview, frozen), null)
            }

            fun prepare(source: SnapshotManifestV1.Verified, hash: String, row: SnapshotManifestV1.Bep52Inventory?,
                        includeAlias: Boolean): Definition {
                val (preview, bytes) = source.addSource(hash, row)
                val alias = if (!includeAlias) null else {
                    val name = if (row != null) row.displayAlias else
                        source.manifest.items.single { it.infoHashV1 == hash }.settings?.displayAlias
                    SnapshotManifestV1.validateAlias(requireNotNull(name))
                }
                val choices = SnapshotAddChoices.from(source, hash, row, bytes)
                return Definition(PendingLocalAdd(preview, bytes, snapshotChoices = choices), alias)
            }
        }
    }
    class Magnet private constructor(val hash: String, val link: String, override val alias: String?) : SnapshotAddDraft {
        override fun toString() = "Snapshot magnet (redacted)"

        companion object {
            fun prepare(source: SnapshotManifestV1.Verified, item: SnapshotManifestV1.Item, includeAlias: Boolean = false): Magnet {
                require(item.recovery == SnapshotManifestV1.Recovery.MAGNET &&
                    source.manifest.items.singleOrNull { it.infoHashV1 == item.infoHashV1 } === item)
                val link = requireNotNull(item.magnet)
                // This archive row attests to one v1 topic only. Never expand its identity,
                // file selection or retrieval sources from extra magnet parameters.
                require(link.substringAfter('?').split('&').all {
                    it.substringBefore('=').lowercase() in setOf("xt", "dn", "tr") && '=' in it
                })
                val parsed = LocalAddAvailability.pendingDraft(link) as? MagnetDraftCheck.Valid
                require(parsed != null && parsed.infoHash == item.infoHashV1 &&
                    TorrentMagnetTopics.parse(link).btmh == null)
                val alias = if (includeAlias) SnapshotManifestV1.validateAlias(requireNotNull(item.settings?.displayAlias)) else null
                return Magnet(parsed.infoHash, link, alias)
            }
        }
    }
}

/** Bounded Android document reader. Never creates files or contacts any torrent engine. */
internal object SnapshotDocumentReaderV1 {
    suspend fun inspect(resolver: ContentResolver, uri: Uri): SnapshotManifestV1.Verified =
        ProviderDocumentRead.read<Result<SnapshotManifestV1.Verified>>(
            resolver, uri,
            unavailable = { Result.failure(IOException(tr("snapshots.snapshot_document_inspect_screen.android_could_not_open_this_document",
                "Android could not open this document"))) },
            busy = { Result.failure(IOException(tr("snapshots.snapshot_document_inspect_screen.another_document_is_still_being_read",
                "Another document is still being read"))) }
        ) { stream, read ->
            try {
                Result.success(SnapshotManifestV1.decode(stream, read.checkActive))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }.getOrThrow()
}

/**
 * Offline, read-only inspection for an existing .chunksnap file, including a
 * backup exported before the user connected to any rTorrent server. Inspection
 * does NOT authorize duplicate-target decisions or any restore.
 */
@Composable
internal fun SnapshotDocumentInspectScreen(onReview: (SnapshotAddDraft) -> Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var inspected by remember { mutableStateOf<SnapshotManifestV1.Verified?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    var recoveryFilter by remember { mutableStateOf<SnapshotManifestV1.Recovery?>(null) }
    var pageIndex by remember { mutableIntStateOf(0) }
    var savingTorrent by remember { mutableStateOf(false) }
    var saveNotice by remember { mutableStateOf<String?>(null) }
    val guard = rememberGuardedSettingApply(inspected ?: Unit) { true }
    val latest = androidx.compose.runtime.rememberUpdatedState(onReview)
    fun reviewDefinition(source: SnapshotManifestV1.Verified, hash: String,
                         row: SnapshotManifestV1.Bep52Inventory? = null,
                         fallback: SnapshotManifestV1.Item? = null, includeAlias: Boolean = false) {
        val witness = guard.capture()
        if (busy || savingTorrent || inspected !== source || !witness.current()) return
        val selection = Triple(search, pageIndex, recoveryFilter)
        savingTorrent = true
        saveNotice = null
        scope.launch {
            try {
                val draft = withContext(Dispatchers.Default) {
                    if (fallback != null) {
                        require(row == null && hash == fallback.infoHashV1)
                        SnapshotAddDraft.Magnet.prepare(source, fallback, includeAlias)
                    } else {
                        SnapshotAddDraft.Definition.prepare(source, hash, row, includeAlias)
                    }
                }
                if (inspected !== source || !witness.current() || selection != Triple(search, pageIndex, recoveryFilter))
                    saveNotice = tr("snapshots.snapshot_document_inspect_screen.the_selection_changed_review_the_definition_again",
                        "The selection changed. Review the definition again.")
                else if (!latest.value(draft))
                    saveNotice = tr("snapshots.snapshot_document_inspect_screen.check_the_current_add_draft_and_any",
                        "Check the current Add draft and any pending requests before opening this definition.")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                saveNotice = if (fallback == null) tr("snapshots.snapshot_document_inspect_screen.could_not_verify_the_original_definition_again",
                    "Could not verify the original definition again.")
                    else tr("snapshots.snapshot_document_inspect_screen.review_requires_a_single_matching_v1_magnet",
                        "Review requires a single matching v1 magnet with only an optional name and trackers.")
            } finally { savingTorrent = false }
        }
    }
    fun shareDefinition(source: SnapshotManifestV1.Verified, hash: String,
                        row: SnapshotManifestV1.Bep52Inventory? = null) {
        if (busy || savingTorrent || inspected !== source) return
        savingTorrent = true
        saveNotice = null
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.Default) {
                    if (row == null) SnapshotVerifiedTorrentDocumentV1.prepare(source, hash).copyVerifiedBytes()
                    else {
                        require(row.identity.v2 == hash)
                        source.originalDefinition(row)
                    }
                }
                if (inspected !== source) {
                    saveNotice = tr("snapshots.snapshot_document_inspect_screen.torrent_selection_expired_or_the_source_changed",
                        "Torrent selection expired or the source changed.")
                } else {
                    withContext(Dispatchers.Default) {
                        require(source.verifiedMetainfo(hash)?.contentEquals(bytes) == true)
                    }
                    if (inspected !== source) return@launch
                    OwnedDiagnosticShare.shareReviewed(context, "chunks-original-$hash.torrent", bytes,
                        "application/x-bittorrent", "original .torrent") { inspected === source }
                    saveNotice = tr("snapshots.snapshot_document_inspect_screen.the_verified_torrent_is_available_as_a",
                        "The verified .torrent is available as a read-only share. Saving is unconfirmed. No transfer changed.")
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (inspected === source) saveNotice = tr("snapshots.snapshot_document_inspect_screen.could_not_share_the_verified_definition_check",
                    "Could not share the verified definition. Check the snapshot and try again.")
            } finally { savingTorrent = false }
        }
    }

    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            busy = true
            inspected = null
            problem = null
            search = ""
            recoveryFilter = null
            pageIndex = 0
            saveNotice = null
            scope.launch {
                try {
                    inspected = SnapshotDocumentReaderV1.inspect(context.contentResolver, uri)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    problem = tr("snapshots.snapshot_document_inspect_screen.chunks_couldnt_open_or_verify_this_backup",
                        "Chunks couldn't open or verify this backup: {failureMessage}",
                        (failure.message ?: tr("snapshots.snapshot_document_inspect_screen.invalid_or_unavailable_document",
                            "Invalid or unavailable document")))
                } finally { busy = false }
            }
        }
    }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("common.back", "Back"))
        }
        Text(tr("snapshots.snapshot_document_inspect_screen.inspect_transfer_snapshot", "Inspect transfer snapshot"), style = MaterialTheme.typography.headlineMedium)
        Text(tr("snapshots.snapshot_document_inspect_screen.open_a_chunksnap_file_saved_from_chunks",
            "Open a .chunksnap file saved from Chunks. Inspect it offline, or separately share a verified original .torrent " +
            "definition for another app to save. No transfer is added, started, stopped, deleted or altered."))
        Button(
            onClick = { if (!busy && !savingTorrent) choose.launch(arrayOf("*/*")) },
            enabled = !busy && !savingTorrent,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        ) { GlyphLabel(R.drawable.chunks_glyph_folder, if (busy) tr("common.checking_snapshot", "Checking snapshot…") else tr("snapshots.snapshot_document_inspect_screen.choose_chunksnap_file",
            "Choose .chunksnap file")) }
        if (problem != null) Text(problem.orEmpty(),
            color = MaterialTheme.colorScheme.error)
        val checked = inspected
        if (checked != null) {
            val items = checked.manifest.items
            val manual = checked.manifest.bep52.count { it.hasDefinition }
            Text(tr("snapshots.snapshot_document_inspect_screen.archive_verified", "Archive verified"), style = MaterialTheme.typography.titleLarge)
            SnapshotCard {
            Text(tr("snapshots.snapshot_document_inspect_screen.created", "Created: {createdAtUtc}", checked.manifest.createdAtUtc))
            Text(tr("snapshots.snapshot_document_inspect_screen.source", "Source: {wire}", checked.manifest.source.wire))
            Text(tr("snapshots.snapshot_document_inspect_screen.total_transfer_records",
                "Total transfer records: {manifestCount}",
                checked.manifest.size))
            Text(tr("snapshots.snapshot_document_inspect_screen.definitions_with_verified_complete_v1_torrent_metainfo",
                "Definitions with verified complete v1 .torrent metainfo: {itemsCount}",
                items.count { it.recovery == SnapshotManifestV1.Recovery.METAINFO }))
            if (manual > 0) Text(tr("snapshots.snapshot_document_inspect_screen.verified_v2_or_hybrid_definitions_for_manual",
                "Verified v2 or hybrid definitions for manual Add: {manual}",
                manual))
            Text(tr("snapshots.snapshot_document_inspect_screen.magnet_fallbacks_requiring_network_metadata_discovery",
                "Magnet fallbacks requiring network metadata discovery: {itemsCount}",
                items.count { it.recovery == SnapshotManifestV1.Recovery.MAGNET }))
            Text(tr("snapshots.snapshot_document_inspect_screen.inventory_only_cant_restore_from_a_hash",
                "Inventory only (can't restore from a hash alone): {bep52Count}",
                (checked.manifest.bep52.size - manual + items.count { it.recovery == SnapshotManifestV1.Recovery.INVENTORY })))
            Text(tr("snapshots.snapshot_document_inspect_screen.failed_source_records",
                "Failed source records: {itemsCount}",
                items.count { it.recovery == SnapshotManifestV1.Recovery.FAILED }))
            }
            if (checked.manifest.source.inventoryOnly ||
                checked.manifest.source.listsInventory && !checked.requiresSensitiveExportWarning) {
                Text(tr("snapshots.snapshot_document_inspect_screen.names_and_hashes_can_identify_private_transfers",
                    "Names and hashes can identify private transfers. This inventory has no restore data."),
                    color = MaterialTheme.colorScheme.error)
            } else if (checked.requiresSensitiveExportWarning) {
                Text(tr("snapshots.snapshot_document_inspect_screen.sensitive_backup_warning_embedded_torrent_definitions_or",
                    "Sensitive backup warning: embedded torrent definitions or magnet trackers may contain private tracker passkeys. " +
                    "Keep this document private."),
                    color = MaterialTheme.colorScheme.error)
            }
            Text(tr("snapshots.snapshot_document_inspect_screen.no_payload_files_are_included_a_historical",
                "No payload files are included. A historical completion percentage does not prove bytes exist on a replacement remote " +
                "client."))
            if (manual > 0 || items.any { it.recovery == SnapshotManifestV1.Recovery.METAINFO }) {
                Text(tr("snapshots.snapshot_document_inspect_screen.review_in_add_opens_one_original_definition",
                    "Review in Add opens one original definition on this device. It may contain private tracker passkeys. Choose a " +
                    "client, folder and Start option there. Adding to a remote client sends it the definition. You can review " +
                    "compatible saved file choices in Files to download. Paths stay in the snapshot. A saved Chunks name is optional."))
            }
            if (items.any { it.recovery == SnapshotManifestV1.Recovery.MAGNET })
                Text(tr("snapshots.snapshot_document_inspect_screen.review_magnet_in_add_opens_one_link",
                    "Review magnet in Add opens one link on this device. Trackers can contain private keys. Adding it can contact " +
                    "trackers and peers to discover metadata. Choose the client and folder, then confirm separately. Saved paths and " +
                    "file choices stay in the backup."))
            if (manual < checked.manifest.bep52.size || items.any { it.canMatchSeparateDocument })
                Text(tr("snapshots.snapshot_document_inspect_screen.have_a_separate_torrent_choose_it_beside",
                    "Have a separate .torrent? Choose it beside an inventory or magnet record to review in Add. The name and full " +
                    "hashes must match. Use a trusted file. Trackers and private keys in it are outside the info hash. The separate " +
                    "file replaces the whole link, including trackers. Choose a client and folder and confirm separately."))
            saveNotice?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            io.github.gamesbyian.chunks.ClearableTransferSearchField(
                value = search,
                onValueChange = { search = it; pageIndex = 0 },
                label = if (checked.manifest.bep52.isEmpty()) tr("snapshots.snapshot_document_inspect_screen.find_original_name_or_v1_infohash",
                    "Find original name or v1 infohash") else tr("snapshots.snapshot_document_inspect_screen.find_original_name_or_full_infohash",
                    "Find original name or full infohash")
            )
            // Wrap so every recovery filter is reachable without sideways scrolling.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = recoveryFilter == null,
                    onClick = { recoveryFilter = null; pageIndex = 0 },
                    label = { Text(tr("common.all", "All")) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
                SnapshotManifestV1.Recovery.entries.forEach { option ->
                    FilterChip(
                        selected = recoveryFilter == option,
                        onClick = { recoveryFilter = option; pageIndex = 0 },
                        label = { Text(option.wire) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
            val result = SnapshotInspectCatalogV1.select(
                items, search, recoveryFilter, pageIndex, checked.manifest.bep52
            )
            Text(tr("snapshots.snapshot_document_inspect_screen.showing_of_matching_records_in_archive",
                "Showing {firstIndex}–{lastIndex} of {matchingCount} matching records ({totalCount} in archive).",
                result.firstIndex, result.lastIndex, result.matchingCount, result.totalCount),
                style = MaterialTheme.typography.bodySmall)
            result.items.forEach { item -> SnapshotCard {
                Text(recordTitle(item.originalName, "\n" + item.infoHashV1 + " · " + item.recovery.wire),
                    style = MaterialTheme.typography.bodySmall)
                if (item.canMatchSeparateDocument) key(checked, item, search, pageIndex, recoveryFilter) {
                    MatchInventoryDocument(!busy && !savingTorrent, { inspected === checked }, onReview) {
                        SnapshotAddDraft.Definition.matchInventory(checked, it, item = item)
                    }
                }
                if (item.recovery == SnapshotManifestV1.Recovery.MAGNET || item.recovery == SnapshotManifestV1.Recovery.METAINFO)
                    item.settings?.displayAlias?.let { alias ->
                        SnapshotAliasButton(alias, !busy && !savingTorrent) {
                            reviewDefinition(checked, item.infoHashV1, fallback = item.takeIf {
                                it.recovery == SnapshotManifestV1.Recovery.MAGNET
                            }, includeAlias = true)
                        }
                    }
                if (item.recovery == SnapshotManifestV1.Recovery.MAGNET) {
                    OutlinedButton(
                        onClick = { reviewDefinition(checked, item.infoHashV1, fallback = item) },
                        enabled = !busy && !savingTorrent,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { GlyphLabel(R.drawable.chunks_glyph_magnet, tr("snapshots.snapshot_document_inspect_screen.review_magnet_in_add",
                        "Review magnet in Add")) }
                }
                if (item.recovery == SnapshotManifestV1.Recovery.METAINFO) {
                    item.settings?.filePriorities?.let { Text(tr("snapshots.snapshot_document_inspect_screen.saved_file_priorities_files",
                        "Saved file priorities · {count} files",
                        it.size)) }
                    SnapshotAddButton(!busy && !savingTorrent) { reviewDefinition(checked, item.infoHashV1) }
                    OutlinedButton(
                        onClick = { shareDefinition(checked, item.infoHashV1) },
                        enabled = !busy && !savingTorrent,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { GlyphLabel(R.drawable.chunks_glyph_save, tr("snapshots.snapshot_document_inspect_screen.share_or_save_original_torrent",
                        "Share or save original .torrent")) }
                }
            } }
            result.bep52.forEach { row -> SnapshotCard {
                Text(recordTitle(row.originalName, "\n" + buildString {
                    row.identity.v1?.let { appendLine("v1 $it") }
                    appendLine("v2 ${row.identity.v2}")
                    append(if (row.hasDefinition) tr("snapshots.snapshot_document_inspect_screen.verified_definition_available_for_add",
                        "Verified definition available for Add.")
                        else tr("snapshots.snapshot_document_inspect_screen.inventory_only_no_definition_or_restore_permission",
                            "Inventory only. No definition or restore permission."))
                }), style = MaterialTheme.typography.bodySmall)
                if (!row.hasDefinition) key(checked, row, search, pageIndex, recoveryFilter) {
                    MatchInventoryDocument(!busy && !savingTorrent, { inspected === checked }, onReview) {
                        SnapshotAddDraft.Definition.matchInventory(checked, it, row = row)
                    }
                }
                row.filePriorities?.let { Text(tr("snapshots.snapshot_document_inspect_screen.saved_file_priorities_files",
                    "Saved file priorities · {count} files",
                    it.size)) }
                row.displayAlias?.let { alias ->
                    SnapshotAliasButton(alias, !busy && !savingTorrent) {
                        reviewDefinition(checked, requireNotNull(row.identity.v2), row, includeAlias = true)
                    }
                }
                if (row.hasDefinition)
                    SnapshotAddButton(!busy && !savingTorrent) { reviewDefinition(checked, requireNotNull(row.identity.v2), row) }
                if (row.hasDefinition) OutlinedButton(
                    onClick = { shareDefinition(checked, requireNotNull(row.identity.v2), row) },
                    enabled = !busy && !savingTorrent,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_save, tr("snapshots.snapshot_document_inspect_screen.share_or_save_verified_torrent",
                    "Share or save verified .torrent")) }
            } }
            if (result.matchingCount == 0) {
                Text(tr("snapshots.snapshot_document_inspect_screen.no_records_match_your_filters_the_backup",
                    "No records match your filters. The backup hasn't changed."))
            }
            if (result.hasPrevious || result.hasNext) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(
                            onClick = { pageIndex = (result.pageIndex - 1).coerceAtLeast(0) },
                            enabled = result.hasPrevious,
                            modifier = place
                        ) { Text(tr("common.previous", "Previous")) }
                        OutlinedButton(
                            onClick = { pageIndex = result.pageIndex + 1 },
                            enabled = result.hasNext,
                            modifier = place
                        ) { Text(tr("common.next", "Next")) }
                    }
                }
            }
            Text(tr("snapshots.snapshot_document_inspect_screen.inspection_is_read_only_no_torrent_definitions",
                "Inspection is read-only. No torrent definitions were changed."),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** The record's name first and bold, so a page of records scans by name rather than by hash. */
private fun recordTitle(name: String, rest: String) = buildAnnotatedString {
    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 16.sp)) { append(name) }
    append(rest)
}

@Composable
private fun SnapshotCard(content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun SnapshotAddButton(enabled: Boolean, review: () -> Unit) {
    OutlinedButton(enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        onClick = review) { GlyphLabel(R.drawable.chunks_glyph_add, tr("common.review_in_add", "Review in Add")) }
}

@Composable
private fun SnapshotAliasButton(alias: String, enabled: Boolean, review: () -> Unit) {
    Text(tr("snapshots.snapshot_document_inspect_screen.saved_display_alias", "Saved display alias · {alias}", alias))
    Text(tr("snapshots.snapshot_document_inspect_screen.you_can_edit_this_chunks_name_in",
        "You can edit this Chunks name in Add. It can affect routing suggestions. It won’t rename files."),
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        onClick = review) { GlyphLabel(R.drawable.chunks_glyph_rename, tr("snapshots.snapshot_document_inspect_screen.review_in_add_with_saved_display_name",
            "Review in Add with saved display name")) }
}

/** No persistent URI grant. Only the pending picker survives its foreground transition. */
@Composable
private fun MatchInventoryDocument(
    enabled: Boolean, current: () -> Boolean, onReview: (SnapshotAddDraft) -> Boolean,
    match: (ByteArray) -> SnapshotAddDraft.Definition
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(Unit) { enabled && current() }
    val latest = androidx.compose.runtime.rememberUpdatedState(onReview)
    var awaiting by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!awaiting) return@rememberLauncherForActivityResult
        awaiting = false
        val witness = guard.capture()
        if (uri == null || !witness.current()) return@rememberLauncherForActivityResult
        reading = true
        scope.launch {
            try {
                val draft = withContext(Dispatchers.IO) {
                    match(SharedTorrentDocument.readPickedCandidate(context.contentResolver, uri))
                }
                if (witness.current() && !latest.value(draft))
                    notice = tr("snapshots.snapshot_document_inspect_screen.check_the_current_add_draft_and_pending",
                        "Check the current Add draft and pending requests first.")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = tr("snapshots.snapshot_document_inspect_screen.choose_a_readable_torrent_up_to_10",
                    "Choose a readable .torrent up to 10 MiB with the same original name and full hashes.")
            } finally { reading = false }
        }
    }
    OutlinedButton(onClick = {
        if (!reading && !awaiting && guard.capture().current()) {
            notice = ""
            awaiting = true
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: Exception) {
                awaiting = false
                notice = tr("common.could_not_open_the_document_picker", "Could not open the document picker.")
            }
        }
    }, enabled = enabled && !reading && !awaiting, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        GlyphLabel(R.drawable.chunks_glyph_folder, if (reading) tr("common.checking_definition", "Checking definition…") else tr("snapshots.snapshot_document_inspect_screen.choose_matching_torrent_for_add",
            "Choose matching .torrent for Add"))
    }
    if (notice.isNotEmpty()) Text(notice)
}
