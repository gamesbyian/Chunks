package io.github.gamesbyian.chunks.snapshots

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.Button
import io.github.gamesbyian.chunks.Checkbox
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import java.time.Instant
import java.util.Locale
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * First user-facing, non-destructive snapshot slice. Covers precisely the
 * current rTorrent view only. The default remains inventory-only; separate
 * explicit consent permits independently verified original v1 .torrent
 * definitions from a scoped read-only ruTorrent Source plugin. Never
 * modifies a server session or copies payload bytes.
 */
@Composable
internal fun SnapshotInventoryExportScreen(
    transfers: List<RemoteTransfer>,
    view: String,
    snapshotRevision: Long,
    stale: Boolean,
    loading: Boolean,
    onBack: () -> Unit,
    /** Optional exact-account, read-only Source-plugin lookup. */
    readOriginalMetainfo: (suspend (String) -> ByteArray?)? = null,
    /** Opt-in to sensitive source data must be re-affirmed after a connection change. */
    sourceSessionIdentity: Any? = null,
    /** Invalidates an in-flight export if its connected remote account changes. */
    accountStillCurrent: () -> Boolean = { true },
    /** Optional read-only comparison/restore-review panel for this server. */
    restorePanel: (@Composable () -> Unit)? = null,
    settingsCapture: SnapshotSettingsCapture? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rows = remember(transfers) { SnapshotInventoryCaptureV1.rTorrentRows(transfers) }
    val parts = remember(rows) { SnapshotInventoryCaptureV1.parts(rows) { it.hash } }
    var part by remember(parts.size) { mutableIntStateOf(0) }
    val inPart = parts[part]
    var includeHistoricalDirectories by remember { mutableStateOf(false) }
    var includeOriginalDefinitions by remember(sourceSessionIdentity) { mutableStateOf(false) }
    var includeSettings by remember(sourceSessionIdentity) { mutableStateOf(false) }
    var recoveredProgress by remember { mutableIntStateOf(0) }
    var recoveredTotal by remember { mutableIntStateOf(0) }
    // Snapshot revision advances on every ordinary remote poll, including
    // speed-only updates. A long Source export must be invalidated by a
    // different job/name/Place or target, not by irrelevant traffic counters.
    val observedRows = remember(inPart) {
        inPart.map { it.copy(hash = it.hash.lowercase(Locale.ROOT)) }.sortedBy { it.hash }
    }
    val currentRows by rememberUpdatedState(observedRows)
    val currentView by rememberUpdatedState(view)
    // A poll in flight need not revoke an otherwise fresh proven inventory.
    // A stale view, new row/Place or switched account does.
    val currentReady by rememberUpdatedState(!stale)
    val currentSourceSession by rememberUpdatedState(sourceSessionIdentity)
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var savedName by remember { mutableStateOf<String?>(null) }
    var resultIsVerified by remember { mutableStateOf(false) }
    val captureResult = remember(inPart, includeHistoricalDirectories) {
        runCatching {
            SnapshotInventoryCaptureV1.captureRTorrent(
                rows = inPart,
                createdAt = Instant.now(),
                includeHistoricalDirectories = includeHistoricalDirectories
            )
        }
    }
    val captured = captureResult.getOrNull()

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("common.back_to_transfers", "Back to transfers"))
        }
        Text(tr("snapshots.snapshot_inventory_export_screen.save_transfer_snapshot", "Save transfer snapshot"), style = MaterialTheme.typography.headlineMedium)
        Text(
            tr("snapshots.snapshot_inventory_export_screen.this_snapshot_records_transfer_names_and_exact",
                "This snapshot records transfer names and exact infohashes from the currently loaded '{view}' client view. You can " +
                "explicitly request verified original .torrent definitions if the remote client supports them. Downloaded files and " +
                "payload bytes are never included.",
                view),
            style = MaterialTheme.typography.bodyLarge
        )
        if (stale || loading || snapshotRevision <= 0) {
            Text(
                tr("snapshots.snapshot_inventory_export_screen.the_remote_inventory_is_not_currently_fresh",
                    "The remote inventory is not currently fresh. Return to transfers and Refresh before saving."),
                color = MaterialTheme.colorScheme.error
            )
        }
        SnapshotPart(part, parts.size, !busy) { part = it; result = null }
        if (captured != null) {
            Text(
                tr("snapshots.snapshot_inventory_export_screen.observed_transfers_in_recorded_omitted_recoverable_befor",
                    "Observed: {sourceCount} transfers in '{view}'. Recorded: {inventoriedCount}. Omitted: {omittedCount}. " +
                    "Recoverable before optional Source reads: 0.",
                    captured.sourceCount, view, captured.inventoriedCount, captured.omitted.size),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                tr("snapshots.snapshot_inventory_export_screen.source_queue_revision_this_snapshot_reflects_one",
                    "Source queue revision: {snapshotRevision}. This snapshot reflects one loaded view, not necessarily every " +
                    "transfer on the remote client.",
                    snapshotRevision)
            )
            if (captured.omitted.isNotEmpty()) {
                Text(
                    tr("snapshots.snapshot_inventory_export_screen.unsupported_or_unsafe_entries_were_omitted_review",
                        "Unsupported or unsafe entries were omitted. Review your source queue before relying on this inventory."),
                    color = MaterialTheme.colorScheme.error
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = includeHistoricalDirectories,
                    enabled = !busy,
                    role = Role.Checkbox,
                    onValueChange = { includeHistoricalDirectories = it }
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox("SnapshotInventoryExportScreen.1", checked = includeHistoricalDirectories, onCheckedChange = null)
                Text(
                    tr("snapshots.snapshot_inventory_export_screen.include_old_remote_directories_may_reveal_private",
                        "Include old remote directories (may reveal private paths)"),
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
            Text(
                tr("snapshots.snapshot_inventory_export_screen.old_paths_are_reference_hints_only_they",
                    "Old paths are reference hints only. They will never be automatically sent to another remote client."),
                style = MaterialTheme.typography.bodySmall
            )
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = includeOriginalDefinitions,
                    enabled = !busy && readOriginalMetainfo != null,
                    role = Role.Checkbox,
                    onValueChange = { includeOriginalDefinitions = it }
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox("SnapshotInventoryExportScreen.2",
                    checked = includeOriginalDefinitions,
                    enabled = readOriginalMetainfo != null,
                    onCheckedChange = null
                )
                Text(tr("snapshots.snapshot_inventory_export_screen.include_verified_original_torrent_definitions_when_avail",
                    "Include verified original .torrent definitions when available"),
                    modifier = Modifier.padding(start = 8.dp))
            }
            Text(
                tr("snapshots.snapshot_inventory_export_screen.original_torrent_definitions_can_contain_private_tracker",
                    "Original torrent definitions can contain private tracker passkeys and sensitive announce URLs. Enabling this " +
                    "explicitly requests them from this remote client without altering its transfers. Unsupported or missing " +
                    "originals remain inventory-only. Keep the shared snapshot private."),
                style = MaterialTheme.typography.bodySmall
            )
            if (includeOriginalDefinitions && settingsCapture != null) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = includeSettings, enabled = !busy, role = Role.Checkbox,
                        onValueChange = { includeSettings = it }),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox("SnapshotInventoryExportScreen.3", checked = includeSettings, onCheckedChange = null)
                    Text(tr("common.include_display_aliases_and_verified_file_priorities",
                        "Include display aliases and verified file priorities"),
                        modifier = Modifier.padding(start = 8.dp))
                }
                if (includeSettings) Text(
                    tr("snapshots.snapshot_inventory_export_screen.aliases_may_contain_private_text_priorities_require",
                        "Aliases may contain private text. Priorities require an exact match between the remote client's current " +
                        "files and the original .torrent layout."),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (readOriginalMetainfo == null) {
                Text(tr("snapshots.snapshot_inventory_export_screen.original_source_retrieval_is_unavailable_for_this",
                    "Original-source retrieval is unavailable for this remote client."),
                    style = MaterialTheme.typography.bodySmall)
            }
        } else {
            Text(
                tr("snapshots.snapshot_inventory_export_screen.cannot_capture_this_inventory",
                    "Cannot capture this inventory: {exceptionOrNullMessage}",
                    (captureResult.exceptionOrNull()?.message ?: tr("snapshots.snapshot_inventory_export_screen.unknown_error",
                        "Unknown error"))),
                color = MaterialTheme.colorScheme.error
            )
        }
        Text(
            tr("snapshots.snapshot_inventory_export_screen.save_file_writes_to_a_place_you",
                "Save file writes to a place you choose and checks the result. Share opens Android's Share menu, and the receiving " +
                "app handles the file. Chunks never writes over a file that already has something in it."),
            style = MaterialTheme.typography.bodySmall
        )
        for (toFile in listOf(true, false)) Button(
            enabled = !busy && !loading && !stale && snapshotRevision > 0 &&
                captured != null && captured.inventoriedCount > 0 &&
                (!includeOriginalDefinitions || readOriginalMetainfo != null),
            onClick = {
                val review = captured ?: return@Button
                val now = Instant.now()
                val capture = review.copy(manifest = review.manifest.copy(createdAtUtc = now.toString()))
                val reader = readOriginalMetainfo
                val originals = includeOriginalDefinitions
                val captureSettings = settingsCapture.takeIf { includeSettings }
                val revision = snapshotRevision
                val observedView = view
                val frozenRows = observedRows
                val frozenSession = sourceSessionIdentity
                val frozenAccountCheck = accountStillCurrent
                val stillCurrent = {
                    currentReady && currentRows == frozenRows &&
                        currentView == observedView && currentSourceSession === frozenSession &&
                        frozenAccountCheck()
                }
                busy = true
                recoveredProgress = 0
                recoveredTotal = if (originals) capture.manifest.items.size else 0
                result = null
                resultIsVerified = false
                val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .withZone(ZoneOffset.UTC).format(now)
                scope.launch {
                    try {
                        check(stillCurrent()) { tr("snapshots.snapshot_inventory_export_screen.the_connected_remote_inventory_changed",
                            "The connected remote inventory changed.") }
                        val enriched = if (originals && reader != null)
                            SnapshotRemoteMetainfoCaptureV1.collect(
                                capture, reader, stillCurrent, settingsCapture = captureSettings,
                                onProgress = { done, total ->
                                    recoveredProgress = done
                                    recoveredTotal = total
                                })
                            else null
                        val bytes = enriched?.archive ?: withContext(Dispatchers.Default) {
                            capture.toArchive()
                        }
                        check(stillCurrent()) { tr("snapshots.snapshot_inventory_export_screen.the_connected_remote_inventory_changed",
                            "The connected remote inventory changed.") }
                        val name = "chunks-snapshot-${stamp}.chunksnap"
                        if (toFile) {
                            savedName = name
                            SaveFile.start(context, name, "application/octet-stream", bytes)
                        } else {
                            OwnedDiagnosticShare.shareReviewed(context, name, bytes,
                                "application/octet-stream", tr("common.transfer_snapshot", "transfer snapshot")) {
                                check(stillCurrent()) { tr("snapshots.snapshot_inventory_export_screen.the_connected_remote_inventory_changed",
                                    "The connected remote inventory changed.") }
                                true
                            }
                        }
                        val handedOver = if (toFile) "" else tr("snapshots.snapshot_inventory_export_screen.the_receiving_app_has_not_saved_it",
                            "The receiving app has not saved it yet. ")
                        result = if (enriched != null)
                            tr("snapshots.snapshot_inventory_export_screen.a_verified_snapshot_is_ready_for_queue",
                                "A verified snapshot is ready for queue revision {revision}. Verified original definitions: " +
                                "{recovered}; inventory-only after Source lookup: {unavailable} (unavailable: {unavailable2}; " +
                                "size-limited: {sizeLimited}). {detail}{handedOver}Original tracker data may be sensitive. No payload " +
                                "bytes are included.",
                                revision, enriched.recovered, (enriched.unavailable + enriched.sizeLimited), enriched.unavailable, enriched.sizeLimited, (if (captureSettings == null) "" else
                                    tr("snapshots.snapshot_inventory_export_screen.aliases_recorded_file_priorities_recorded_unavailable_fo",
                                        "Aliases recorded: {aliasesCaptured}. File priorities recorded: {prioritiesCaptured}; " +
                                        "unavailable for {inspected} records. ",
                                        enriched.aliasesCaptured, enriched.prioritiesCaptured, enriched.inspected - enriched.prioritiesCaptured)), handedOver)
                            else
                            tr("snapshots.snapshot_inventory_export_screen.a_verified_inventory_snapshot_is_ready_for",
                                "A verified inventory snapshot is ready for queue revision {revision}. {handedOver}This inventory " +
                                "contains no restorable definitions or payload bytes.",
                                revision, handedOver)
                        resultIsVerified = true
                    } catch (cancel: CancellationException) {
                        result = tr("snapshots.snapshot_inventory_export_screen.snapshot_handoff_was_interrupted_no_external_document",
                            "Snapshot handoff was interrupted; no external document was modified by Chunks.")
                        throw cancel
                    } catch (_: Exception) {
                        result = tr("snapshots.snapshot_inventory_export_screen.could_not_verify_and_export_this_snapshot",
                            "Could not verify and export this snapshot. Refresh the exact remote inventory and review the request " +
                            "again. No remote transfer was changed.")
                    } finally {
                        busy = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        ) {
            Text(if (busy) tr("common.preparing_snapshot", "Preparing snapshot…") else if (toFile) tr("common.save_file", "Save file") else
                if (includeOriginalDefinitions) tr("snapshots.snapshot_inventory_export_screen.share_snapshot_with_verified_originals",
                    "Share snapshot with verified originals")
                else tr("snapshots.snapshot_inventory_export_screen.share_inventory_snapshot", "Share inventory snapshot"))
        }
        if (busy && recoveredTotal > 0) {
            Text(tr("snapshots.snapshot_inventory_export_screen.checking_original_definitions_of",
                "Checking original definitions: {recoveredProgress} of {recoveredTotal}.",
                recoveredProgress, recoveredTotal))
        }

        savedName?.let { SaveFileNotice(it) }
        if (result != null) {
            Text(
                result.orEmpty(),
                style = MaterialTheme.typography.bodyLarge,
                color = if (resultIsVerified) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error
            )
        }
        Text(
            tr("snapshots.snapshot_inventory_export_screen.this_action_reads_the_already_loaded_chunks",
                "This action reads the already-loaded Chunks transfer list. It does not add, start, stop, delete, or copy any torrent " +
                "on your remote client."),
            style = MaterialTheme.typography.bodySmall
        )
        restorePanel?.invoke()
    }
}
