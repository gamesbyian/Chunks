package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.Manifest
import android.content.Context
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.os.StatFs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTrackerRepairOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.UniversalAddDisplayProjector
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.snapshots.LocalInventorySnapshotPanel
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities
import io.github.gamesbyian.chunks.snapshots.applyLocalSnapshotAlias
import io.github.gamesbyian.chunks.snapshots.SnapshotSettingsCapture
import io.github.gamesbyian.chunks.model.LocalAddStoragePreflight
import io.github.gamesbyian.chunks.model.LocalAddStoragePlanner
import io.github.gamesbyian.chunks.model.LocalFolderInventoryProbe
import io.github.gamesbyian.chunks.model.LocalInventoryFreshness
import io.github.gamesbyian.chunks.model.LocalProgressHistory
import io.github.gamesbyian.chunks.model.payloadWait
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import io.github.gamesbyian.chunks.model.LocalQueueCatalog
import io.github.gamesbyian.chunks.model.LocalQueueFilter
import io.github.gamesbyian.chunks.model.LocalQueueOrder
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestorePreviewPanel
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotPriorityRestore
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreReview
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreReview
import io.github.gamesbyian.chunks.snapshots.SnapshotLocalBatchRestoreV1
import io.github.gamesbyian.chunks.snapshots.SnapshotLocalBatchRecoveryV1
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryReview
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestoreFingerprint
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotVerifiedTorrentDocumentV1
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreJournalV1
import io.github.gamesbyian.chunks.snapshots.AndroidSnapshotRestoreJournalStore
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreOnceV1
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.model.LocalBatchLifecycle
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.seeding.shownNote

// A2611-02: the Local screen's supporting composables, moved unchanged out of LocalEngineScreen.kt.
/** Latest local action outcome, announced to accessibility services once per change. */
@Composable
internal fun LocalOutcomeNotice(
    text: String,
    /** Refused, uncertain or failed: shown with a text label and warning edge, not colour alone. */
    needsAttention: Boolean = false,
    /** Optional view-only follow-up, e.g. showing the exact newly added transfer. */
    actionLabel: String? = null,
    onAction: () -> Unit = {}
) {
    // Fully qualified to keep the shared import block untouched.
    androidx.compose.material3.Surface(
        color = ChunksColors.SurfaceRaised,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        border = if (needsAttention) androidx.compose.foundation.BorderStroke(2.dp, ChunksColors.Yellow)
            else androidx.compose.foundation.BorderStroke(1.dp, ChunksColors.Outline),
        // Merge the text into the live-region node so its change is announced.
        modifier = Modifier.fillMaxWidth()
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // The label carries the tone in words (and is spoken first), so it
            // never depends on the warning colour alone.
            if (needsAttention) Text(tr("common.needs_attention", "Needs attention"), color = ChunksColors.Yellow,
                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            Text(text, color = ChunksColors.Text, style = MaterialTheme.typography.bodyMedium)
            if (actionLabel != null) OutlinedButton(onClick = onAction,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(actionLabel) }
        }
    }
}

@Composable
internal fun LocalAddReview(
    preview: LocalMetainfoPreview,
    destination: File,
    startAfterAdd: Boolean = false,
    storagePreflight: LocalAddStoragePreflight? = null,
    /** What Smart Seeding will apply on this device; null when no rule store is readable. */
    seeding: io.github.gamesbyian.chunks.seeding.SeedingResolution? = null
) {
    val small = MaterialTheme.typography.bodySmall
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("local_engine_parts.torrent_details", "Torrent details"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(tr("local_engine_parts.size", "Size {sizeBytes}", Units.bytes(preview.sizeBytes)), style = small,
            modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), preview.sizeBytes) })
        Text(tr("local_engine_parts.folder", "Folder: {absolutePath}", destination.absolutePath), style = small)
        seeding?.let { s ->
            Text(tr("local_engine_parts.seeding", "Seeding: {source} · {policyDescribe}", when (s.source) {
                io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.RULE -> tr("local_engine_parts.rule", "rule")
                else -> tr("local_engine_parts.default_for_this_device", "default for this device")
            }, s.policy.describe()), style = small)
            s.reasons.firstOrNull()?.let { Text(it, style = small) }
            if (s.conflicts.isNotEmpty()) Text(tr("local_engine_parts.other_matching_rules_not_used",
                "Other matching rules not used: {conflicts}",
                s.conflicts.joinToString()), style = small)
        }
        val space = storagePreflight
        if (space == null) Text(tr("local_engine_parts.checking_the_chosen_download_volume_and_folder",
            "Checking the chosen download volume and folder…"), style = small)
        else {
            Text(space.availableVolumeBytes?.let { tr("local_engine_parts.free_on_this_volume",
                "Free on this volume: {value}",
                Units.bytes(it)) }
                ?: tr("local_engine_parts.free_space_on_this_volume_could_not", "Free space on this volume could not be measured."), style = small,
                modifier = Modifier.exactValues { space.availableVolumeBytes?.let { bytes(tr("common.available", "Available"), it) } })
            space.volumeLimit?.let { volume ->
                Text(tr("local_engine_parts.volume_warning_limit",
                    "Volume warning limit: {limit}{allocated}",
                    Units.bytes(volume.limit), (volume.allocated?.let {
                    tr("local_engine_parts.used_by_the_listed_folders", " · {value} used by the listed folders", Units.bytes(it)) } ?: tr("local_engine_parts.use_is_unknown",
                        " · use is unknown"))), style = small)
            }
            space.folderCapBytes?.let { cap ->
                Text(tr("local_engine_parts.folder_limit",
                    "Folder limit: {cap}{projectedLogicalMaximum}",
                    Units.bytes(cap), (space.projectedLogicalMaximum?.let {
                    tr("local_engine_parts.up_to_with_this_torrent", " · up to {value} with this torrent", Units.bytes(it)) } ?: tr("local_engine_parts.the_folder_could_not_be_fully_measured",
                        " · the folder could not be fully measured"))),
                    style = small)
            }
            Text(tr("local_engine_parts.estimates_only_no_space_is_reserved_and",
                "Estimates only: no space is reserved, and file choices or other apps change the result."), style = small)
        }
        Text(if (startAfterAdd) tr("local_engine_parts.the_transfer_is_added_stopped_verified_then",
            "The transfer is added stopped, verified, then started.")
            else tr("local_engine_parts.it_is_added_stopped_nothing_downloads_until",
                "It is added stopped. Nothing downloads until you press Start."), style = small)
        browserTrackerNotice(preview.browserTrackerCount)?.let { Text(it, style = small) }
    }
}

/** What can go wrong with this exact Add. Always visible; nothing here blocks or deletes anything by itself. */
@Composable
internal fun LocalAddCautions(
    preview: LocalMetainfoPreview, storagePreflight: LocalAddStoragePreflight?,
    /** Foreign partial files next to the declared names; reuse only on explicit choice. */
    recovery: io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan.Offer? = null,
    useRecovery: Boolean = false, enabled: Boolean = true, onUseRecovery: (Boolean) -> Unit = {}
) {
    val small = MaterialTheme.typography.bodySmall
    val error = MaterialTheme.colorScheme.error
    storagePreflight?.let { space ->
        if (space.additionalBytesExceedFree == true) Text(tr("local_engine_parts.not_enough_free_space_for_the_whole",
            "Not enough free space for the whole torrent{availableVolumeBytes}. Choose fewer files or free space first.",
            (space.availableVolumeBytes?.let { ": " + Units.bytes(it) + " free" } ?: "")), color = error)
        space.customWarnings(space.torrentBytes, tr("local_engine_parts.the_entire_torrent", "the entire torrent")).forEach { Text(it, style = small) }
        if (space.volumeLimit?.wouldExceed(space.torrentBytes) == true)
            Text(tr("local_engine_parts.the_whole_torrent_could_exceed_your_limit",
                "The whole torrent could exceed your limit for this volume."), color = error)
        if (space.projectedCapExceeded == true) Text(tr("local_engine_parts.the_whole_torrent_could_exceed_your_limit_2",
            "The whole torrent could exceed your limit for this folder."), color = error)
    }
    if (preview.trackerCount == 0) Text(tr("local_engine_parts.this_torrent_lists_no_tracker_so_peers",
        "This torrent lists no tracker, so peers can only be found through DHT (if turned on) or its web sources."), color = error, style = small)
    if (recovery != null) ForeignPartialRecoveryPanel(recovery, useRecovery, enabled, onUseRecovery)
}

