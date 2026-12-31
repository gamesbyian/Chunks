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
                check(stillCurrent()) { "Source became stale. Preview again before saving" }
                if (toFile) {
                    savedName = filename
                    SaveFile.start(context, filename, "application/octet-stream", bytes)
                    result = when {
                        definitions > 0 -> "Prepared $definitions verified torrent definitions. They may include private-tracker passkeys."
                        aliases > 0 -> "Prepared $aliases display aliases, with no restorable definitions."
                        else -> "Prepared a verified inventory, with no restorable definitions."
                    }
                    resultVerified = true
                    return@launch
                }
                OwnedDiagnosticShare.shareReviewed(context, filename, bytes,
                    "application/octet-stream", "local snapshot") {
                    check(stillCurrent()) { "Source became stale. Preview again before saving" }
                    true
                }
                result = if (definitions > 0) {
                    "Prepared $definitions verified torrent definitions in a " +
                        "read-only share. This may include private-tracker passkeys. " +
                        "The receiving app has not saved it yet, and no payload bytes were included."
                } else if (aliases > 0) {
                    "Prepared a read-only share with $aliases display aliases. " +
                        "It contains no restorable definitions or payload bytes."
                } else {
                    "Prepared a verified inventory-only snapshot for sharing. " +
                        "No receiving app has saved it yet. No restorable definitions, " +
                        "magnets, payload bytes or engine resume state were included."
                }
                resultVerified = true
            } catch (cancel: CancellationException) {
                result = "Sharing interrupted; Chunks did not modify an external document."
                throw cancel
            } catch (failure: Exception) {
                result = "Unable to export this snapshot: " +
                    (failure.message ?: "Private export unavailable") +
                    ". Existing provider files were not changed."
            } finally {
                saving = false
            }
        }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { expanded = !expanded }, enabled = !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_save, if (expanded) "Close local inventory export" else "Save local transfer inventory")
            }
            if (expanded) {
                Text("Local transfer inventory only", style = MaterialTheme.typography.titleMedium)
                Text("Records exact hashes and original torrent names from the current " +
                    "observed local queue. A hash by itself cannot restore a torrent. " +
                    "This export contains no torrent metadata, magnets, payload files, " +
                    "piece verification or resume state.")
                if (stale || busyEngine) Text(
                    "The local engine inventory is stale or changing. Return after a fresh " +
                        "confirmed observation before exporting.",
                    color = MaterialTheme.colorScheme.error)
                SnapshotPart(part, parts.size, !saving && !inspectingResumes) { part = it; result = null }
                if (capture != null) {
                    Text("Observed: ${capture.sourceCount}; recorded: " +
                        "${capture.inventoriedCount}; omitted: ${capture.omitted.size}; " +
                        "verified restorable: 0.", style = MaterialTheme.typography.bodyMedium)
                    Text("This is the currently loaded on-device engine, not remote rTorrent.")
                    if (capture.manifest.bep52.isNotEmpty()) {
                        Text("${capture.manifest.bep52.size} v2 or hybrid inventory records include full identities. " +
                            "Inventory uses schema 3. Schema 4 definitions support stopped restore. Schema 5 includes aliases. Schema 6 can include file priorities from verified stopped jobs.")
                    }
                    if (capture.omitted.isNotEmpty())
                        Text("Some identities/names were omitted as unsafe or unsupported.",
                            color = MaterialTheme.colorScheme.error)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = historicalPaths, enabled = !saving,
                            role = Role.Checkbox,
                            onValueChange = { historicalPaths = it }),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox("LocalInventorySnapshotPanel.1", checked = historicalPaths, onCheckedChange = null)
                        Text("Include old local paths (privacy-sensitive)")
                    }
                    Text("Saved path hints are historical only. They are not portable " +
                        "destinations and never become automatic restore targets.",
                        style = MaterialTheme.typography.bodySmall)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = includeDefinitions, enabled = !saving && !inspectingResumes,
                            role = Role.Checkbox,
                            onValueChange = { includeDefinitions = it; verifiedResumes = null }),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox("LocalInventorySnapshotPanel.2", checked = includeDefinitions, onCheckedChange = null)
                        Text("Recover verified .torrent definitions (sensitive)")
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
                                Text("Include display aliases and verified file priorities")
                            }
                            if (includeSettings) Text(
                                "Aliases may contain private text. Priorities are included only " +
                                    "when current file choices match the original .torrent layout.",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Text("Private tracker credentials, announce addresses or passkeys " +
                            "may be present in recovered torrent metadata. This is optional " +
                            "and OFF by default. Keep any exported file private. " +
                            "Still no downloaded content or seeding-state migration.",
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
                                            resumeProblem = "Transfer inventory changed. " +
                                                "Refresh and inspect again."
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (failure: Exception) {
                                        resumeProblem = "No verified torrent definitions available: " +
                                            (failure.message ?: "Unsafe or unsupported resume data")
                                    } finally {
                                        inspectingResumes = false
                                    }
                                }
                            },
                            enabled = !saving && !stale && !busyEngine &&
                                !inspectingResumes && capture.inventoriedCount > 0,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        ) { Text(if (inspectingResumes) "Inspecting saved native records…" else
                            "Preview verified torrent definitions") }
                        verifiedResumes?.let { review ->
                            val recovery = review.recovery
                            val manual = recovery.definitionCount - recovery.verifiedRestorableCount
                            if (manual > 0) Text("$manual v2 or hybrid definitions for individual stopped restore or manual export. No automatic restore.")
                            Text("Verified v1 definitions: " +
                                recovery.verifiedRestorableCount + "; remaining inventory-only: " +
                                recovery.inventoryOnlyCount + "; unsupported/omitted: " +
                                recovery.omittedCount + ".")
                            val aliasCount = recovery.manifest.items.count {
                                it.settings?.displayAlias != null
                            } + recovery.manifest.bep52.count { it.displayAlias != null }
                            if (includeSettings) {
                                val priorityCount = recovery.manifest.items.count {
                                    it.settings?.filePriorities != null
                                } + recovery.manifest.bep52.count { it.filePriorities != null }
                                Text("Aliases recorded: $aliasCount. File priorities recorded: " +
                                    "$priorityCount; unavailable for " +
                                    "${recovery.manifest.size - priorityCount} records.")
                            }
                            Text("Only source-verified original torrent names and hashes " +
                                "are accepted. This file is NOT a copy of its payload.",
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
                                                result = "Source became stale. Preview again before saving."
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
                                            result = "Cannot encode verified torrent metadata: " +
                                                (failure.message ?: "Invalid snapshot")
                                        }
                                    }
                                },
                                enabled = !saving && !stale && !busyEngine &&
                                    (recovery.definitionCount > 0 || aliasCount > 0),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            ) { Text(if (toFile) "Save file with definitions (sensitive)" else "Share reviewed sensitive .chunksnap") }
                        }
                        resumeProblem?.let {
                            Text(it, color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else Text("Cannot capture inventory: " +
                    (captureResult.exceptionOrNull()?.message ?: "Unknown problem"),
                    color = MaterialTheme.colorScheme.error)
                for (toFile in listOf(true, false)) Button(
                    enabled = !saving && !stale && !busyEngine &&
                        capture != null && capture.inventoriedCount > 0,
                    onClick = {
                        val encoded = runCatching { capture?.toArchive() }
                        val bytes = encoded.getOrNull()
                        if (bytes == null) {
                            resultVerified = false
                            result = "Could not encode local inventory: " +
                                (encoded.exceptionOrNull()?.message ?: "Invalid capture")
                        } else {
                            val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                                .withZone(ZoneOffset.UTC).format(Instant.now())
                            shareOwnedSnapshot(bytes, "chunks-local-inventory-$stamp.chunksnap", toFile)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                ) {
                    Text(if (saving) "Preparing local inventory…" else if (toFile) "Save file" else "Share local inventory")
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
