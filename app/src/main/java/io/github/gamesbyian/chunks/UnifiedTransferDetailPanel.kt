package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gamesbyian.chunks.model.EnvironmentOperation
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.RemoteStallEvidence
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared detail surface, independent of engine navigation and command executors.
 * The caller must resolve the exact key in its owning environment. The optional
 * Start/Stop review callback only navigates to the owning, separately confirmed
 * action gate; this panel never switches accounts or dispatches a mutation.
 *
 * A vertical scroll and stacked 48dp-class controls keep all evidence reachable
 * on 320dp widths and with large text or keyboard/screen-reader navigation.
 */
@Composable
internal fun UnifiedTransferDetailPanel(
    detail: UnifiedTransferDetail,
    environmentLabel: String,
    onBack: () -> Unit,
    /** Exact client identity (address/instance) for technical disclosure; the header stays short. */
    exactEnvironmentLabel: String? = null,
    copyOwner: DetailCopyOwner? = null,
    /** The signed-in connection of this transfer's own remote client, for read-only facts. */
    connection: ProtocolMoveTarget? = null,
    onOpenOwningList: (() -> Unit)? = null,
    /** Select this exact key for the existing confirmed lifecycle review; never dispatch on tap. */
    onReviewStartStop: (() -> Unit)? = null,
    onRefreshOwningList: (() -> Unit)? = null,
    /** Only an authenticated, matching environment adapter may offer this read-only probe. */
    onCheckCapabilities: (() -> Unit)? = null,
    capabilityCheckInProgress: Boolean = false,
    capabilityCheckError: String? = null,
    onInspectStall: (() -> Unit)? = null,
    stallCheckInProgress: Boolean = false,
    stallReport: RemoteStallEvidence? = null,
    stallCheckError: String? = null,
    /** Exact owning environment's existing palette choice; its name remains the identity. */
    environmentHue: EnvironmentHue? = null,
    /** Optional Similar Transfers over authorized inventory; null hides the section. */
    similar: (@Composable (UnifiedTransferObservation) -> Unit)? = null,
    /** The authenticated owning adapter supplies operations without another list route. */
    exactServerOperations: (@Composable () -> Unit)? = null,
    /** Local-device-only operations for this exact job (e.g. foreign partial recovery). */
    localOperations: (@Composable () -> Unit)? = null,
    /** Display-name (Chunks alias) editor for an authorized owner; never renames payload. */
    naming: (@Composable (UnifiedTransferObservation) -> TransferNaming)? = null,
    collections: (@Composable (UnifiedTransferObservation) -> Unit)? = null,
    /** The screen's own Remove for this exact transfer, shown beside its progress. */
    removal: (@Composable (UnifiedTransferObservation) -> Unit)? = null,
    /** Exact owner for device-local Details preferences, authorized by the caller. */
    privateOwnerScope: String? = null
) = androidx.compose.runtime.key(detail.key) {
    // Binding a pending Local row starts a new review, including every remembered dialog.
    val hidden = detail.readState == TransferDetailReadState.LOCKED
    // Presentation state only. Never retain a mutation authority or stale command review.
    val technicalDetailsOpen = rememberSaveable(detail.key.environment.value, detail.key.storedIdentity()) {
        mutableStateOf(false)
    }
    Column(
        // The global root keeps its Transfers pane title, but entering
        // dedicated Details is a distinct screen-reader window. Never put
        // a file name, passkey or remote account in this route announcement.
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)
            .testTag(ChunksSemantics.DETAILS_SCREEN).semantics { paneTitle = "Transfer details" },
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TransferRowReviewNotice(detail.key)
        if (!hidden) detail.observation?.let { transfer ->
            TransferMediaDetailSection(transfer, naming = naming?.invoke(transfer), identity = {
                SelectableDetailText(copyOwner, listOf(transfer.displayName, transfer.originalName)) {
                    Column {
                        Text(transfer.displayName, style = TransferTitleStyle, fontSize = 20.sp, lineHeight = 25.sp,
                            modifier = Modifier.semantics { heading() })
                        if (transfer.displayName != transfer.originalName)
                            Text("Original torrent name: " + transfer.originalName,
                                style = MaterialTheme.typography.bodySmall)
                    }
                }
                TransferDetailStatus(transfer, fresh = detail.readState == TransferDetailReadState.CURRENT)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EnvironmentDot(environmentHue)
                    Text(environmentLabel, style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f))
                }
            })
            removal?.invoke(transfer)
            if (collections != null) collections(transfer)
            else if (privateOwnerScope != null) {
                DetailsCollections(privateOwnerScope, transfer.key.storedIdentity(), transfer.displayName,
                    OutcomeObservation.of(transfer, detail.readState == TransferDetailReadState.CURRENT,
                        transfer.key.environment == EnvironmentSnapshots.LOCAL), noteCopyOwner = copyOwner,
                    originalName = transfer.originalName, requireEditOwner = true,
                    mediaKey = io.github.gamesbyian.chunks.media.MediaTransferKey.of(transfer.key),
                        localRegistration = transfer.localRegistration?.takeIf {
                            transfer.key.environment == EnvironmentSnapshots.LOCAL && !transfer.localIdentityUnresolved &&
                                transfer.metadataPending != true && detail.readState == TransferDetailReadState.CURRENT
                        })
            }
            if (copyOwner != null && transfer.privateRecordKey != null && transfer.metadataPending != true) TransferPinControl(transfer, copyOwner)
            Surface(color = ChunksColors.Surface, contentColor = ChunksColors.Text, shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    SelectableDetailText(copyOwner, transfer) { TransferDetailFacts(transfer) }
                }
            }
            if (detail.readState == TransferDetailReadState.CURRENT && copyOwner != null &&
                transfer.metadataPending == true && transfer.key.environment == EnvironmentSnapshots.LOCAL)
                LocalPendingRequestReview(transfer, copyOwner)
            TransferSpeedHistorySection(detail, privateOwnerScope, copyOwner)
            TransferChangeRecordSection(detail, privateOwnerScope, copyOwner)
            TransferActionSection(transfer.key, copyOwner)
            TransferSeenSection(transfer.key, copyOwner)
            transfer.localPayloadTraffic?.let { LocalPayloadTrafficSection(detail, it, copyOwner) }
            TransferSwarmHealthSection(detail, copyOwner)
            SlowDownloadDiagnosisSection(detail, LocalSaveFolderFreeSpace.reportedReaderFor(detail, connection),
                LocalSaveFolderFreeSpace.readerFor(detail, connection))
            similar?.invoke(transfer)
        }
        if (hidden) Text(environmentLabel, style = MaterialTheme.typography.titleSmall)