private fun stateLabel(transfer: LocalTransferStatus): String = when {
    transfer.error != null -> tr("common.error", "Error")
    transfer.stopped -> tr("common.stopped_2", "Stopped")
    transfer.waitingForSlot -> when (transfer.state) {
        LocalTransferState.SEEDING, LocalTransferState.FINISHED -> tr("common.waiting_to_seed", "Waiting to seed")
        LocalTransferState.DOWNLOADING -> tr("common.waiting_to_download", "Waiting to download")
        else -> tr("common.waiting_in_queue", "Waiting in queue")
    }
    transfer.state == LocalTransferState.CHECKING && transfer.stopsAfterCheck -> CHECKING_STAYS_STOPPED
    transfer.state == LocalTransferState.CHECKING -> tr("common.checking_existing_data", "Checking existing data")
    !transfer.metadataKnown || transfer.state == LocalTransferState.DOWNLOADING_METADATA -> tr("common.fetching_metadata",
        "Fetching metadata")
    transfer.state == LocalTransferState.DOWNLOADING -> tr("common.downloading", "Downloading")
    transfer.state == LocalTransferState.SEEDING || transfer.state == LocalTransferState.FINISHED -> tr("common.sharing", "Sharing")
    else -> tr("common.unknown_2", "Unknown")
}

/** Colour family for the state above; always shown next to its label. */
private fun stateTone(transfer: LocalTransferStatus): ChunksTone = when {
    transfer.error != null -> ChunksTone.ERROR
    transfer.stopped || transfer.waitingForSlot -> ChunksTone.PAUSED
    transfer.state == LocalTransferState.SEEDING || transfer.state == LocalTransferState.FINISHED -> ChunksTone.COMPLETE
    transfer.state == LocalTransferState.UNKNOWN -> ChunksTone.INACTIVE
    transfer.state == LocalTransferState.CHECKING -> ChunksTone.CHECKING
    else -> ChunksTone.ACTIVE
}

