package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.LocalAddAvailability
import io.github.gamesbyian.chunks.MagnetDraftCheck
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
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare

/** Source only. No account, location, original-document permission or command. */
internal sealed interface SnapshotAddDraft {
    class Definition(val reviewed: PendingLocalAdd) : SnapshotAddDraft
    class Magnet private constructor(val hash: String, val link: String) : SnapshotAddDraft {
        override fun toString() = "Snapshot magnet (redacted)"

        companion object {
            fun prepare(source: SnapshotManifestV1.Verified, item: SnapshotManifestV1.Item): Magnet {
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
                return Magnet(parsed.infoHash, link)
            }
        }
    }
}

/** Bounded Android document reader. Never creates files or contacts any torrent engine. */
internal object SnapshotDocumentReaderV1 {
    private const val MAX_BYTES = 64 * 1024 * 1024
    fun inspect(resolver: ContentResolver, uri: Uri): SnapshotManifestV1.Verified {
        val input = resolver.openInputStream(uri)
            ?: throw IOException("Android could not open this document")
        val bytes = input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16_384)
            var emptyReads = 0
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (n == 0) {
                    if (++emptyReads > 16) throw IOException("This file appears to be empty")
                    continue
                }
                emptyReads = 0
                if (output.size().toLong() + n > MAX_BYTES)
                    throw IOException("This backup exceeds the 64 MiB limit")
                output.write(buffer, 0, n)
            }
            output.toByteArray()
        }
        // Only the schema validator proves archive version, membership, checksum
        // and v1 .torrent metainfo identity. This method never extracts any member.
        return SnapshotManifestV1.decode(bytes)
    }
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
                         fallback: SnapshotManifestV1.Item? = null) {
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
                        SnapshotAddDraft.Magnet.prepare(source, fallback)
                    } else {
                        val (preview, bytes) = source.addSource(hash, row)
                        SnapshotAddDraft.Definition(PendingLocalAdd(preview, bytes))
                    }
                }
                if (inspected !== source || !witness.current() || selection != Triple(search, pageIndex, recoveryFilter))
                    saveNotice = "The selection changed. Review the definition again."
                else if (!latest.value(draft))
                    saveNotice = "Check the current Add draft and any pending requests before opening this definition."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                saveNotice = if (fallback == null) "Could not verify the original definition again."
                    else "Review requires a single matching v1 magnet with only an optional name and trackers."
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
                    saveNotice = "Torrent selection expired or the source changed."
                } else {
                    val uri = withContext(Dispatchers.IO) {
                        require(source.verifiedMetainfo(hash)?.contentEquals(bytes) == true)
                        OwnedDiagnosticExportProvider.publish(context, "chunks-original-$hash.torrent", bytes)
                    }
                    if (inspected === source) {
                        OwnedDiagnosticShare.openChooser(context, uri, "application/x-bittorrent", "original .torrent")
                        saveNotice = "The verified .torrent is available as a read-only share. Saving is unconfirmed. No transfer changed."
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                saveNotice = "Could not share the verified definition. Check the snapshot and try again."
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
                    inspected = withContext(Dispatchers.IO) {
                        SnapshotDocumentReaderV1.inspect(context.contentResolver, uri)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    problem = "Chunks couldn't open or verify this backup: " +
                        (failure.message ?: "Invalid or unavailable document")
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
            Text("Back")
        }
        Text("Inspect transfer snapshot", style = MaterialTheme.typography.headlineMedium)
        Text("Open a .chunksnap file saved from Chunks. Inspect it offline, or " +
            "separately share a verified original .torrent definition for another app to save. " +
            "No transfer is added, started, stopped, deleted or altered.")
        Button(
            onClick = { if (!busy && !savingTorrent) choose.launch(arrayOf("*/*")) },
            enabled = !busy && !savingTorrent,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        ) { Text(if (busy) "Checking snapshot…" else "Choose .chunksnap file") }
        if (problem != null) Text(problem.orEmpty(),
            color = MaterialTheme.colorScheme.error)
        val checked = inspected
        if (checked != null) {
            val items = checked.manifest.items
            Text("Archive verified", style = MaterialTheme.typography.titleLarge)
            Text("Created: " + checked.manifest.createdAtUtc)
            Text("Source: " + checked.manifest.source.wire)
            Text("Total transfer records: " + checked.manifest.size)
            Text("Definitions with verified complete v1 .torrent metainfo: " +
                items.count { it.recovery == SnapshotManifestV1.Recovery.METAINFO })
            val manual = checked.manifest.bep52.count { it.hasDefinition }
            if (manual > 0) Text("Verified v2 or hybrid definitions for manual Add: $manual")
            Text("Magnet fallbacks requiring network metadata discovery: " +
                items.count { it.recovery == SnapshotManifestV1.Recovery.MAGNET })
            Text("Inventory only (can't restore from a hash alone): " +
                (checked.manifest.bep52.size - manual + items.count { it.recovery == SnapshotManifestV1.Recovery.INVENTORY }))
            Text("Failed source records: " +
                items.count { it.recovery == SnapshotManifestV1.Recovery.FAILED })
            if (checked.manifest.source.inventoryOnly) {
                Text("Names and hashes can identify private transfers. This inventory has no restore data.",
                    color = MaterialTheme.colorScheme.error)
            } else if (checked.requiresSensitiveExportWarning) {
                Text("Sensitive backup warning: embedded torrent definitions or " +
                    "magnet trackers may contain private tracker passkeys. " +
                    "Keep this document private.",
                    color = MaterialTheme.colorScheme.error)
            }
            Text("No payload files are included. A historical completion percentage " +
                "does not prove bytes exist on a replacement remote client.")
            if (manual > 0 || items.any { it.recovery == SnapshotManifestV1.Recovery.METAINFO }) {
                Text("Review in Add opens one original definition on this device. It may contain private tracker passkeys. " +
                    "Choose a client, folder and Start option there. Adding to a remote client sends it the definition. " +
                    "Saved settings, aliases, file choices and paths stay in the snapshot.")
            }
            if (items.any { it.recovery == SnapshotManifestV1.Recovery.MAGNET })
                Text("Review magnet in Add opens one link on this device. Trackers can contain private keys. " +
                    "Adding it can contact trackers and peers to discover metadata. Choose the client and folder, " +
                    "then confirm separately. Saved paths and file choices stay in the backup.")
            saveNotice?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            io.github.gamesbyian.chunks.ClearableTransferSearchField(
                value = search,
                onValueChange = { search = it; pageIndex = 0 },
                label = if (checked.manifest.bep52.isEmpty()) "Find original name or v1 infohash" else "Find original name or full infohash"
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
                    label = { Text("All") },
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
            Text("Showing " + result.firstIndex + "–" + result.lastIndex +
                " of " + result.matchingCount + " matching records (" +
                result.totalCount + " in archive).",
                style = MaterialTheme.typography.bodySmall)
            result.items.forEach { item ->
                Text(item.originalName + "\n" + item.infoHashV1 + " · " +
                    item.recovery.wire, style = MaterialTheme.typography.bodySmall)
                if (item.recovery == SnapshotManifestV1.Recovery.MAGNET) {
                    OutlinedButton(
                        onClick = { reviewDefinition(checked, item.infoHashV1, fallback = item) },
                        enabled = !busy && !savingTorrent,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text("Review magnet in Add") }
                }
                if (item.recovery == SnapshotManifestV1.Recovery.METAINFO) {
                    SnapshotAddButton(!busy && !savingTorrent) { reviewDefinition(checked, item.infoHashV1) }
                    OutlinedButton(
                        onClick = { shareDefinition(checked, item.infoHashV1) },
                        enabled = !busy && !savingTorrent,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text("Share or save original .torrent") }
                }
            }
            result.bep52.forEach { row ->
                Text(buildString {
                    appendLine(row.originalName)
                    row.identity.v1?.let { appendLine("v1 $it") }
                    appendLine("v2 ${row.identity.v2}")
                    append(if (row.hasDefinition) "Verified definition available for Add."
                        else "Inventory only. No definition or restore permission.")
                }, style = MaterialTheme.typography.bodySmall)
                row.filePriorities?.let { Text("Saved file priorities · ${it.size} files") }
                row.displayAlias?.let { Text("Saved display alias · $it") }
                if (row.hasDefinition)
                    SnapshotAddButton(!busy && !savingTorrent) { reviewDefinition(checked, requireNotNull(row.identity.v2), row) }
                if (row.hasDefinition) OutlinedButton(
                    onClick = { shareDefinition(checked, requireNotNull(row.identity.v2), row) },
                    enabled = !busy && !savingTorrent,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text("Share or save verified .torrent") }
            }
            if (result.matchingCount == 0) {
                Text("No records match your filters. The backup hasn't changed.")
            }
            if (result.hasPrevious || result.hasNext) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { pageIndex = (result.pageIndex - 1).coerceAtLeast(0) },
                        enabled = result.hasPrevious,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text("Previous") }
                    OutlinedButton(
                        onClick = { pageIndex = result.pageIndex + 1 },
                        enabled = result.hasNext,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text("Next") }
                }
            }
            Text("Inspection is read-only. No torrent definitions were changed.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SnapshotAddButton(enabled: Boolean, review: () -> Unit) {
    OutlinedButton(enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        onClick = review) { Text("Review in Add") }
}
