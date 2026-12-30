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
    val stale = "The qBittorrent connection changed. Open Client settings again before preparing a snapshot."
    Text("Transfer snapshot for $label: names and v1 hashes from a fresh qBittorrent read. Folders, client settings and payloads are not included. Hybrid and v2 jobs have a separate snapshot with verified originals.")
    val list = candidates
    if (list == null) {
        fun choose(v2: Boolean) {
            if (busy || !current()) return
            selectingV2 = v2
            busy = true
            candidates = emptyList()
            originals = false
            progress = "Reading available transfers…"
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
                        progress = if (items.isEmpty()) "No eligible transfers of this type." else ""
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    progress = "Could not read a consistent list of up to ${SnapshotInventoryCaptureV1.MAX_LISTED} transfers."
                } finally { busy = false }
            }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = !busy, onClick = { choose(false) }, modifier = place) { GlyphLabel(R.drawable.chunks_glyph_browse_file, "Choose v1 transfers for snapshot") }
            OutlinedButton(enabled = !busy, onClick = { choose(true) }, modifier = place) { Text("Choose v2 and hybrid transfers") }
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
        }) { Text("Return to whole-client snapshot") }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(originals, enabled = !busy, role = Role.Checkbox) {
        originals = it
        prepared = null
    }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox("QBittorrentSnapshotExport.1", originals, onCheckedChange = null)
        Text("Include original .torrent definitions. These can contain private tracker addresses and passkeys.")
    }
    if (originals) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(priorities, enabled = !busy, role = Role.Checkbox) { priorities = it },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("QBittorrentSnapshotExport.2", priorities, onCheckedChange = null)
        Text("Include matching file choices. Skip, Normal and High only. Maximum or renamed files leave out choices for that transfer.")
    }
    if (originals) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(aliases, enabled = !busy, role = Role.Checkbox) { aliases = it },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("QBittorrentSnapshotExport.3", aliases, onCheckedChange = null)
        Text("Include Chunks display names from this account for verified definitions. These names may be private.")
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
        progress = "Reading qBittorrent transfers…"
        scope.launch {
            try {
                val rows = withContext(Dispatchers.IO) { client.torrents() }
                if (!stillChosen()) {
                    progress = stale
                    return@launch
                }
                if (subset == null && rows.size > SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS) {
                    progress = "qBittorrent reports ${rows.size} transfers. " + SNAPSHOT_PARTS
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
                        progress = "Checking v2 and hybrid definitions $done of $total…"
                    }
                    if (!stillChosen()) progress = stale
                    else if (entries.isEmpty()) progress = "No matching v2 or hybrid originals available."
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
                    progress = "A selected transfer changed or disappeared. Read the list and choose transfers again."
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
                    onProgress = { done, total -> progress = "Checking definitions $done of $total…" })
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
                progress = if (current()) "Could not prepare a verified snapshot. qBittorrent did not answer consistently, " +
                    "or the snapshot is too large. Try again, or try without original definitions." else stale
            } finally {
                busy = false
            }
        }
    }
    if (selectingV2 && !originals) Text("V2 and hybrid snapshots require original definitions.")
    if ((list == null || selectingV2) && originals) {
        Text("Only matching v2 and hybrid originals will be included. Missing, oversized and renamed definitions are omitted.")
        OutlinedButton(onClick = { prepare(true) }, enabled = !busy && (list == null || chosen.isNotEmpty())) { Text("Prepare v2 and hybrid snapshot") }
    }
    if (!selectingV2) OutlinedButton(onClick = { prepare(false)    }, enabled = !busy && (list == null || chosen.isNotEmpty()), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(when {
            busy -> "Preparing snapshot…"
            list != null -> "Prepare snapshot of ${chosen.size} selected transfers"
            else -> "Prepare qBittorrent v1 snapshot"
        })
    }
    if (progress.isNotEmpty()) Text(progress, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    SaveFileNotice("chunks-qbittorrent-snapshot.chunksnap")
    val ready = prepared ?: return
    ReviewableAlertDialog(onDismissRequest = { prepared = null },
        title = { Text("Export qBittorrent snapshot?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Observed ${ready.observed} · recorded ${ready.recorded} · left out ${ready.omitted} · ${ready.bytes.size} bytes")
                ready.selected?.let { selected ->
                    Text("Selected transfers")
                    selected.forEach { (hash, name) -> Text("$name · $hash") }
                }
                if (ready.withOriginals)
                    Text("Verified original definitions: ${ready.recovered}. Inventory only: ${ready.recorded - ready.recovered}" +
                        " (including ${ready.unavailable} renamed, unavailable or too large).")
                else Text("Inventory only. You cannot restore transfers from this file.")
                ready.aliases?.let { count ->
                    Text("Chunks display names included for $count of ${ready.recovered} verified definitions. Review each name in Add.")
                }
                ready.priorities?.let { count ->
                    Text("File choices included for $count of ${ready.recovered} verified definitions. Review them separately in Add.")
                }
                Text("Names and hashes can reveal what you transfer." +
                    if (ready.withOriginals) " Definitions can contain private tracker addresses and passkeys." else "")
                Text("Choose a trusted place or app for the file. Older Chunks versions may not recognize this source.")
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
                            "application/octet-stream", "transfer snapshot", ::stillReady)
                        progress = if (toFile) "" else "Opened sharing for one snapshot. Saving depends on the receiving app."
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        progress = "Could not export the snapshot. Prepare the snapshot again."
                    } finally {
                        busy = false
                        prepared = null
                    }
                }
            }) { Text(if (toFile) "Save file" else "Share snapshot file") }
        },
        dismissButton = { TextButton(onClick = { prepared = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
}

private class Prepared(val bytes: ByteArray, val observed: Int, val recorded: Int, val omitted: Int, val recovered: Int,
                       val unavailable: Int, val withOriginals: Boolean, val selected: Map<String, String>?, val priorities: Int?, val aliases: Int?)

internal const val SNAPSHOT_PARTS = "One snapshot file holds ${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS}. " +
    "Choose transfers instead, and prepare one file for each part."

@Composable
internal fun SnapshotSelection(items: List<Pair<String, String>>, chosen: Map<String, String>,
    enabled: Boolean, restoreLimit: Int? = null, minimum: Int = 2, parts: Boolean = false, change: (Map<String, String>) -> Unit
) {
    var query by remember(items) { mutableStateOf("") }
    val matches = remember(items, query) {
        items.filter { it.second.contains(query.trim(), true) || it.first.contains(query.trim(), true) }
    }
    var page by remember(items, query) { mutableIntStateOf(0) }
    io.github.gamesbyian.chunks.OutlinedTextField(query, { query = it.take(256) }, enabled = enabled,
        label = { Text("Find a transfer by name or hash") }, singleLine = true)
    Text("${chosen.size} selected across all pages · ${matches.size} matching. " +
        if (restoreLimit == null) "Only selected transfers enter the snapshot."
        else "Select $minimum to $restoreLimit definitions for stopped restore. Filtering keeps your selection.")
    if (parts && items.size > 1) {
        val all = remember(items) { SnapshotInventoryCaptureV1.parts(items) { it.first } }
        val at = all.indexOfFirst { part -> part.size == chosen.size && part.all { it.first in chosen } }
        val next = if (at < 0) 0 else at + 1
        if (all.size > 1) Text("One snapshot file holds ${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS} transfers. " +
            "Prepare one file for each of the ${all.size} parts to cover them all.")
        if (next < all.size) TextButton(onClick = { change(all[next].toMap()) }, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (all.size == 1) "Select all ${items.size}" else "Select part ${next + 1} of ${all.size}")
        }
    }
    val limit = restoreLimit ?: SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS
    val shown = matches.drop(page * 8).take(8)
    for ((hash, name) in shown) key(hash) {
        val checked = hash in chosen
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = enabled &&
            (checked || chosen.size < limit), role = Role.Checkbox) {
            change(if (it) chosen + (hash to name) else chosen - hash)
        }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("QBittorrentSnapshotExport.4", checked, onCheckedChange = null)
            Text("$name · $hash")
        }
    }
    if (matches.size > 8) ResponsiveActionGroup(maxColumns = 2) { place ->
        TextButton(onClick = { page-- }, enabled = enabled && page > 0, modifier = place) { Text("Previous") }
        TextButton(onClick = { page++ }, enabled = enabled && (page + 1) * 8 < matches.size, modifier = place) { Text("Next") }
    }
    if (chosen.isNotEmpty()) TextButton(onClick = { change(emptyMap()) }, enabled = enabled) { Text(if (restoreLimit == null) "Clear snapshot selection" else "Clear restore selection") }
}

/** Which part of a long list goes into this file. Nothing is shown when one file holds them all. */
@Composable
internal fun SnapshotPart(part: Int, count: Int, enabled: Boolean, change: (Int) -> Unit) {
    if (count < 2) return
    Text("One snapshot file holds ${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS} transfers. This file is part ${part + 1} of $count. " +
        "Share one file for each part to cover them all.")
    Row {
        TextButton(onClick = { change(part - 1) }, enabled = enabled && part > 0, modifier = Modifier.heightIn(min = 48.dp)) { Text("Previous part") }
        TextButton(onClick = { change(part + 1) }, enabled = enabled && part < count - 1, modifier = Modifier.heightIn(min = 48.dp)) { Text("Next part") }
    }
}