@Composable
internal fun LocalTransferCard(
    transfer: LocalTransferStatus,
    busy: Boolean,
    onToggle: () -> Unit,
    onRemove: () -> Unit,
    onRemoveData: (() -> Unit)? = null,
    previewRemoveData: (suspend (LocalTransferStatus) -> LocalDeleteDataPreview)? = null,
    files: List<LocalTransferFile>? = null,
    filesShown: Boolean = false,
    onShowFiles: () -> Unit = {},
    onFileWanted: (LocalTransferFile, Boolean) -> Unit = { _, _ -> },
    onBatchFileWanted: ((List<LocalTransferFile>, Boolean) -> Unit)? = null,
    onFilePriority: ((LocalTransferFile, Int) -> Unit)? = null,
    onFocusEpisodes: ((LocalEpisodeFocusPlanner.Plan) -> Unit)? = null,
    finishInOrder: (@Composable (List<LocalTransferFile>) -> Unit)? = null,
    alias: String? = null,
    onSaveAlias: ((String?) -> Boolean)? = null,
    onPrepareRemote: (() -> Unit)? = null,
    move: (@Composable () -> Unit)? = null,
    onRepairTrackers: (() -> Unit)? = null,
    observedGrowth: LocalProgressHistory.ObservedDelta? = null,
    /** The Smart Seeding snapshot the local device controller stored; null before it has seen this transfer. */
    seeding: io.github.gamesbyian.chunks.seeding.SeedingController.Assignment? = null,
    /** The engine status read failed; rates are from the last confirmed read. */
    stale: Boolean = false,
    /** The screen's DHT setting; never read from preferences during composition. */
    dhtEnabled: Boolean = false,
    definitionReview: (@Composable () -> Unit)? = null,
    /** Similar Transfers in this card's details; null hides it. */
    similar: (@Composable () -> Unit)? = null,
    requestTrackers: (@Composable () -> Unit)? = null
) {
    // An open confirmation belongs to the identity the user reviewed, not
    // just a hash that may now describe a moved or changed transfer. A stale
    // inventory or another pending action also requires a fresh review.
    var confirmRemove by remember(transfer.infoHash, transfer.name, transfer.savePath,
        transfer.nativeReviewToken, busy) { mutableStateOf(false) }
    var confirmHandoff by remember(transfer.infoHash, transfer.verifiedV2Identity, transfer.nativeReviewToken, busy) { mutableStateOf(false) }
    // Read-only disclosure remains bound to the exact job and Save to location.
    var diagnosticsOpen by rememberSaveable(transfer.infoHash, transfer.name, transfer.savePath) {
        mutableStateOf(false)
    }
    val percent = transfer.progressPpm / 10_000
    Card(Modifier.fillMaxWidth(), shape = TransferShapes.card(rememberLocalTransferKey(transfer))) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val artMaxWidth = minOf(maxWidth * 0.32f, 112.dp,
                    (maxWidth - 164.dp).coerceAtLeast(48.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TransferRowArtwork(rememberLocalTransferKey(transfer), transfer.name,
                        modifier = Modifier.testTag("local-card-artwork"),
                        height = if (diagnosticsOpen) 112.dp else 80.dp,
                        maxWidth = artMaxWidth)
                    Column(Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(alias ?: transfer.name, style = TransferTitleStyle,
                    // Keep local cards as scannable as the already bounded remote
                    // and Combined rows. Expanded details reveal the full title.
                    // TalkBack always gets the entire exact visible display name.
                    maxLines = if (diagnosticsOpen) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = alias ?: transfer.name
                    })
            if (diagnosticsOpen) {
                if (alias != null) {
                    Text(tr("common.original_torrent", "Original torrent: {transferName}", transfer.name),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically) {
                StatusPill(stateLabel(transfer), stateTone(transfer))
                Text(tr("local_engine_parts.peers", "{percent}% · {peers} peers", percent, transfer.peers), fontWeight = FontWeight.Bold)
            }
                    }
                }
            }
            // Progress, rates and byte counts use the full card width beneath the artwork.
            if (transfer.metadataKnown) ChunkedProgressBar(
                progress = transfer.progressPpm / 1_000_000f,
                tone = stateTone(transfer),
                fresh = !stale,
                chunkEnds = TransferProgressChunks.of(rememberLocalTransferKey(transfer)),
                shape = TransferProgressChunks.shape(rememberLocalTransferKey(transfer)),
                modifier = Modifier.fillMaxWidth().testTag("local-card-progress")
                    .semantics { stateDescription = tr("local_engine_parts.percent_complete", "{percent} percent complete", percent) }
            ) else Text(tr("local_engine_parts.progress_unknown_until_torrent_metadata_arrives",
                "Progress unknown until torrent metadata arrives"),
                style = MaterialTheme.typography.bodySmall)
            transfer.deferredStartNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            transfer.error?.let { problem ->
                Text(problem, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (!transfer.metadataKnown && transfer.error == null && !transfer.stopped)
                Text(tr("local_engine_parts.no_file_data_is_downloaded_until_the",
                    "No file data is downloaded until the torrent's description arrives."),
                    style = MaterialTheme.typography.bodySmall)
            if (!transfer.stopped) {
                // The libtorrent status sample is an instantaneous estimate;
                // unlike the independent observed-growth window below, it
                // must not be presented as verified bytes or a lasting trend.
                Text((if (stale) tr("local_engine_parts.last_read_payload", "Last read payload") else tr("local_engine_parts.live_payload", "Live payload")) +
                    (Units.timeLeft(transfer.wantedBytes - transfer.doneBytes,
                        transfer.downloadPayloadRateBytesPerSecond.toLong())
                        ?.takeIf { transfer.metadataKnown && !stale }?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.labelMedium, color = ChunksColors.TextSecondary)
                TransferMetrics(transfer.downloadPayloadRateBytesPerSecond.toLong(),
                    transfer.uploadPayloadRateBytesPerSecond.toLong(), Modifier.exactValues {
                        rate(tr("common.download", "Download"), transfer.downloadPayloadRateBytesPerSecond.toLong())
                        rate(tr("common.upload", "Upload"), transfer.uploadPayloadRateBytesPerSecond.toLong())
                    }, fresh = !stale)
            }
            if (diagnosticsOpen) {
                requestTrackers?.invoke()
                definitionReview?.invoke()
                LocalTrackerSummaryText.describe(transfer.trackers, transfer.stopped, dhtEnabled)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                seeding?.let { SeedingSnapshotSummary(transfer.localRecordIdentity(), it) }
            }
            if (diagnosticsOpen) Units.finishedIn(transfer.addedAtEpochMillis, transfer.finishedAtEpochMillis,
                transfer.progressPpm.takeIf { transfer.metadataKnown })?.let { Text(tr("common.finished_in", "Finished in {value}", it), style = MaterialTheme.typography.bodySmall) }
            // totalWantedDone is hash-verified completed payload; allTimeDownload
            // is a libtorrent network counter and may exclude HTTPS web seeds.
            val verifiedText = tr("local_engine_parts.verified_on_disk_of_shared",
                "Verified on disk {doneBytes} of {wantedBytes} · Shared {payloadUploadedBytes}",
                Units.bytes(transfer.doneBytes), Units.bytes(transfer.wantedBytes), Units.bytes(transfer.payloadUploadedBytes))
            val exactBytes = Modifier.exactValues {
                bytes(tr("local_engine_parts.verified_on_disk", "Verified on disk"), transfer.doneBytes)
                bytes(tr("common.wanted", "Wanted"), transfer.wantedBytes)
                bytes(tr("local_engine_parts.shared", "Shared"), transfer.payloadUploadedBytes)
            }
            val diagnosticsModifier = Modifier.heightIn(min = 48.dp).semantics {
                contentDescription = if (diagnosticsOpen)
                    tr("local_engine_parts.hide_diagnostics_for_on_this_device",
                        "Hide diagnostics for {transferName} on this device",
                        transfer.name)
                else tr("local_engine_parts.more_details_for_on_this_device",
                    "More details for {transferName} on this device",
                    transfer.name)
                stateDescription = if (diagnosticsOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
            }
            val diagnosticsLabel = if (diagnosticsOpen) tr("common.hide_details", "Hide details") else tr("common.more_details", "More details")
            // Thin collapsed cards: at ordinary text sizes the disclosure shares the
            // verified-bytes line instead of a full-width row on every card.
            if (LocalDensity.current.fontScale < 1.5f) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(verifiedText, style = MaterialTheme.typography.bodySmall,
                        modifier = exactBytes.weight(1f))
                    androidx.compose.material3.TextButton(
                        onClick = { diagnosticsOpen = !diagnosticsOpen },
                        modifier = diagnosticsModifier) { Text(diagnosticsLabel) }
                }
            } else {
                Text(verifiedText, style = MaterialTheme.typography.bodySmall, modifier = exactBytes)
                OutlinedButton(
                    onClick = { diagnosticsOpen = !diagnosticsOpen },
                    modifier = diagnosticsModifier.fillMaxWidth()
                ) { Text(diagnosticsLabel) }
            }
            if (diagnosticsOpen) {
            // Presentation only, keyed by the exact local job; never reads or changes payload files.
            val mediaKey = rememberLocalTransferKey(transfer)
            // Metadata may still be missing; the list name can be set all the same.
            if (mediaKey == null && onSaveAlias != null)
                TransferNameRow(TransferNaming(transfer.name, transfer.infoHash, alias, onSaveAlias))
            mediaKey?.let { key ->
                // Files are listed only after the person opens them; until then no local evidence.
                val localMedia = files?.let { rememberLocalCompletedMediaFiles(transfer.savePath, it) }
                TransferMediaDetailSection(key, transfer.name, localFiles = localMedia,
                    naming = onSaveAlias?.let { TransferNaming(transfer.name, transfer.infoHash, alias, it) })
            }
            similar?.invoke()
            if (transfer.payloadDownloadedBytes > 0L) {
                Text(tr("local_engine_parts.network_payload_counter",
                    "Network payload counter {payloadDownloadedBytes}",
                    Units.bytes(transfer.payloadDownloadedBytes)),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.exactValues { bytes(tr("local_engine_parts.network_payload_counter_2", "Network payload counter"), transfer.payloadDownloadedBytes) })
            }
            // Derived only from two or more successful native status reads,
            // never from the Started flag, an RPC acknowledgement or a stale UI.
            observedGrowth?.let { sample ->
                Text(tr("local_engine_parts.observed_over_s_hash_verified_on_disk",
                    "Observed over {sampleSeconds}s: +{verifiedBytes} hash-verified on disk · +{peerPayloadBytes} peer-network " +
                    "payload · +{uploadedBytes} uploaded",
                    sample.seconds, Units.bytes(sample.verifiedBytes), Units.bytes(sample.peerPayloadBytes), Units.bytes(sample.uploadedBytes)),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.exactValues {
                        bytes(tr("local_engine_parts.hash_verified_on_disk", "Hash-verified on disk"), sample.verifiedBytes)
                        bytes(tr("local_engine_parts.peer_network_payload", "Peer-network payload"), sample.peerPayloadBytes)
                        bytes(tr("common.uploaded", "Uploaded"), sample.uploadedBytes)
                    })
                if (!transfer.stopped && sample.verifiedBytes == 0L &&
                    sample.peerPayloadBytes == 0L && transfer.progressPpm < 1_000_000) {
                    val reason = transfer.payloadWait() ?: when {
                        transfer.downloadPayloadRateBytesPerSecond > 0 -> tr("local_engine_parts.the_latest_reading_shows_incoming_payload",
                            "The latest reading shows incoming payload.")
                        else -> tr("local_engine_parts.no_verified_or_peer_network_byte_growth",
                            "No verified or peer-network byte growth during this sample. That is not proof of a permanent stall; " +
                            "{peersNow, select, yes {no peers are connected. Check trackers and DHT.} other {connected peers may have " +
                            "no needed pieces. Check availability and requests.}}",
                            sample.peersNow == 0)
                    }
                    Text(reason, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!transfer.stopped && transfer.uploadOnly && transfer.metadataKnown && transfer.uploadOnlyChosen) {
                Text(tr("local_engine_parts.upload_only_your_choice_sharing_verified_pieces",
                    "Upload only (your choice): sharing verified pieces, requesting none. Turn it off in Upload only… to continue " +
                    "downloading."), style = MaterialTheme.typography.bodySmall)
            } else if (!transfer.stopped && transfer.uploadOnly && transfer.metadataKnown) {
                Text(tr("local_engine_parts.running_in_upload_only_mode_libtorrent_is",
                    "Running in upload-only mode: libtorrent is not requesting file pieces. This can follow a disk write error; " +
                    "inspect the error above and available storage."),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            } else if (!transfer.stopped && !transfer.waitingForSlot && transfer.peers == 0 &&
                transfer.progressPpm < 1_000_000) {
                Text(if (!transfer.metadataKnown)
                    tr("local_engine_parts.no_peers_yet_magnet_metadata_cannot_arrive",
                        "No peers yet. Magnet metadata cannot arrive until a tracker or DHT supplies peers.")
                    else tr("local_engine_parts.running_but_0_peers_connected_check_trackers",
                        "Running, but 0 peers connected. Check trackers, DHT, VPN/firewall and live seed availability. Starting alone " +
                        "cannot produce bytes."),
                    style = MaterialTheme.typography.bodySmall)
            }
            } // Diagnostics are presentation-only; primary actions stay exposed.
            // Three tiles side by side split words at 200% text; stack them instead.
            val wideText = LocalDensity.current.fontScale >= 1.5f
            val tile: Modifier = if (wideText) Modifier.fillMaxWidth() else Modifier
            val actions: @Composable (Modifier) -> Unit = { each ->
                ActionTile(if (transfer.stopped) tr("common.start", "Start") else tr("common.stop", "Stop"),
                    if (transfer.stopped) ChunksColors.Green else ChunksColors.Purple,
                    onClick = onToggle, enabled = !busy,
                    modifier = each.semantics {
                        contentDescription = tr("local_engine_parts.on_this_device",
                            "{detail} on this device",
                            (if (transfer.stopped) tr("common.start_3", "Start ") else tr("common.stop_3", "Stop ")) +
                            transfer.name)
                    },
                    icon = if (transfer.stopped) R.drawable.chunks_glyph_play else R.drawable.chunks_glyph_stop,
                    stacked = !wideText, identity = tr("common.start_stop", "Start/Stop"))
                ActionTile(tr("common.remove_3", "Remove…"), RemovalColours.Keep, ink = RemovalColours.Ink, onClick = { confirmRemove = true },
                    enabled = !busy && !confirmRemove,
                    modifier = each.semantics {
                        contentDescription = tr("local_engine_parts.remove_transfer_from_this_device",
                            "Remove transfer {transferName} from this device",
                            transfer.name)
                    },
                    icon = R.drawable.chunks_glyph_remove, stacked = !wideText)
                if (transfer.metadataKnown) ActionTile(if (filesShown) tr("common.hide_files", "Hide files") else tr("common.files", "Files"),
                    ChunksColors.Cyan, onClick = onShowFiles, enabled = !busy,
                    modifier = each.semantics {
                        contentDescription = tr("local_engine_parts.on_this_device",
                            "{detail} on this device",
                            (if (filesShown) tr("local_engine_parts.hide_files_for", "Hide files for ") else tr("local_engine_parts.show_files_for",
                            "Show files for ")) +
                            transfer.name)
                    },
                    icon = R.drawable.chunks_glyph_folder, stacked = !wideText, identity = tr("common.files", "Files"))
            }
            if (wideText) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { actions(tile) }
            else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                actions(Modifier.weight(1f))
            }
            if (diagnosticsOpen && onRepairTrackers != null && transfer.stopped &&
                transfer.metadataKnown && transfer.trackers?.total == 0) {
                OutlinedButton(
                    onClick = onRepairTrackers,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(tr("local_engine_parts.repair_missing_trackers_from_original_torrent",
                    "Repair missing trackers from original .torrent…")) }
            }
            if (diagnosticsOpen && onPrepareRemote != null &&
                transfer.exportIdentity()?.v1 != null) {
                OutlinedButton(onClick = { confirmHandoff = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("local_engine_parts.copy_transfer_to_remote_client", "Copy Transfer to remote client…"))
                }
                if (confirmHandoff) {
                    if (transfer.verifiedV2Identity != null) Text(
                        tr("local_engine_parts.review_the_public_hybrids_v1_magnet_and",
                            "Review the public hybrid’s v1 magnet and name in rTorrent. This does not transfer its v2 identity, " +
                            "trackers or files. Private hybrids cannot use this route. The Local transfer stays here. No remote job " +
                            "is added until you confirm there."),
                        style = MaterialTheme.typography.bodySmall)
                    else Text(tr("local_engine_parts.chunks_opens_your_rtorrent_clients_add_review",
                        "Chunks opens your rTorrent client's Add review with this torrent's .torrent definition, including its " +
                        "tracker addresses. For private trackers these can contain your personal passkey; they are sent only to the " +
                        "remote client you are signed in to, and nothing is added until you confirm there. If the definition is " +
                        "unavailable, only the magnet identity is used, which may not find peers. No payload bytes move; the remote " +
                        "client downloads from peers itself. The local transfer is untouched."),
                        style = MaterialTheme.typography.bodySmall)
                    LocalTransferConfirmationActions(
                        confirmLabel = tr("local_engine_parts.review_remote_add", "Review remote Add"),
                        cancelLabel = tr("common.cancel", "Cancel"),
                        enabled = !busy,
                        onConfirm = { confirmHandoff = false; onPrepareRemote() },
                        onCancel = { confirmHandoff = false }
                    )
                }
            }
            move?.invoke()
            val fileMismatch = filesShown && !files.isNullOrEmpty() && !files.first().belongsTo(transfer)
            if (fileMismatch && !busy)
                Text(tr("local_engine_parts.the_transfer_or_its_files_changed_refresh",
                    "The transfer or its files changed. Refresh the file list before editing."))
            if (filesShown) LocalFileSelection(
                files, busy || fileMismatch, transferKey = transfer.infoHash,
                onFileWanted = { index, wanted ->
                    files?.singleOrNull { it.index == index }?.let { onFileWanted(it, wanted) }
                }, onBatchFileWanted = onBatchFileWanted,
                onFilePriority = onFilePriority,
                onFocusEpisodes = onFocusEpisodes,
                finishInOrder = if (fileMismatch) null else finishInOrder
            )
            if (filesShown && !fileMismatch && files != null) {
                val namingCopy = if (stale || busy || transfer.nativeReviewToken.isBlank()) null else DetailCopyOwner(
                    Triple(transfer.infoHash, transfer.nativeReviewToken, files)
                ) { !stale && !busy && filesShown }
                LocalFilesOnDiskCheck(transfer.infoHash, transfer.savePath, files, namingCopy)
                io.github.gamesbyian.chunks.media.ui.PlexNameCheck(
                    transfer.infoHash, remember(files) { files.map { it.path } }, copyOwner = namingCopy
                )
            }
            // On-demand container/track facts for the main completed media file; nothing is read
            // until "Inspect media" is tapped, and only through the verified completed-file gate.
            if (filesShown && files != null) {
                val inspectable = rememberLocalCompletedMediaFiles(transfer.savePath, files)
                val mediaCopy = if (stale || busy || transfer.nativeReviewToken.isBlank()) null else DetailCopyOwner(
                    Triple(transfer.infoHash, transfer.nativeReviewToken, files)
                ) { !stale && !busy && filesShown }
                io.github.gamesbyian.chunks.media.ui.LocalMediaInspectionPicker(inspectable, mediaCopy) {
                    mediaCopy?.current() == true
                }
            }
            if (confirmRemove) {
                var preview by remember { mutableStateOf<LocalDeleteDataPreview?>(null) }
                LaunchedEffect(onRemoveData != null, previewRemoveData != null) {
                    preview = try {
                        previewRemoveData?.invoke(transfer)
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        LocalDeleteDataPreview.Blocked(tr("common.payload_backing_could_not_be_reviewed",
                            "Payload backing could not be reviewed"))
                    }
                }
                val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                val canRemoveData = !busy && onRemoveData != null && preview is LocalDeleteDataPreview.Reviewed
                Text(tr("local_engine_parts.remove_from_this_device", "Remove from this device: {transferName}", transfer.name),
                    style = MaterialTheme.typography.titleSmall)
                Text(tr("common.infohash", "Infohash: {infoHash}", transfer.infoHash), style = MaterialTheme.typography.bodySmall)
                Text(tr("common.current_folder", "Current folder: {savePath}", transfer.savePath), style = MaterialTheme.typography.bodySmall)
                Text(tr("local_engine_parts.choose_what_to_remove_from_this_device",
                    "Choose what to remove from this device. Keeping data stops this torrent in Chunks, but leaves downloaded files " +
                    "in their current folder."))
                LocalTransferConfirmationActions(
                    confirmLabel = tr("common.remove_transfer_keep_data", "Remove transfer, keep data"),
                    cancelLabel = tr("common.cancel", "Cancel"),
                    enabled = !busy,
                    onConfirm = { confirmRemove = false; onRemove() },
                    onCancel = { confirmRemove = false },
                    colors = RemovalColours.button(files = false)
                )
                Button(
                    onClick = {
                        if (canRemoveData) confirmSensitive(tr("common.delete_this_transfers_files", "Delete this transfer's files")) {
                            confirmRemove = false
                            onRemoveData?.invoke()
                        }
                    },
                    enabled = canRemoveData,
                    colors = RemovalColours.button(files = true),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(if (!canRemoveData) tr("common.remove_transfer_and_data_unavailable", "Remove transfer and data (unavailable)")
                    else tr("common.remove_transfer_and_data", "Remove transfer and data")) }
                Text(if (onRemoveData != null && previewRemoveData != null && preview == null)
                    tr("local_engine_parts.checking_payload_backing", "Checking payload backing…") else localDeleteBackingText(preview),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Per-file download selection, bounded to one page even for huge multi-file torrents.
 * Unticking never deletes bytes already written. Page identity is scoped to the
 * transfer, not to a Compose list position or a periodically refreshed file list.
 */
@Composable
internal fun LocalFileSelection(
    files: List<LocalTransferFile>?,
    busy: Boolean,
    transferKey: String? = null,
    onBatchFileWanted: ((List<LocalTransferFile>, Boolean) -> Unit)? = null,
    onFilePriority: ((LocalTransferFile, Int) -> Unit)? = null,
    onFocusEpisodes: ((LocalEpisodeFocusPlanner.Plan) -> Unit)? = null,
    finishInOrder: (@Composable (List<LocalTransferFile>) -> Unit)? = null,
    /** F03.14 boundary-piece notes by native file index; null shows none. */
    sharedPieces: Map<Int, io.github.gamesbyian.chunks.engine.LocalSharedPieces.Note>? = null,
    copyOwner: DetailCopyOwner? = null,
    onFileWanted: (Int, Boolean) -> Unit
) {
    if (files == null) {
        Text(tr("common.loading_files", "Loading files…"), style = MaterialTheme.typography.bodySmall)
        return
    }
    var fileSearch by rememberSaveable(transferKey) { mutableStateOf("") }
    var requestedPage by remember(transferKey, files.size) { mutableStateOf(0) }
    // Keep the native file index on every matching row; never renumber a priority target.
    val searchResult = rememberMatchingFileIndices(files, fileSearch) { it.path }
    val matchedIndices = searchResult.orEmpty()
    val pageWindow = FilePages.selectLoaded(matchedIndices.size, requestedPage)
    val pageCount = pageWindow.count
    val page = pageWindow.number
    val pageFiles = matchedIndices.subList(pageWindow.firstIndex, pageWindow.endExclusive).map { files[it] }
    // Native download progress can change every second. Do not dismiss a
    // user's confirmation merely because doneBytes advances. Only a change
    // to file identity, total size or wanted selection invalidates review.
    val registration = files.firstOrNull()?.registration
    val reviewFingerprint = remember(files) {
        files.map { file ->
            listOf(file.index.toString(), file.path, file.sizeBytes.toString(),
                file.wanted.toString(), file.priority.toString())
        }
    }
    // Key pending confirmation to the exact review identity instead of
    // clearing it from an asynchronous LaunchedEffect, which could race a
    // newly clicked Select/Skip button on the first Compose frame.
    var pendingBatch by remember(transferKey, registration, fileSearch, page, reviewFingerprint) {
        mutableStateOf<Boolean?>(null)
    }
    var priorityEditorIndex by remember(transferKey, registration, fileSearch, page, reviewFingerprint) {
        mutableStateOf<Int?>(null)
    }
    var pendingEpisodeFocus by remember(transferKey, registration, reviewFingerprint) {
        mutableStateOf(false)
    }
    var selectingText by remember(transferKey, copyOwner?.generation, fileSearch, page, reviewFingerprint) {
        mutableStateOf(false)
    }
    val focusPlan = remember(files) { LocalEpisodeFocusPlanner.plan(files) }

    Text(tr("local_engine_parts.untick_a_file_to_skip_downloading_it",
        "Untick a file to skip downloading it. Already downloaded parts are kept."),
        style = MaterialTheme.typography.bodySmall)
    if (files.isNotEmpty()) {
        ClearableTransferSearchField(
            value = fileSearch,
            onValueChange = { selectingText = false; fileSearch = it; requestedPage = 0 },
            label = tr("common.search_this_transfers_files", "Search this transfer's files")
        )
        Text(if (searchResult == null) tr("common.searching_file_paths", "Searching file paths…") else
            tr("common.showing_of_file_paths_filtered",
                "Showing {matchedIndicesCount} of {filesCount} file paths{isNotBlank, select, yes { · filtered} other {}}",
                matchedIndices.size, files.size, fileSearch.isNotBlank()),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (searchResult?.isEmpty() == true) Text(
            tr("common.no_files_match_this_search_clear_it", "No files match this search. Clear it to see the full list."),
            style = MaterialTheme.typography.bodySmall)
    }
    if (copyOwner != null && pageFiles.isNotEmpty()) {
        PartBackHandler(enabled = selectingText) { selectingText = false }
        OutlinedButton(onClick = {
            if (selectingText) selectingText = false
            else if (copyOwner.current()) {
                pendingBatch = null
                priorityEditorIndex = null
                pendingEpisodeFocus = false
                selectingText = true
            }
        }, modifier = Modifier.heightIn(min = 48.dp).semantics {
            stateDescription = if (selectingText) tr("common.selecting_file_text", "Selecting file text") else tr("common.file_list", "File list")
        }) { Text(if (selectingText) tr("common.done_selecting_text", "Done selecting text") else tr("common.select_text", "Select text")) }
        if (selectingText) {
            LocalFilePageNavigation(page, pageCount, matchedIndices.size, busy) {
                selectingText = false
                requestedPage = it
            }
            LocalFileTextRows(pageFiles, copyOwner) { selectingText }
            return
        }
    }
    // Ordered completion always reads the complete exact transfer, not the visible search subset.
    finishInOrder?.invoke(files)
    if (onFocusEpisodes != null && focusPlan != null) {
        OutlinedButton(onClick = { pendingEpisodeFocus = !pendingEpisodeFocus },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("local_engine_parts.focus_first_unfinished_episode_one_time", "Focus first unfinished episode (one time)"))
        }
        if (pendingEpisodeFocus) {
            Text(tr("local_engine_parts.detected_first_episode_this_one_time_change",
                "Detected first episode: {substringAfterLast}. This one-time change gives it High native priority, keeps the " +
                "following episode at Normal, and assigns later episodes Low priority. {changesCount} existing file priorities will " +
                "change, including manual settings. No files are skipped, deleted or downloaded automatically. This does not " +
                "guarantee completion order or advance automatically to the next episode.",
                focusPlan.firstEpisode.path.substringAfterLast('/'), focusPlan.changes.size),
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    pendingEpisodeFocus = false
                    onFocusEpisodes(focusPlan)
                }, enabled = !busy && focusPlan.changes.isNotEmpty(),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(tr("local_engine_parts.confirm_episode_focus", "Confirm episode focus"))
                }
                OutlinedButton(onClick = { pendingEpisodeFocus = false },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(tr("common.cancel", "Cancel"))
                }
            }
        }
    }

    LocalFilePageNavigation(page, pageCount, matchedIndices.size, busy) { requestedPage = it }
    if (onBatchFileWanted != null && pageFiles.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { pendingBatch = true }, enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                Text(tr("local_engine_parts.select_page", "Select page"))
            }
            OutlinedButton(onClick = { pendingBatch = false }, enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                Text(tr("local_engine_parts.skip_page", "Skip page"))
            }
        }
        pendingBatch?.let { want ->
            val changes = pageFiles.count { it.wanted != want }
            Text(if (changes == 0) tr("local_engine_parts.all_files_on_this_page_already_are",
                "All {pageFilesCount} files on this page already {want, select, yes {are selected.} other {are skipped.}}",
                pageFiles.size, want)
                else tr("local_engine_parts.review_select_of_visible_matching_files_on",
                    "Review: {want, select, yes {select } other {skip }}{changes} of {pageFilesCount} visible matching files on this " +
                    "page. Already downloaded bytes are never deleted. Changing wanted pieces may stop or resume downloading; other " +
                    "pages are untouched.",
                    want, changes, pageFiles.size),
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val reviewed = pageFiles.toList()
                    pendingBatch = null
                    onBatchFileWanted(reviewed, want)
                }, enabled = !busy && changes > 0,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(if (want) tr("local_engine_parts.confirm_select_page", "Confirm select page") else tr("local_engine_parts.confirm_skip_page", "Confirm skip page"))
                }
                OutlinedButton(onClick = { pendingBatch = null },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(tr("common.cancel", "Cancel"))
                }
            }
        }
    }
    pageFiles.forEach { file ->
        val percent = file.completionPercent
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp)
                .testTag("local-file-toggle-${file.index}")
                .toggleable(value = file.wanted, enabled = !busy, role = Role.Checkbox,
                    onValueChange = { onFileWanted(file.index, it) }),
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox("LocalEngineParts.1", checked = file.wanted, onCheckedChange = null)
                Image(painterResource(fileTypeIcon(file.path)), contentDescription = null,
                    modifier = Modifier.padding(start = 4.dp).size(28.dp))
                Column(Modifier.padding(start = 8.dp).weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(file.path.substringAfterLast('/'),
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(tr("local_engine_parts.text",
                        "{sizeBytes} · {percent}%{wanted, select, yes {} other { · skipped}}",
                        Units.bytes(file.sizeBytes), percent, file.wanted),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), file.sizeBytes); bytes(tr("common.done", "Done"), file.doneBytes) })
                    FileProgressLine(if (file.sizeBytes <= 0L) 1f else file.doneBytes.toFloat() / file.sizeBytes,
                        file.wanted, Modifier.fillMaxWidth())
                    sharedPieces?.get(file.index)?.let { note ->
                        io.github.gamesbyian.chunks.engine.LocalSharedPieces.describe(note, file.wanted) { i ->
                            files.firstOrNull { it.index == i }?.path?.substringAfterLast('/') ?: tr("local_engine_parts.another_file",
                                "another file")
                        }
                    }?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("local-file-shared-${file.index}")) }
                }
            }
            if (file.wanted && onFilePriority != null) {
                val priorityName = when (file.priority) {
                    1 -> tr("common.low", "Low")
                    4 -> tr("common.normal", "Normal")
                    7 -> tr("common.high", "High")
                    else -> tr("local_engine_parts.custom", "Custom")
                }
                OutlinedButton(
                    onClick = { priorityEditorIndex =
                        if (priorityEditorIndex == file.index) null else file.index },
                    enabled = !busy,
                    // The names need the width; the button still says what it changes to a screen reader.
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = tr("local_engine_parts.priority",
                        "Priority: {priorityName}",
                        priorityName) },
                    contentPadding = CompactButtonPadding
                ) { Text(priorityName, Modifier.clearAndSetSemantics { }) }
            }
            FileActionsButton(ListedFile(file.index, file.path, file.sizeBytes, file.doneBytes), Modifier.padding(start = 8.dp))
        }
        if (file.wanted && priorityEditorIndex == file.index &&
            onFilePriority != null) {
            Text(tr("local_engine_parts.change_download_priority_for_this_affects_piece",
                "Change download priority for {substringAfterLast}. This affects piece scheduling, not the files already downloaded.",
                file.path.substringAfterLast('/')),
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1 to tr("common.low", "Low"), 4 to tr("common.normal", "Normal"), 7 to tr("common.high", "High")).forEach { (value, label) ->
                    OutlinedButton(
                        onClick = {
                            priorityEditorIndex = null
                            onFilePriority(file, value)
                        },
                        enabled = !busy && file.priority != value,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) { Text(label) }
                }
            }
        }
    }
}

