package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.Checkbox
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O209: a whole-client or selected qBittorrent snapshot. Names and v1 hashes by default; original .torrent definitions only
 * with separate consent, each verified against its v1 hash and name. Read-only: no client write, folder or payload.
 */
@Composable
internal fun QBittorrentSnapshotExport(profile: CombinedReadOnlyProtocolProfile, client: QBittorrentClient, ownerCurrent: () -> Boolean) {
    val label = profile.label
    val context = LocalContext.current
    val store = remember(context) { TransferAliasStore(context) }
    val revision = TransferAliasStore.revision
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(ownerCurrent)
    var originals by remember(client) { mutableStateOf(false) }
    var aliases by remember(client, profile.id, originals) { mutableStateOf(false) }
    var priorities by remember(client, originals) { mutableStateOf(false) }
    var busy by remember(client) { mutableStateOf(false) }
    var progress by remember(client) { mutableStateOf("") }
    var prepared by remember(client, profile.id, revision) { mutableStateOf<Prepared?>(null) }
    var candidates by remember(client) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var selectingV2 by remember(client) { mutableStateOf(false) }
    var chosen by remember(client) { mutableStateOf<Map<String, String>>(emptyMap()) }
    val stale = tr("snapshots.q_bittorrent_snapshot_export.the_qbittorrent_connection_changed_open_client_settings",
        "The qBittorrent connection changed. Open Client settings again before preparing a snapshot.")
    Text(tr("snapshots.q_bittorrent_snapshot_export.transfer_snapshot_for_names_and_v1_hashes",
        "Transfer snapshot for {label}: names and v1 hashes from a fresh qBittorrent read. Folders, client settings and payloads are " +
        "not included. Hybrid and v2 jobs have a separate snapshot with verified originals.",
        label))
    val list = candidates
    if (list == null) {
        fun choose(v2: Boolean) {
            if (busy || !current()) return
            selectingV2 = v2
            busy = true
            candidates = emptyList()
            originals = false
            progress = tr("common.reading_available_transfers", "Reading available transfers…")
            scope.launch {
                try {
                    val items = withContext(Dispatchers.IO) {
                        val rows = client.torrents()
                        require(rows.size <= SnapshotInventoryCaptureV1.MAX_LISTED)
                        if (v2) rows.mapNotNull { row -> row.reportedBep52?.identity?.snapshotLabel()?.let { it to row.name } }
                        else SnapshotInventoryCaptureV1.qBittorrentChoices(rows)
                    }
                    if (!current()) progress = stale
                    else {
                        candidates = items
                        progress = if (items.isEmpty()) tr("snapshots.q_bittorrent_snapshot_export.no_eligible_transfers_of_this_type",
                            "No eligible transfers of this type.") else ""
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    progress = tr("snapshots.q_bittorrent_snapshot_export.could_not_read_a_consistent_list_of",
                        "Could not read a consistent list of up to {maxLISTED} transfers.",
                        SnapshotInventoryCaptureV1.MAX_LISTED)
                } finally { busy = false }
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = !busy, onClick = { choose(false) }, modifier = place) { GlyphLabel(R.drawable.chunks_glyph_browse_file, tr("snapshots.q_bittorrent_snapshot_export.choose_v1_transfers_for_snapshot",
                "Choose v1 transfers for snapshot")) }
            OutlinedButton(enabled = !busy, onClick = { choose(true) }, modifier = place) { Text(tr("snapshots.q_bittorrent_snapshot_export.choose_v2_and_hybrid_transfers",
                "Choose v2 and hybrid transfers")) }
        }
    } else {
        if (list.isNotEmpty()) SnapshotSelection(list, chosen, !busy, parts = true) {
            if (!busy) {
                chosen = it
                originals = false
            }
        }
        OutlinedButton(enabled = !busy, onClick = {
            selectingV2 = false
            candidates = null
            chosen = emptyMap()
            originals = false
            progress = ""
        }) { Text(tr("snapshots.q_bittorrent_snapshot_export.return_to_whole_client_snapshot", "Return to whole-client snapshot")) }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(originals, enabled = !busy, role = Role.Checkbox) {
        originals = it
        prepared = null
    }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox("QBittorrentSnapshotExport.1", originals, onCheckedChange = null)
        Text(tr("snapshots.q_bittorrent_snapshot_export.include_original_torrent_definitions_these_can_contain",
            "Include original .torrent definitions. These can contain private tracker addresses and passkeys."))
    }
    if (originals) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(priorities, enabled = !busy, role = Role.Checkbox) { priorities = it },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("QBittorrentSnapshotExport.2", priorities, onCheckedChange = null)
        Text(tr("snapshots.q_bittorrent_snapshot_export.include_matching_file_choices_skip_normal_and",
            "Include matching file choices. Skip, Normal and High only. Maximum or renamed files leave out choices for that transfer."))
    }
    if (originals) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(aliases, enabled = !busy, role = Role.Checkbox) { aliases = it },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("QBittorrentSnapshotExport.3", aliases, onCheckedChange = null)
        Text(tr("snapshots.q_bittorrent_snapshot_export.include_chunks_display_names_from_this_account",
            "Include Chunks display names from this account for verified definitions. These names may be private."))
    }
    fun prepare(bep52: Boolean) {
        if (busy || !current()) return
        if (bep52 && !originals || candidates != null && bep52 != selectingV2) return
        val subset = if (candidates == null) null else chosen
        if (subset != null && subset.isEmpty()) return
        val withOriginals = originals
        val withAliases = withOriginals && aliases
        val withPriorities = withOriginals && priorities
        fun stillChosen() = current() && originals == withOriginals && (!withOriginals || priorities == withPriorities) &&
            aliases == withAliases && (!withAliases || TransferAliasStore.revision == revision) &&
            candidates === list && (subset == null || chosen == subset)
        busy = true
        prepared = null
        progress = tr("snapshots.q_bittorrent_snapshot_export.reading_qbittorrent_transfers", "Reading qBittorrent transfers…")
        scope.launch {
            try {
                val rows = withContext(Dispatchers.IO) { client.torrents() }
                if (!stillChosen()) {
                    progress = stale
                    return@launch
                }
                if (subset == null && rows.size > SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS) {
                    progress = tr("snapshots.q_bittorrent_snapshot_export.qbittorrent_reports_transfers",
                        "qBittorrent reports {rowsCount} transfers. {snapshotPARTS}",
                        rows.size, SNAPSHOT_PARTS)
                    return@launch
                }
                if (bep52) {
                    val (archive, entries) = captureQBittorrentBep52(rows, { client.torrents() },
                        { client.metainfo(it) }, ::stillChosen,
                        selected = subset,
                        alias = if (!withAliases) null else { identity ->
                            store.get(profile.aliasScope, UnifiedTransferKey.verified(profile.environment, identity).storedIdentity())
                        },
                        files = if (!withPriorities) null else { hash ->
                            client.snapshotFiles(hash, SnapshotFilePriorities.MAX_FILES)
                        }) { done, total ->
                        progress = tr("snapshots.q_bittorrent_snapshot_export.checking_v2_and_hybrid_definitions_of",
                            "Checking v2 and hybrid definitions {done} of {total}…",
                            done, total)
                    }
                    if (!stillChosen()) progress = stale
                    else if (entries.isEmpty()) progress = tr("snapshots.q_bittorrent_snapshot_export.no_matching_v2_or_hybrid_originals_available",
                        "No matching v2 or hybrid originals available.")
                    else {
                        prepared = Prepared(archive, rows.size, entries.size, rows.size - entries.size, entries.size,
                            0, true, entries.associate {
                                it.identity.snapshotLabel() to it.originalName
                            }, entries.count { it.filePriorities != null }.takeIf { withPriorities },
                            entries.count { it.displayAlias != null }.takeIf { withAliases })
                        progress = ""
                    }
                    return@launch
                }
                val fresh = SnapshotInventoryCaptureV1.qBittorrent(
                    if (subset == null) rows else rows.filter { it.hash.lowercase() in subset }, Instant.now()).copy(sourceCount = rows.size)
                val capture = if (subset == null) fresh else SnapshotInventoryCaptureV1.selectedQBittorrent(fresh, subset)
                if (capture == null) {
                    progress = tr("snapshots.q_bittorrent_snapshot_export.a_selected_transfer_changed_or_disappeared_read",
                        "A selected transfer changed or disappeared. Read the list and choose transfers again.")
                    return@launch
                }
                val result = if (!withOriginals) null else SnapshotRemoteMetainfoCaptureV1.collect(capture,
                    readOriginal = { v1 -> withContext(Dispatchers.IO) { client.metainfo(v1) } },
                    stillCurrent = ::stillChosen,
                    settingsCapture = if (!withPriorities && !withAliases) null else SnapshotSettingsCapture(
                        readAlias = if (withAliases) { hash -> store.get(profile.aliasScope, hash) } else null,
                        readFiles = if (withPriorities) { hash ->
                            client.snapshotFiles(hash, SnapshotFilePriorities.MAX_FILES).map { file ->
                                SnapshotFilePriorities.Observation(
                                    SnapshotFilePriorities.File(file.index, file.path, file.size), file.priority)
                            }
                        } else null
                    ),
                    onProgress = { done, total -> progress = tr("snapshots.q_bittorrent_snapshot_export.checking_definitions_of",
                        "Checking definitions {done} of {total}…",
                        done, total) })
                val bytes = result?.archive ?: withContext(Dispatchers.Default) { capture.toArchive() }
                val verified = withContext(Dispatchers.Default) { SnapshotManifestV1.decode(bytes) }
                check(verified.manifest.source == SnapshotManifestV1.Source.QBITTORRENT)
                if (!stillChosen()) {
                    progress = stale
                    return@launch
                }
                prepared = Prepared(bytes, capture.sourceCount, capture.inventoriedCount, capture.sourceCount - capture.inventoriedCount,
                    result?.recovered ?: 0, (result?.unavailable ?: 0) + (result?.sizeLimited ?: 0), withOriginals, subset, result?.prioritiesCaptured?.takeIf { withPriorities },
                    result?.aliasesCaptured?.takeIf { withAliases })
                progress = ""
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                progress = if (current()) tr("snapshots.q_bittorrent_snapshot_export.could_not_prepare_a_verified_snapshot_qbittorrent",
                    "Could not prepare a verified snapshot. qBittorrent did not answer consistently, or the snapshot is too large. " +
                    "Try again, or try without original definitions.") else stale
            } finally {
                busy = false
            }
        }
    }
    if (selectingV2 && !originals) Text(tr("snapshots.q_bittorrent_snapshot_export.v2_and_hybrid_snapshots_require_original_definitions",
        "V2 and hybrid snapshots require original definitions."))
    if ((list == null || selectingV2) && originals) {
        Text(tr("snapshots.q_bittorrent_snapshot_export.only_matching_v2_and_hybrid_originals_will",
            "Only matching v2 and hybrid originals will be included. Missing, oversized and renamed definitions are omitted."))
        OutlinedButton(onClick = { prepare(true) }, enabled = !busy && (list == null || chosen.isNotEmpty())) { Text(tr("snapshots.q_bittorrent_snapshot_export.prepare_v2_and_hybrid_snapshot",
            "Prepare v2 and hybrid snapshot")) }
    }
    if (!selectingV2) OutlinedButton(onClick = { prepare(false)    }, enabled = !busy && (list == null || chosen.isNotEmpty()), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(when {
            busy -> tr("common.preparing_snapshot", "Preparing snapshot…")
            list != null -> tr("snapshots.q_bittorrent_snapshot_export.prepare_snapshot_of_selected_transfers",
                "Prepare snapshot of {chosenCount} selected transfers",
                chosen.size)
            else -> tr("snapshots.q_bittorrent_snapshot_export.prepare_qbittorrent_v1_snapshot", "Prepare qBittorrent v1 snapshot")
        })
    }
    if (progress.isNotEmpty()) Text(progress, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    SaveFileNotice("chunks-qbittorrent-snapshot.chunksnap")
    val ready = prepared ?: return
    ReviewableAlertDialog(onDismissRequest = { prepared = null },
        title = { Text(tr("snapshots.q_bittorrent_snapshot_export.export_qbittorrent_snapshot", "Export qBittorrent snapshot?")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("snapshots.q_bittorrent_snapshot_export.observed_recorded_left_out_bytes",
                    "Observed {observed} · recorded {recorded} · left out {omitted} · {readyBytesCount} bytes",
                    ready.observed, ready.recorded, ready.omitted, ready.bytes.size))
                ready.selected?.let { selected ->
                    Text(tr("snapshots.q_bittorrent_snapshot_export.selected_transfers", "Selected transfers"))
                    selected.forEach { (hash, name) -> Text("$name · $hash") }
                }
                if (ready.withOriginals)
                    Text(tr("snapshots.q_bittorrent_snapshot_export.verified_original_definitions_inventory_only_including_r",
                        "Verified original definitions: {recovered}. Inventory only: {recorded} (including {unavailable} renamed, " +
                        "unavailable or too large).",
                        ready.recovered, ready.recorded - ready.recovered, ready.unavailable))
                else Text(tr("snapshots.q_bittorrent_snapshot_export.inventory_only_you_cannot_restore_transfers_from",
                    "Inventory only. You cannot restore transfers from this file."))
                ready.aliases?.let { count ->
                    Text(tr("snapshots.q_bittorrent_snapshot_export.chunks_display_names_included_for_of_verified",
                        "Chunks display names included for {count} of {recovered} verified definitions. Review each name in Add.",
                        count, ready.recovered))
                }
                ready.priorities?.let { count ->
                    Text(tr("snapshots.q_bittorrent_snapshot_export.file_choices_included_for_of_verified_definitions",
                        "File choices included for {count} of {recovered} verified definitions. Review them separately in Add.",
                        count, ready.recovered))
                }
                Text(tr("snapshots.q_bittorrent_snapshot_export.names_and_hashes_can_reveal_what_you",
                    "Names and hashes can reveal what you transfer.{withOriginals, select, yes { Definitions can contain private " +
                    "tracker addresses and passkeys.} other {}}",
                    ready.withOriginals))
                Text(tr("common.choose_a_trusted_place_or_app_for",
                    "Choose a trusted place or app for the file. Older Chunks versions may not recognize this source."))
            }
        },
        confirmButton = {
            for (toFile in listOf(true, false)) TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                fun stillReady() = prepared === ready && current() &&
                    (ready.aliases == null || TransferAliasStore.revision == revision)
                if (busy || !stillReady()) return@TextButton
                busy = true
                scope.launch {
                    try {
                        if (toFile) SaveFile.start(context, "chunks-qbittorrent-snapshot.chunksnap", "application/octet-stream", ready.bytes)
                        else OwnedDiagnosticShare.shareReviewed(context, "chunks-qbittorrent-snapshot.chunksnap", ready.bytes,
                            "application/octet-stream", tr("common.transfer_snapshot", "transfer snapshot"), ::stillReady)
                        progress = if (toFile) "" else tr("snapshots.q_bittorrent_snapshot_export.opened_sharing_for_one_snapshot_saving_depends",
                            "Opened sharing for one snapshot. Saving depends on the receiving app.")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        progress = tr("snapshots.q_bittorrent_snapshot_export.could_not_export_the_snapshot_prepare_the",
                            "Could not export the snapshot. Prepare the snapshot again.")
                    } finally {
                        busy = false
                        prepared = null
                    }
                }
            }) { Text(if (toFile) tr("common.save_file", "Save file") else tr("common.share_snapshot_file", "Share snapshot file")) }
        },
        dismissButton = { TextButton(onClick = { prepared = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
            "Cancel")) } })
}

private class Prepared(val bytes: ByteArray, val observed: Int, val recorded: Int, val omitted: Int, val recovered: Int,
                       val unavailable: Int, val withOriginals: Boolean, val selected: Map<String, String>?, val priorities: Int?, val aliases: Int?)