SettingsCard {
        Text("Observation: " + detail.readState.explanation,
            style = MaterialTheme.typography.bodyMedium)
        // Ordinary actions two across (shared ResponsiveActionGroup); environment tools follow.
        if (!hidden && (onReviewStartStop != null || onOpenOwningList != null || onRefreshOwningList != null))
            DetailActions(listOfNotNull(onReviewStartStop, onOpenOwningList, onRefreshOwningList).size) { cell ->
                if (onReviewStartStop != null) {
                    // Start/Stop uses the already-owned review and exact-account mutation
                    // gates on the Transfers screen. This button only selects the job.
                    Button(onClick = onReviewStartStop,
                        modifier = cell.semantics {
                            contentDescription = "Review Start or Stop for " +
                                "${detail.observation?.displayName ?: "this transfer"} on $environmentLabel"
                        }) {
                        GlyphLabel(R.drawable.chunks_glyph_play, "Review Start / Stop")
                    }
                }
                if (onOpenOwningList != null) OutlinedButton(onClick = onOpenOwningList, modifier = cell) {
                    GlyphLabel(R.drawable.chunks_glyph_transfers, "Open " + environmentLabel + " transfers")
                }
                if (onRefreshOwningList != null) OutlinedButton(onClick = onRefreshOwningList, modifier = cell) {
                    GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh " + environmentLabel)
                }
            }
}
        // A file list those controls read for this exact job also informs its media type (on device only).
        if (!hidden && exactServerOperations != null) io.github.gamesbyian.chunks.media.ProvideDetailFileEvidence(
            detail.observation?.key, detail.observation?.originalName, exactServerOperations)
        if (!hidden) localOperations?.invoke()
        if (!hidden && onOpenOwningList == null && detail.observation != null) {
            Text("This transfer is listed here for reference. Sign in to its own client " +
                "to change it.", style = MaterialTheme.typography.bodyMedium)
        }
        if (!hidden) {
            detail.observation?.let { transfer ->
                if (detail.readState != TransferDetailReadState.CURRENT) {
                    Text(
                        "Last-known transfer facts only. Status, progress and rates may have changed. " +
                            "Refresh the owning client before reviewing an action.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (detail.observation == null) {
                Text("No currently displayable details from this exact client.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!hidden && onInspectStall != null) SettingsCard {
            Text("Why is this transfer inactive?", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text("Read-only check of this exact transfer on its signed-in remote client. " +
                "No Start, retry, file changes or cleanup will occur.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = onInspectStall,
                enabled = !stallCheckInProgress,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                    contentDescription = if (stallCheckInProgress)
                        "Inspecting this transfer on $environmentLabel without changing it"
                        else "Inspect this transfer on $environmentLabel without changing it"
                    stateDescription = if (stallCheckInProgress) "In progress" else "Ready, read only"
                }
            ) {
                GlyphLabel(R.drawable.chunks_glyph_scan, if (stallCheckInProgress) "Inspecting exact transfer…" else "Inspect transfer state")
            }
            Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                stallCheckError?.let { error ->
                    SelectableDetailText(copyOwner, error) {
                        Text(error, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                stallReport?.takeIf { it.hash.equals(detail.key.infoHash, ignoreCase = true) }?.let { report ->
                    val values = listOf(
                        report.explanation(),
                        "Remote client requested Start: ${report.started}; engine active: ${report.active}; " +
                            "torrent open: ${report.open}; metadata placeholder: " +
                            "${report.awaitingMetadata?.toString() ?: "unknown"}; " +
                            "hash checking: ${report.hashChecking?.toString() ?: "unknown"}; " +
                            "hash-check failure: ${report.hashCheckFailed?.toString() ?: "unknown"}; " +
                            "hashing phase: ${report.hashingPhase?.toString() ?: "unknown"}.",
                        "Client message classification: ${report.messageClass.name}. Raw messages and tracker details are withheld.",
                        "This is a momentary engine observation, not proof of peer bytes or storage writes."
                    )
                    SelectableDetailText(copyOwner, report) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            values.forEachIndexed { index, value ->
                                Text(value, style = if (index == 0) MaterialTheme.typography.bodyMedium
                                    else MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    CopyDetailValue(copyOwner, "Copy transfer state check", values.joinToString("\n"))
                }
            }
        }
        if (!hidden) {
            OutlinedButton(
                onClick = { technicalDetailsOpen.value = !technicalDetailsOpen.value },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics {
                        contentDescription = if (technicalDetailsOpen.value)
                            "Hide technical details for this transfer"
                        else "Show technical details for this transfer"
                        stateDescription = if (technicalDetailsOpen.value) "Expanded" else "Collapsed"
                    }
            ) {
                GlyphLabel(R.drawable.chunks_glyph_info, if (technicalDetailsOpen.value) "Hide technical details" else "Show technical details")
            }
        }
        if (!hidden && technicalDetailsOpen.value) SettingsCard {
            SelectableDetailText(copyOwner, detail.key) {
                val label = if (detail.key.environment == EnvironmentSnapshots.LOCAL) "Local transfer ID" else "Exact infohash"
                Text("$label: ${detail.key.displayedClientId}", style = MaterialTheme.typography.bodySmall)
            }
            val observation = detail.observation
            if (copyOwner != null && observation != null)
                TransferDetailCopyMenu(copyOwner, observation, detail.observedAtEpochMillis)
            // Two instances on one host share a short name only if unique; technical
            // details still prove exactly which client this observation belongs to.
            exactEnvironmentLabel?.takeIf { it != environmentLabel }?.let {
                Text("Exact client: $it", style = MaterialTheme.typography.bodySmall)
            }
            val dates = listOfNotNull(
                observation?.addedAtEpochMillis?.let { "Added" to it },
                observation?.finishedAtEpochMillis?.let { "Finished" to it },
                detail.observedAtEpochMillis?.let { "Last observed" to it }
            )
            if (dates.isNotEmpty()) SelectableDetailText(copyOwner, dates) {
                Column {
                    val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
                    dates.forEach { (label, timestamp) ->
                        Text("$label: ${format.format(Date(timestamp))}", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.exactValues { time(label, timestamp) })
                    }
                }
            }
            Text("Capabilities in this client", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text("Read-only evidence. An advertised or built-in capability does not prove a command succeeded.",
                style = MaterialTheme.typography.bodySmall)
            if (onCheckCapabilities != null) {
                OutlinedButton(
                    onClick = onCheckCapabilities,
                    enabled = !capabilityCheckInProgress,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                        contentDescription = if (capabilityCheckInProgress)
                            "Checking capabilities for $environmentLabel"
                        else "Check capabilities for $environmentLabel"
                        stateDescription = if (capabilityCheckInProgress) "In progress" else "Ready, read only"
                    }
                ) {
                    GlyphLabel(R.drawable.chunks_glyph_scan, if (capabilityCheckInProgress) "Checking capabilities…"
                        else "Check client capabilities")
                }
            }
            // The container stays mounted while a probe is in flight. TalkBack
            // receives the replacement evidence/failure; stale prior probe
            // results cannot be silently represented as this attempt's result.
            Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                capabilityCheckError?.let { error ->
                    SelectableDetailText(copyOwner, error) {
                        Text("Capability check could not be completed: $error",
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                val visibleCapabilities = detail.operations.filter { it.operation != EnvironmentOperation.LIST }
                if (visibleCapabilities.isNotEmpty()) SelectableDetailText(copyOwner, visibleCapabilities) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        visibleCapabilities.forEach { operation ->
                            Text(detailFact(operation.operation.label + ": ", operation.explanation, strongLabel = true),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

/** Status, progress and traffic first, drawn exactly as on the transfer card. Every word stays in the facts below. */
@Composable
private fun TransferDetailStatus(transfer: UnifiedTransferObservation, fresh: Boolean) {
    val tone = combinedStatusTone(transfer)
    transfer.progressPpm?.let {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ChunkedProgressBar(it / 1_000_000f, Modifier.weight(1f), tone = tone, fresh = fresh, height = ChunksProgressStyle.DetailHeight,
                chunkEnds = TransferProgressChunks.of(transfer.privateRecordKey))
            Text("${it / 10_000}%", style = TransferTitleStyle, maxLines = 1)
        }
    }
    // Only what the bar can't say itself. The full reported state is with the facts below.
    val note = listOfNotNull(when {
        transfer.hasError -> "Error reported"
        transfer.metadataPending == true -> if (transfer.started == false) "Stopped, waiting for metadata" else "Waiting for metadata"
        transfer.started == false -> "Stopped"
        transfer.progressPpm == null -> "Progress unknown"
        else -> null
    }, if (fresh) null else "Last known").joinToString(" · ")
    if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall,
        color = if (transfer.hasError) MaterialTheme.colorScheme.error else ChunksColors.TextSecondary)
    if (transfer.downloadBytesPerSecond != null || transfer.uploadBytesPerSecond != null)
        TransferMetrics(transfer.downloadBytesPerSecond, transfer.uploadBytesPerSecond,
            ratioThousandths = transfer.ratioThousandths, peers = transfer.peers, fresh = fresh)
}

@Composable
private fun TransferDetailFacts(transfer: UnifiedTransferObservation) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // The original name is stated once, beside the rename control above.
        Text(transferAtAGlance(transfer), style = MaterialTheme.typography.bodyMedium)
        val state = when (transfer.started) {
            true -> "Start state set; peer activity has not been verified."
            false -> "Stopped in the last observed list."
            null -> "Start/Stop state unknown."
        }
        Text(state, style = MaterialTheme.typography.bodyMedium)
        val progress = transfer.progressPpm?.let {
            String.format(Locale.ROOT, "%.1f%%", it / 10_000.0)
        } ?: "unknown"
        Text(detailFact("Progress: ", progress), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { percent("Progress", transfer.progressPpm) })
        Text(detailFact("Size: ", (transfer.sizeBytes?.let { io.github.gamesbyian.chunks.model.Units.bytes(it) }
            ?: "unknown")), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { bytes("Size", transfer.sizeBytes) })
        Text(detailFact("Save folder reported by engine: ",
            (transfer.reportedSaveFolder ?: "not reported")),
            style = MaterialTheme.typography.bodyMedium)
        Text("A reported folder does not confirm those files exist, are accessible, or may be deleted.",
            style = MaterialTheme.typography.bodySmall)
        // A remote client's own completed payload can be handed to Sonarr or Radarr as a Copy-only scan.
        val reportedFolder = transfer.reportedSaveFolder?.takeIf { it.isNotBlank() }
        if (reportedFolder != null && transfer.progressPpm == 1_000_000 &&
            transfer.key.environment != EnvironmentSnapshots.LOCAL)
            io.github.gamesbyian.chunks.MediaManagerDetailsHandoff(reportedFolder, transfer.originalName,
                transfer.key.infoHash.takeIf { it.length == 40 })
        Text(detailFact("Download rate: ", (transfer.downloadBytesPerSecond?.let {
            io.github.gamesbyian.chunks.model.Units.bytes(it) + "/s"
        } ?: "not reported")), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { rate("Download rate", transfer.downloadBytesPerSecond) })
        Text(detailFact("Upload rate: ", (transfer.uploadBytesPerSecond?.let {
            io.github.gamesbyian.chunks.model.Units.bytes(it) + "/s"
        } ?: "not reported")), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { rate("Upload rate", transfer.uploadBytesPerSecond) })
        Text(detailFact("Peers: ", (transfer.peers?.toString() ?: "not reported")),
            style = MaterialTheme.typography.bodyMedium)
        Text(detailFact("Share ratio: ", (transfer.ratioThousandths?.let {
            String.format(Locale.ROOT, "%.2f", it / 1_000.0)
        } ?: "not reported")), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.exactValues { ratio("Share ratio", transfer.ratioThousandths?.toLong()) })
        if (transfer.hasError) {
            Text("An error was reported. Inspect the owning engine for its cause.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error)
        }
    }
}

/** One fact in the same words as before: quiet label, strong value. */
@Composable
private fun detailFact(label: String, value: String, strongLabel: Boolean = false) = androidx.compose.ui.text.buildAnnotatedString {
    val quiet = androidx.compose.ui.text.SpanStyle(color = ChunksColors.TextSecondary)
    val strong = androidx.compose.ui.text.SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
    append(label)
    addStyle(if (strongLabel) strong else quiet, 0, label.length)
    append(value)
    addStyle(if (strongLabel) quiet else strong, label.length, length)
}

/** Two across, or the whole row for a single action whose label names a client. */
@Composable
private fun DetailActions(count: Int, content: @Composable (Modifier) -> Unit) =
    if (count > 1) ResponsiveActionGroup(maxColumns = 2, content = content)
    else content(Modifier.fillMaxWidth().heightIn(min = 48.dp))

/**
 * User-facing state is derived only from the same exact-environment observation
 * as the technical facts. Rates are reports, not verified peer-byte movement;
 * a started flag never establishes seeding or successful download.
 */
internal fun transferAtAGlance(transfer: UnifiedTransferObservation): String = when {
    transfer.hasError -> "Needs attention: an error was reported."
    transfer.metadataPending == true && transfer.started == false -> "Stopped; magnet metadata pending."
    transfer.metadataPending == true -> "Fetching magnet metadata; payload progress unknown."
    transfer.progressPpm == 1_000_000 && transfer.started == false ->
        "Download complete; stopped in the last report."
    transfer.started == false -> "Stopped in the last report."
    transfer.progressPpm == 1_000_000 && (transfer.uploadBytesPerSecond ?: 0L) > 0L ->
        "Download complete; upload activity reported."
    transfer.progressPpm == 1_000_000 ->
        "Download complete; sharing activity not confirmed."
    (transfer.downloadBytesPerSecond ?: 0L) > 0L -> "Download activity reported."
    transfer.started == true -> "Started; download activity not confirmed."
    else -> "Current activity unknown."
}