@Composable
private fun LocalFilePageNavigation(page: Int, pageCount: Int, matches: Int, busy: Boolean, onPage: (Int) -> Unit) {
    if (pageCount <= 1) return
    Text(tr("local_engine_parts.files_page_of_matching_files",
        "Files page {page} of {pageCount} ({matches} matching files)",
        page + 1, pageCount, matches),
        style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { onPage(page - 1) }, enabled = !busy && page > 0,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.previous_page", "Previous page")) }
        OutlinedButton(onClick = { onPage(page + 1) }, enabled = !busy && page + 1 < pageCount,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.next_page", "Next page")) }
    }
}

@Composable
private fun LocalFileTextRows(files: List<LocalTransferFile>, owner: DetailCopyOwner, selecting: () -> Boolean) {
    files.forEach { file ->
        val clipboard = rememberInformationClipboard(
            generation = owner.generation to file, sensitive = true,
            authorized = { selecting() && owner.current() }
        )
        SelectableInformation(clipboard) {
            Column {
                Text(file.path, style = MaterialTheme.typography.bodyMedium)
                Text(tr("local_engine_parts.bytes",
                    "{sizeBytes} · {sizeBytes2} bytes{wanted, select, yes {} other { · skipped}}",
                    Units.bytes(file.sizeBytes), file.sizeBytes, file.wanted), style = MaterialTheme.typography.bodySmall)
            }
        }
        OutlinedButton(onClick = { clipboard.copy(file.path) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("local-file-copy-${file.index}")) {
            Text(tr("common.copy_full_file_path", "Copy full file path"))
        }
    }
}

/** KiB/s text to bytes per second; blank or 0 is unlimited, anything else invalid is null. */
internal fun parseSpeedLimit(text: String): Int? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return 0
    val kib = trimmed.toIntOrNull() ?: return null
    return if (kib in 0..(Int.MAX_VALUE / 1024)) kib * 1024 else null
}

/** The file list could not be read yet, so a later pass tries again. */
internal enum class AddOrderRefusal { FILES_UNREADABLE, NO_ORDER }
internal val FINISH_FILES_UNREADABLE: String get() = tr("local_engine_parts.finish_in_order_was_not_set_up",
    "Finish in Order was not set up: the file list is not readable yet.")

/** Current saved value and where it came from, in one sentence. */
internal fun speedLimitSummary(limits: LocalRateLimits, lead: Boolean = true): String {
    fun one(bytes: Int) = if (bytes == 0) tr("common.unlimited_2", "unlimited") else "${bytes / 1024} KiB/s"
    return if (limits == LocalRateLimits())
        if (lead) tr("local_engine_parts.now_unlimited_download_and_upload_default", "Now: unlimited download and upload (default).") else tr("local_engine_parts.unlimited_download_and_upload_default",
            "unlimited download and upload (default).")
    else if (lead) tr("local_engine_parts.now_download_upload_your_saved_limit",
        "Now: download {one}, upload {one2} (your saved limit).",
        one(limits.downloadBytesPerSecond), one(limits.uploadBytesPerSecond))
    else tr("local_engine_parts.download_upload_your_saved_limit",
        "download {one}, upload {one2} (your saved limit).",
        one(limits.downloadBytesPerSecond), one(limits.uploadBytesPerSecond))
}

private fun speedText(bytesPerSecond: Int) = if (bytesPerSecond == 0) "" else (bytesPerSecond / 1024).toString()

internal fun localExactRateValues(label: String, limits: LocalRateLimits): List<String> {
    fun exact(value: Int) = if (value == 0) tr("common.unlimited", "Unlimited") else "$value B/s"
    return listOf(label, "Download · " + exact(limits.downloadBytesPerSecond),
        "Upload · " + exact(limits.uploadBytesPerSecond))
}

@Composable
internal fun LocalSpeedLimits() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(LocalEngineHolder.rateLimitsPreferred(context)) }
    var download by remember { mutableStateOf(speedText(saved.downloadBytesPerSecond)) }
    var upload by remember { mutableStateOf(speedText(saved.uploadBytesPerSecond)) }
    var result by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var savedConfirmed by remember { mutableStateOf(true) }
    val downloadLimit = parseSpeedLimit(download)
    val uploadLimit = parseSpeedLimit(upload)
    Text(tr("common.speed_limits", "Speed limits"), fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
    CopyableClientSettingValues(
        owner = saved,
        displayed = listOf(tr("local_engine_parts.normal_limits",
            "Normal limits: {speedLimitSummary}",
            speedLimitSummary(saved, lead = false))),
        complete = localExactRateValues(tr("local_engine_parts.saved_local_normal_speed_limits", "Saved Local normal speed limits"), saved),
        copyLabel = tr("local_engine_parts.copy_exact_saved_normal_limits", "Copy exact saved normal limits"),
        current = { !saving && savedConfirmed }
    )
    SettingScopeNote(LOCAL_ENVIRONMENT_LABEL)
    Text(tr("local_engine_parts.in_kib_per_second_leave_blank_for",
        "In KiB per second; leave blank for unlimited. Devices on your own network are not limited."),
        style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(value = download, onValueChange = { download = it; result = null },
            label = { Text(tr("common.download", "Download")) }, singleLine = true, isError = downloadLimit == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f))
        OutlinedTextField(value = upload, onValueChange = { upload = it; result = null },
            label = { Text(tr("common.upload", "Upload")) }, singleLine = true, isError = uploadLimit == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f))
    }
    OutlinedButton(onClick = {
        if (!saving) {
            val wanted = LocalRateLimits(
                downloadLimit ?: return@OutlinedButton,
                uploadLimit ?: return@OutlinedButton
            )
            saving = true
            result = null
            scope.launch {
                try {
                    val confirmed = withContext(Dispatchers.IO) {
                        LocalEngineHolder.setRateLimitsPreferred(context, wanted)
                    }
                    savedConfirmed = confirmed
                    if (confirmed) saved = wanted
                    result = if (confirmed)
                        tr("local_engine_parts.normal_limits_saved_the_calendar_can_use",
                            "Normal limits saved. The calendar can use different limits during its window.")
                    else
                        tr("local_engine_parts.speed_limits_were_not_saved_the_engine",
                            "Speed limits were not saved. The engine did not confirm them, or local storage could not commit. Live " +
                            "limits may be uncertain.")
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    savedConfirmed = false
                    result = tr("local_engine_parts.speed_limits_were_not_confirmed_or_saved",
                        "Speed limits were not confirmed or saved. The running engine may have changed; check its state before trying " +
                        "again.")
                } finally {
                    saving = false
                }
            }
        }
    }, enabled = !saving && downloadLimit != null && uploadLimit != null,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (saving) tr("local_engine_parts.checking_speed_limits", "Checking speed limits…") else tr("local_engine_parts.save_speed_limits", "Save speed limits"))
    }
    // Contextual reset beside the value it changes; it follows the same
    // engine-confirmed save path, so an unconfirmed reset is reported as such.
    if (saved != LocalRateLimits()) OutlinedButton(onClick = {
        if (!saving) {
            saving = true
            result = null
            scope.launch {
                try {
                    val confirmed = withContext(Dispatchers.IO) {
                        LocalEngineHolder.setRateLimitsPreferred(context, LocalRateLimits())
                    }
                    savedConfirmed = confirmed
                    if (confirmed) {
                        saved = LocalRateLimits()
                        download = ""
                        upload = ""
                    }
                    result = if (confirmed) tr("local_engine_parts.normal_limits_reset_to_unlimited_on_this",
                        "Normal limits reset to unlimited on this device.")
                    else tr("local_engine_parts.speed_limits_were_not_reset_the_engine",
                        "Speed limits were not reset. The engine did not confirm, or local storage could not commit. Live limits may " +
                        "be uncertain.")
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    savedConfirmed = false
                    result = tr("local_engine_parts.speed_limits_were_not_confirmed_or_reset",
                        "Speed limits were not confirmed or reset. Check the engine state before trying again.")
                } finally {
                    saving = false
                }
            }
        }
    }, enabled = !saving, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("local_engine_parts.reset_to_unlimited_default", "Reset to unlimited (default)"))
    }
    result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    LocalSpeedPolicySettings()
}

