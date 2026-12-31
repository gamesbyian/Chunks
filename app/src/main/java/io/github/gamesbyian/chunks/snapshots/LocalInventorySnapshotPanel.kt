package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import io.github.gamesbyian.chunks.Button
import androidx.compose.material3.Card
import io.github.gamesbyian.chunks.Checkbox
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only Local inventory export, with optional originals from verified
 * persisted native records and optional live, exact-layout file priorities.
 */
private data class ReviewRow(val locator: String, val identity: String?, val registration: String,
                             val name: String, val path: String, val unresolved: Boolean)

private fun List<LocalTransferStatus>.reviewRows(paths: Boolean) = map {
    ReviewRow(it.infoHash, it.verifiedV2Identity?.encode(), it.nativeReviewToken,
        it.name, if (paths) it.savePath else "", it.identityUnresolved || !it.metadataKnown)
}

private data class VerifiedResumeReview(
    val identity: List<ReviewRow>,
    val generation: Long,
    val recovery: LocalResumeMetainfoSourceV1.Recovery
)

@Composable
internal fun LocalInventorySnapshotPanel(
    transfers: List<LocalTransferStatus>,
    stale: Boolean,
    busyEngine: Boolean,
    settingsCapture: SnapshotSettingsCapture? = null,
    sourceGeneration: Long = 0,
    sourceStillCurrent: (Long) -> Boolean = { true }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val parts = remember(transfers) { SnapshotInventoryCaptureV1.parts(transfers) { it.infoHash } }
    var part by remember(parts.size) { mutableIntStateOf(0) }
    val inPart = parts[part]
    var expanded by remember { mutableStateOf(false) }
    var historicalPaths by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var savedName by remember { mutableStateOf<String?>(null) }
    var resultVerified by remember { mutableStateOf(false) }
    var includeSettings by remember { mutableStateOf(false) }
    var includeDefinitions by remember { mutableStateOf(false) }
    var inspectingResumes by remember { mutableStateOf(false) }
    var verifiedResumes by remember {
        mutableStateOf<VerifiedResumeReview?>(null)
    }
    var resumeProblem by remember { mutableStateOf<String?>(null) }
    // A successful live transfer frame may change counters each second.
    // Only original source identities/names and optionally historical Places
    // change what a reviewed snapshot means.
    val reviewIdentity = inPart.reviewRows(historicalPaths)
    // Long-running IO must check the latest Compose state rather than a closure
    // frozen before Android's document picker / native resume decode.
    val currentReviewIdentity by rememberUpdatedState(reviewIdentity)
    val currentStale by rememberUpdatedState(stale)
    val currentBusyEngine by rememberUpdatedState(busyEngine)
    val currentOptIn by rememberUpdatedState(includeDefinitions)
    LaunchedEffect(reviewIdentity, historicalPaths, stale, busyEngine, includeSettings, sourceGeneration) {
        verifiedResumes = null
        resumeProblem = null
    }
    val captureResult = remember(inPart, historicalPaths) {
        runCatching {
            SnapshotInventoryCaptureV1.local(inPart, Instant.now(),
                includeHistoricalDirectories = historicalPaths)
        }
    }
    val capture = captureResult.getOrNull()
    // Save file writes only to an empty document. With Share, the receiving app decides whether to save it.
    fun shareOwnedSnapshot(
        bytes: ByteArray, filename: String, toFile: Boolean, definitions: Int = 0, aliases: Int = 0,
        stillCurrent: () -> Boolean = {
            !currentStale && !currentBusyEngine && currentReviewIdentity == reviewIdentity &&
                sourceStillCurrent(sourceGeneration)
        }
    ) {
        saving = true
        resultVerified = false
        result = null
        scope.launch {
            try {
                check(stillCurrent()) { tr("snapshots.local_inventory_snapshot_panel.source_became_stale_preview_again_before_saving",
                    "Source became stale. Preview again before saving") }
                if (toFile) {
                    savedName = filename
                    SaveFile.start(context, filename, "application/octet-stream", bytes)
                    result = when {
                        definitions > 0 -> tr("snapshots.local_inventory_snapshot_panel.prepared_verified_torrent_definitions_they_may_include",
                            "Prepared {definitions} verified torrent definitions. They may include private-tracker passkeys.",
                            definitions)
                        aliases > 0 -> tr("snapshots.local_inventory_snapshot_panel.prepared_display_aliases_with_no_restorable_definitions",
                            "Prepared {aliases} display aliases, with no restorable definitions.",
                            aliases)
                        else -> tr("snapshots.local_inventory_snapshot_panel.prepared_a_verified_inventory_with_no_restorable",
                            "Prepared a verified inventory, with no restorable definitions.")
                    }
                    resultVerified = true
                    return@launch
                }
                OwnedDiagnosticShare.shareReviewed(context, filename, bytes,
                    "application/octet-stream", tr("snapshots.local_inventory_snapshot_panel.local_snapshot", "local snapshot")) {
                    check(stillCurrent()) { tr("snapshots.local_inventory_snapshot_panel.source_became_stale_preview_again_before_saving",
                        "Source became stale. Preview again before saving") }
                    true
                }
                result = if (definitions > 0) {
                    tr("snapshots.local_inventory_snapshot_panel.prepared_verified_torrent_definitions_in_a_read",
                        "Prepared {definitions} verified torrent definitions in a read-only share. This may include private-tracker " +
                        "passkeys. The receiving app has not saved it yet, and no payload bytes were included.",
                        definitions)
                } else if (aliases > 0) {
                    tr("snapshots.local_inventory_snapshot_panel.prepared_a_read_only_share_with_display",
                        "Prepared a read-only share with {aliases} display aliases. It contains no restorable definitions or payload " +
                        "bytes.",
                        aliases)
                } else {
                    tr("snapshots.local_inventory_snapshot_panel.prepared_a_verified_inventory_only_snapshot_for",
                        "Prepared a verified inventory-only snapshot for sharing. No receiving app has saved it yet. No restorable " +
                        "definitions, magnets, payload bytes or engine resume state were included.")
                }
                resultVerified = true
            } catch (cancel: CancellationException) {
                result = tr("snapshots.local_inventory_snapshot_panel.sharing_interrupted_chunks_did_not_modify_an",
                    "Sharing interrupted; Chunks did not modify an external document.")
                throw cancel
            } catch (failure: Exception) {
                result = tr("snapshots.local_inventory_snapshot_panel.unable_to_export_this_snapshot_existing_provider",
                    "Unable to export this snapshot: {failureMessage}. Existing provider files were not changed.",
                    (failure.message ?: tr("common.private_export_unavailable", "Private export unavailable")))
            } finally {
                saving = false
            }
        }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { expanded = !expanded }, enabled = !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_save, if (expanded) tr("snapshots.local_inventory_snapshot_panel.close_local_inventory_export",
                    "Close local inventory export") else tr("snapshots.local_inventory_snapshot_panel.save_local_transfer_inventory",
                    "Save local transfer inventory"))
            }
            if (expanded) {
                Text(tr("snapshots.local_inventory_snapshot_panel.local_transfer_inventory_only", "Local transfer inventory only"), style = MaterialTheme.typography.titleMedium)
                Text(tr("snapshots.local_inventory_snapshot_panel.records_exact_hashes_and_original_torrent_names",
                    "Records exact hashes and original torrent names from the current observed local queue. A hash by itself cannot " +
                    "restore a torrent. This export contains no torrent metadata, magnets, payload files, piece verification or " +
                    "resume state."))
                if (stale || busyEngine) Text(
                    tr("snapshots.local_inventory_snapshot_panel.the_local_engine_inventory_is_stale_or",
                        "The local engine inventory is stale or changing. Return after a fresh confirmed observation before " +
                        "exporting."),
                    color = MaterialTheme.colorScheme.error)
                SnapshotPart(part, parts.size, !saving && !inspectingResumes) { part = it; result = null }
                if (capture != null) {
                    Text(tr("snapshots.local_inventory_snapshot_panel.observed_recorded_omitted_verified_restorable_0",
                        "Observed: {sourceCount}; recorded: {inventoriedCount}; omitted: {omittedCount}; verified restorable: 0.",
                        capture.sourceCount, capture.inventoriedCount, capture.omitted.size), style = MaterialTheme.typography.bodyMedium)
                    Text(tr("snapshots.local_inventory_snapshot_panel.this_is_the_currently_loaded_on_device",
                        "This is the currently loaded on-device engine, not remote rTorrent."))
                    if (capture.manifest.bep52.isNotEmpty()) {
                        Text(tr("snapshots.local_inventory_snapshot_panel.v2_or_hybrid_inventory_records_include_full",
                            "{bep52Count} v2 or hybrid inventory records include full identities. Inventory uses schema 3. Schema 4 " +
                            "definitions support stopped restore. Schema 5 includes aliases. Schema 6 can include file priorities " +
                            "from verified stopped jobs.",
                            capture.manifest.bep52.size))
                    }
                    if (capture.omitted.isNotEmpty())
                        Text(tr("snapshots.local_inventory_snapshot_panel.some_identities_names_were_omitted_as_unsafe",
                            "Some identities/names were omitted as unsafe or unsupported."),
                            color = MaterialTheme.colorScheme.error)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = historicalPaths, enabled = !saving,
                            role = Role.Checkbox,
                            onValueChange = { historicalPaths = it }),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox("LocalInventorySnapshotPanel.1", checked = historicalPaths, onCheckedChange = null)
                        Text(tr("snapshots.local_inventory_snapshot_panel.include_old_local_paths_privacy_sensitive",
                            "Include old local paths (privacy-sensitive)"))
                    }
                    Text(tr("snapshots.local_inventory_snapshot_panel.saved_path_hints_are_historical_only_they",
                        "Saved path hints are historical only. They are not portable destinations and never become automatic restore " +
                        "targets."),
                        style = MaterialTheme.typography.bodySmall)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = includeDefinitions, enabled = !saving && !inspectingResumes,
                            role = Role.Checkbox,
                            onValueChange = { includeDefinitions = it; verifiedResumes = null }),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox("LocalInventorySnapshotPanel.2", checked = includeDefinitions, onCheckedChange = null)
                        Text(tr("snapshots.local_inventory_snapshot_panel.recover_verified_torrent_definitions_sensitive",
                            "Recover verified .torrent definitions (sensitive)"))
                    }
                    if (includeDefinitions) {
                        if (settingsCapture != null) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                                    value = includeSettings, enabled = !saving && !inspectingResumes,
                                    role = Role.Checkbox,
                                    onValueChange = { includeSettings = it; verifiedResumes = null }),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox("LocalInventorySnapshotPanel.3", checked = includeSettings, onCheckedChange = null)
                                Text(tr("common.include_display_aliases_and_verified_file_priorities",
                                    "Include display aliases and verified file priorities"))
                            }
                            if (includeSettings) Text(
                                tr("snapshots.local_inventory_snapshot_panel.aliases_may_contain_private_text_priorities_are",
                                    "Aliases may contain private text. Priorities are included only when current file choices match " +
                                    "the original .torrent layout."),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Text(tr("snapshots.local_inventory_snapshot_panel.private_tracker_credentials_announce_addresses_or_passke",
                            "Private tracker credentials, announce addresses or passkeys may be present in recovered torrent " +
                            "metadata. This is optional and OFF by default. Keep any exported file private. Still no downloaded " +
                            "content or seeding-state migration."),
                            color = MaterialTheme.colorScheme.error)
                        OutlinedButton(
                            onClick = {
                                inspectingResumes = true
                                verifiedResumes = null
                                resumeProblem = null
                                val frozen = inPart.toList()
                                val usePaths = historicalPaths
                                val generation = sourceGeneration
                                val captureSettings = settingsCapture.takeIf { includeSettings }
                                scope.launch {
                                    try {
                                        val candidate = withContext(Dispatchers.IO) {
                                            val worker = currentCoroutineContext()
                                            val live = LocalEngineHolder.current()
                                            val recovery = LocalResumeMetainfoSourceV1.capture(
                                                frozen, Instant.now(), usePaths,
                                                checkActive = { worker.ensureActive() },
                                                readSavedResume = { row ->
                                                    live?.savedV1ResumeForSnapshot(row)?.takeIf {
                                                        LocalEngineHolder.current() === live
                                                    }
                                                }) { row ->
                                                if (live == null || !live.registrationCurrent(row)) null
                                                else live.comparisonMetainfo(row.infoHash)?.takeIf {
                                                    live.registrationCurrent(row) && LocalEngineHolder.current() === live
                                                }
                                            }
                                            val settingsManifest = captureSettings?.collect(
                                                recovery.manifest, recovery.metainfoByHash,
                                                stillCurrent = { sourceStillCurrent(generation) })
                                            if (settingsManifest == null) recovery
                                            else recovery.copy(manifest = settingsManifest)
                                        }
                                        // Never advertise a preview from a now-stale source.
                                        if (!currentStale && !currentBusyEngine && currentOptIn &&
                                            sourceStillCurrent(generation) && currentReviewIdentity == frozen.reviewRows(usePaths)) {
                                            verifiedResumes = VerifiedResumeReview(
                                                frozen.reviewRows(usePaths), generation, candidate)
                                        } else {
                                            resumeProblem = tr("snapshots.local_inventory_snapshot_panel.transfer_inventory_changed_refresh_and_inspect_again",
                                                "Transfer inventory changed. Refresh and inspect again.")
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (failure: Exception) {
                                        resumeProblem = tr("snapshots.local_inventory_snapshot_panel.no_verified_torrent_definitions_available",
                                            "No verified torrent definitions available: {failureMessage}",
                                            (failure.message ?: tr("snapshots.local_inventory_snapshot_panel.unsafe_or_unsupported_resume_data",
                                                "Unsafe or unsupported resume data")))
                                    } finally {
                                        inspectingResumes = false
                                    }
                                }
                            },
                            enabled = !saving && !stale && !busyEngine &&
                                !inspectingResumes && capture.inventoriedCount > 0,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text(if (inspectingResumes) tr("snapshots.local_inventory_snapshot_panel.inspecting_saved_native_records",
                            "Inspecting saved native records…") else
                            tr("snapshots.local_inventory_snapshot_panel.preview_verified_torrent_definitions",
                                "Preview verified torrent definitions")) }
                        verifiedResumes?.let { review ->
                            val recovery = review.recovery
                            val manual = recovery.definitionCount - recovery.verifiedRestorableCount
                            if (manual > 0) Text(tr("snapshots.local_inventory_snapshot_panel.v2_or_hybrid_definitions_for_individual_stopped",
                                "{manual} v2 or hybrid definitions for individual stopped restore or manual export. No automatic " +
                                "restore.",
                                manual))
                            Text(tr("snapshots.local_inventory_snapshot_panel.verified_v1_definitions_remaining_inventory_only_unsuppo",
                                "Verified v1 definitions: {verifiedRestorableCount}; remaining inventory-only: {inventoryOnlyCount}; " +
                                "unsupported/omitted: {omittedCount}.",
                                recovery.verifiedRestorableCount, recovery.inventoryOnlyCount, recovery.omittedCount))
                            val aliasCount = recovery.manifest.items.count {
                                it.settings?.displayAlias != null
                            } + recovery.manifest.bep52.count { it.displayAlias != null }
                            if (includeSettings) {
                                val priorityCount = recovery.manifest.items.count {
                                    it.settings?.filePriorities != null
                                } + recovery.manifest.bep52.count { it.filePriorities != null }
                                Text(tr("snapshots.local_inventory_snapshot_panel.aliases_recorded_file_priorities_recorded_unavailable_fo",
                                    "Aliases recorded: {aliasCount}. File priorities recorded: {priorityCount}; unavailable for " +
                                    "{manifestCount} records.",
                                    aliasCount, priorityCount, recovery.manifest.size - priorityCount))
                            }
                            Text(tr("snapshots.local_inventory_snapshot_panel.only_source_verified_original_torrent_names_and",
                                "Only source-verified original torrent names and hashes are accepted. This file is NOT a copy of its " +
                                "payload."),
                                style = MaterialTheme.typography.bodySmall)
                            for (toFile in listOf(true, false)) Button(
                                onClick = {
                                    saving = true
                                    result = null
                                    resultVerified = false
                                    val selected = recovery
                                    scope.launch {
                                        try {
                                            val encoded = withContext(Dispatchers.IO) {
                                                selected.toArchive()
                                            }
                                            val stillCurrent = {
                                                !currentStale && !currentBusyEngine && currentOptIn &&
                                                    sourceStillCurrent(review.generation) &&
                                                    currentReviewIdentity == review.identity
                                            }
                                            if (!stillCurrent()) {
                                                result = tr("snapshots.local_inventory_snapshot_panel.source_became_stale_preview_again_before_saving_2",
                                                    "Source became stale. Preview again before saving.")
                                                saving = false
                                            } else {
                                                val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                                                    .withZone(ZoneOffset.UTC).format(Instant.now())
                                                shareOwnedSnapshot(encoded,
                                                    "chunks-local-reviewed-$stamp.chunksnap", toFile,
                                                    definitions = selected.definitionCount,
                                                    aliases = aliasCount, stillCurrent = stillCurrent)
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (failure: Exception) {
                                            saving = false
                                            result = tr("snapshots.local_inventory_snapshot_panel.cannot_encode_verified_torrent_metadata",
                                                "Cannot encode verified torrent metadata: {failureMessage}",
                                                (failure.message ?: tr("snapshots.local_inventory_snapshot_panel.invalid_snapshot",
                                                    "Invalid snapshot")))
                                        }
                                    }
                                },
                                enabled = !saving && !stale && !busyEngine &&
                                    (recovery.definitionCount > 0 || aliasCount > 0),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            ) { Text(if (toFile) tr("snapshots.local_inventory_snapshot_panel.save_file_with_definitions_sensitive",
                                "Save file with definitions (sensitive)") else tr("snapshots.local_inventory_snapshot_panel.share_reviewed_sensitive_chunksnap",
                                "Share reviewed sensitive .chunksnap")) }
                        }
                        resumeProblem?.let {
                            Text(it, color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else Text(tr("snapshots.local_inventory_snapshot_panel.cannot_capture_inventory",
                    "Cannot capture inventory: {exceptionOrNullMessage}",
                    (captureResult.exceptionOrNull()?.message ?: tr("snapshots.local_inventory_snapshot_panel.unknown_problem",
                        "Unknown problem"))),
                    color = MaterialTheme.colorScheme.error)
                for (toFile in listOf(true, false)) Button(
                    enabled = !saving && !stale && !busyEngine &&
                        capture != null && capture.inventoriedCount > 0,
                    onClick = {
                        val encoded = runCatching { capture?.toArchive() }
                        val bytes = encoded.getOrNull()
                        if (bytes == null) {
                            resultVerified = false
                            result = tr("snapshots.local_inventory_snapshot_panel.could_not_encode_local_inventory",
                                "Could not encode local inventory: {exceptionOrNullMessage}",
                                (encoded.exceptionOrNull()?.message ?: tr("snapshots.local_inventory_snapshot_panel.invalid_capture",
                                    "Invalid capture")))
                        } else {
                            val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                                .withZone(ZoneOffset.UTC).format(Instant.now())
                            shareOwnedSnapshot(bytes, "chunks-local-inventory-$stamp.chunksnap", toFile)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                ) {
                    Text(if (saving) tr("snapshots.local_inventory_snapshot_panel.preparing_local_inventory", "Preparing local inventory…") else if (toFile) tr("common.save_file", "Save file") else tr("snapshots.local_inventory_snapshot_panel.share_local_inventory",
                        "Share local inventory"))
                }
                savedName?.let { SaveFileNotice(it) }
                result?.let {
                    Text(it, color = if (resultVerified) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