/**
 * Add-review Finish in Order choice plus the opt-in default for later Adds.
 * The default only pre-ticks future Add reviews on this device; it never
 * changes a transfer that already exists.
 */
@Composable
internal fun FinishInOrderAddChoice(
    label: String, checked: Boolean, enabled: Boolean, onChecked: (Boolean) -> Unit,
    defaultOn: Boolean, onDefault: (Boolean) -> Unit, detail: String? = null
) = Column(Modifier.fillMaxWidth()) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChecked),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("LocalEngineParts.2", checked = checked, enabled = enabled, onCheckedChange = null)
        Column(Modifier.padding(start = 8.dp)) {
            Text(label)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    if (checked || defaultOn) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 32.dp)
        .toggleable(value = defaultOn, enabled = enabled, role = Role.Checkbox, onValueChange = onDefault),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("LocalEngineParts.3", checked = defaultOn, enabled = enabled, onCheckedChange = null)
        Text(tr("local_engine_parts.tick_this_for_new_multi_file_adds",
            "Tick this for new multi-file Adds on this device. Existing transfers are not changed."),
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 8.dp))
    }
}

/**
 * Create a Finish in Order policy from the suggested order of a just-added,
 * still-stopped local transfer and apply its first verified step. Returns a
 * user-facing note; never starts the transfer or changes skipped files.
 */
internal suspend fun enableFinishInOrderAfterAdd(
    context: Context, engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine, row: io.github.gamesbyian.chunks.engine.LocalTransferStatus,
    arranged: AddFinishOrder? = null,
    /** Told why nothing was set up when a later try could differ, or never can. */ onRefused: (AddOrderRefusal) -> Unit = {}
): String {
    val infoHash = row.infoHash
    val owner = localTransferKey(row)?.storedIdentity()
        ?: return tr("local_engine_parts.finish_in_order_was_not_set_up_2",
            "Finish in Order was not set up. Confirm the transfer identity first.")
    val files = engine.files(infoHash) ?: return FINISH_FILES_UNREADABLE.also { onRefused(AddOrderRefusal.FILES_UNREADABLE) }
    val plan = AddFinishOrder.plan(files, arranged)
    val policy = plan.policy ?: return (plan.refusal ?: AddFinishOrder.NO_ORDER)
        .also { if (arranged == null) onRefused(AddOrderRefusal.NO_ORDER) }
    val store = FinishInOrderStore(context)
    if (!FinishInOrderController.exclusive {
            engine.registrationCurrent(row) && store.saveForNewAdd(owner,
                io.github.gamesbyian.chunks.engine.FinishInOrderRecord(policy))
        }) return tr("local_engine_parts.finish_in_order_was_not_set_up_3",
            "Finish in Order was not set up. Check for a saved order in Files.")
    val step = FinishInOrderController.exclusive {
        store.get(owner)?.let { FinishInOrderController.runner(engine, store, row).step(infoHash, it) }
    }
    return when (step) {
        is io.github.gamesbyian.chunks.engine.FinishInOrderRunner.Step.Applied,
        is io.github.gamesbyian.chunks.engine.FinishInOrderRunner.Step.Idle ->
            tr("common.finish_in_order_is_on_for_files", "Finish in Order is on for {orderCount} files.", policy.order.size)
        is io.github.gamesbyian.chunks.engine.FinishInOrderRunner.Step.Suspended ->
            tr("common.finish_in_order_is_paused", "Finish in Order is paused: {suspendedReason}", step.record.shownSuspension())
        else -> tr("local_engine_parts.finish_in_order_is_saved_and_will",
            "Finish in Order is saved and will apply once the engine reports this transfer.")
    }
}

/**
 * What Smart Seeding will snapshot for this device Add, resolved from the
 * reviewed metadata's tracker hosts. Null when the saved rules are unreadable.
 */
internal fun localSeedingPreview(context: Context, preview: io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview):
    io.github.gamesbyian.chunks.seeding.SeedingResolution? {
    val snapshot = io.github.gamesbyian.chunks.seeding.SeedingRuleStore(context).load()
    if (snapshot.unreadable) return null
    val env = io.github.gamesbyian.chunks.seeding.LocalSeeding.ENVIRONMENT
    return io.github.gamesbyian.chunks.seeding.SeedingRuleEngine.resolve(
        io.github.gamesbyian.chunks.seeding.TransferFacts(env, preview.trackerHosts.map { "https://$it/" }, preview.isPrivate),
        snapshot.rules, snapshot.defaults[env] ?: io.github.gamesbyian.chunks.seeding.SeedingPolicy())
}

/**
 * MF31 for this device: how the transfer's frozen policy meets the device-wide speed limits the
 * engine actually applies. Read once, off the main thread, only while "Why this rule?" is open.
 */
@Composable
private fun LocalDeviceCapExplanation(
    hash: String, policy: io.github.gamesbyian.chunks.seeding.SeedingPolicy,
    source: io.github.gamesbyian.chunks.seeding.SeedingResolution.Source?
) {
    var lines by remember(hash, policy) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(hash, policy) {
        val applied = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { LocalEngineHolder.current()?.rateLimits() }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null // The engine may be stopped; the rule above is still shown.
        } ?: return@LaunchedEffect
        val bandwidth = io.github.gamesbyian.chunks.rpc.NativeBandwidth(
            io.github.gamesbyian.chunks.rpc.NativeBandwidth.Limit(applied.downloadBytesPerSecond > 0, applied.downloadBytesPerSecond.toLong()),
            io.github.gamesbyian.chunks.rpc.NativeBandwidth.Limit(applied.uploadBytesPerSecond > 0, applied.uploadBytesPerSecond.toLong()),
            null, null)
        val explanation = io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.explain(
            io.github.gamesbyian.chunks.seeding.SeedingResolution(policy,
                source ?: io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.DEFAULT, null, emptyList()),
            tr("common.this_device_2", "This device"), null, bandwidth)
        lines = explanation.lines.filter { it.field == io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.Field.UPLOAD_CAP }
            .map { it.text } + explanation.findings.map { tr("local_engine_parts.note", "Note: {text}", it.text) }
    }
    lines?.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}

/**
 * Read-only: the policy snapshot Smart Seeding froze for this device transfer,
 * and why. Nothing here changes the transfer.
 */
@Composable
internal fun SeedingSnapshotSummary(hash: String, assignment: io.github.gamesbyian.chunks.seeding.SeedingController.Assignment) {
    var why by remember(hash) { mutableStateOf(false) }
    val policy = assignment.policy
    if (policy == null) {
        Text(assignment.shownNote() ?: tr("local_engine_parts.seeding_not_managed_by_rules_it_was",
            "Seeding: not managed by rules (it was here before Smart Seeding started)."),
            style = MaterialTheme.typography.bodySmall)
        return
    }
    Text(tr("local_engine_parts.seeding_rule",
        "Seeding: {source, select, yes {rule} other {default for this device}} · {policyDescribe}",
        assignment.source == io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.RULE, policy.describe()), style = MaterialTheme.typography.bodySmall)
    assignment.stoppedByRule?.let {
        Text(tr("local_engine_parts.paused_by_this_rule_if_you_start",
            "Paused by this rule ({value}). If you start it again, the rule will not pause it again.",
            it),
            style = MaterialTheme.typography.bodySmall)
    }
    if (assignment.capPending) Text(tr("local_engine_parts.upload_limit_unconfirmed_chunks_will_check_it",
        "Upload limit unconfirmed. Chunks will check it without resending it."),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    assignment.note?.takeUnless { assignment.capPending && it == io.github.gamesbyian.chunks.seeding.CAP_UNCONFIRMED.english }
        ?.let { Text(assignment.shownNote().orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    if (assignment.reasons.isNotEmpty()) {
        TextButton(onClick = { why = !why }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (why) tr("common.hide_why", "Hide why") else tr("local_engine_parts.why_this_rule", "Why this rule?"))
        }
        if (why) {
            assignment.reasons.forEach { Text("• " + it, style = MaterialTheme.typography.bodySmall) }
            if (assignment.conflicts.isNotEmpty())
                Text(tr("local_engine_parts.also_matched_with_different_limits_the_rule",
                    "Also matched with different limits: {conflicts}. The rule earlier in your saved order applies.",
                    assignment.conflicts.joinToString()), style = MaterialTheme.typography.bodySmall)
            Text(tr("local_engine_parts.chosen_when_this_transfer_was_added_later",
                "Chosen when this transfer was added. Later rule edits do not change it."),
                style = MaterialTheme.typography.bodySmall)
            LocalDeviceCapExplanation(hash, policy, assignment.source)
        }
    }
}
