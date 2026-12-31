package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.RemoteFolderPicker
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * User-selected .chunksnap -> validated original-identity comparison against a
 * CURRENT FULL local-engine list. No engine command, network request, restored
 * file, destination choice or mutation is reachable from this screen.
 *
 * The caller is responsible for proving at least one successful whole-engine
 * observation. A fresh-looking initial empty Compose list is NOT proof.
 */
@Composable
internal fun LocalSnapshotRestorePreviewPanel(
    transfers: List<LocalTransferStatus>,
    inventoryConfirmed: Boolean,
    inventoryStale: Boolean,
    busyEngine: Boolean,
    mutationGeneration: Long,
    /** Only primes the existing Add review. Never adds a torrent. */
    onPrepareAdd: ((ByteArray) -> Unit)? = null,
    /** Queues a separate explicit Place + stopped-restore confirmation. */
    onReviewOneRestore: ((SnapshotManifestV1.Verified, SnapshotVerifiedTorrentDocumentV1.Prepared,
        List<String>, Long) -> Unit)? = null,
    /** One explicit batch review for all currently missing complete metainfo. */
    onReviewBatchRestore: ((SnapshotManifestV1.Verified, List<SnapshotRestorePreviewV1.Entry>,
        List<String>, Long) -> Unit)? = null,
    /** Read-only batch recovery also checks already-present metainfo identities. */
    onReviewBatchRecovery: ((SnapshotManifestV1.Verified, List<SnapshotRestorePreviewV1.Entry>,
        List<String>, Long) -> Unit)? = null,
    /** Existing hash only: check an earlier journal, never submit. */
    onReviewPreviousRestore: ((SnapshotManifestV1.Verified, SnapshotRestorePreviewV1.Entry,
        List<String>, Long) -> Unit)? = null,
    onApplyAlias: ((SnapshotRestorePreviewV1.Entry, Long, (String) -> Unit) -> Unit)? = null,
    readPriorityReview: (suspend (SnapshotRestorePreviewV1.Entry) -> LocalSnapshotPriorityRestore?)? = null,
    onApplyPriorities: ((LocalSnapshotPriorityRestore, Long, (String) -> Unit) -> Unit)? = null,
    restorePlace: io.github.gamesbyian.chunks.LocalDownloadPlace? = null,
    onBep52: ((LocalBep52Restore.Review, Boolean) -> Unit)? = null,
    onBep52Group: ((LocalBep52Restore.Group, Boolean) -> Unit)? = null,
    onBep52Alias: ((LocalBep52Restore.Review) -> Unit)? = null,
    readBep52Priorities: (suspend (LocalBep52Restore.Review) -> LocalSnapshotPriorityRestore?)? = null
) = SnapshotRestorePreviewPanel(
    restorePlace = restorePlace,
    onBep52 = onBep52,
    onBep52Alias = onBep52Alias,
    onBep52Group = onBep52Group,
    readBep52Priorities = readBep52Priorities,
    targetHashes = transfers.map { it.infoHash },
    localObservations = transfers.map(SnapshotRestorePreviewV1::observe),
    target = SnapshotRestoreTarget.LOCAL,
    inventoryConfirmed = inventoryConfirmed,
    inventoryStale = inventoryStale,
    busyEngine = busyEngine,
    mutationGeneration = mutationGeneration,
    onPrepareAdd = onPrepareAdd,
    onReviewOneRestore = onReviewOneRestore,
    onReviewBatchRestore = onReviewBatchRestore,
    onReviewBatchRecovery = onReviewBatchRecovery,
    onReviewPreviousRestore = onReviewPreviousRestore,
    onApplyAlias = onApplyAlias,
    readPriorityReview = readPriorityReview,
    onApplyPriorities = onApplyPriorities
)

/** Wording for the engine a snapshot is compared against. */
internal data class SnapshotRestoreTarget(
    val noun: String,
    val title: String,
    val observation: String,
    val busyOperation: String,
    val presentLabel: String,
    val addLabel: String,
    val supportsLowPriority: Boolean
) {
    companion object {
        val LOCAL by localized { SnapshotRestoreTarget("local", tr("common.local", "Local"), "local-engine",
            tr("snapshots.local_snapshot_restore_preview_panel.a_native_operation", "a native operation"), tr("snapshots.local_snapshot_restore_preview_panel.already_on_this_device_skip",
                "Already on this device (skip)"),
            tr("snapshots.local_snapshot_restore_preview_panel.review_original_torrent_in_local_add",
                "Review original .torrent in local Add"), supportsLowPriority = true) }
        val SERVER by localized { SnapshotRestoreTarget(tr("common.rtorrent_client", "rTorrent client"), tr("common.rtorrent_client", "rTorrent client"),
            tr("snapshots.local_snapshot_restore_preview_panel.rtorrent_client_all_transfers_view", "rTorrent client (all-transfers view)"), tr("snapshots.local_snapshot_restore_preview_panel.a_remote_operation",
                "a remote operation"),
            tr("snapshots.local_snapshot_restore_preview_panel.already_on_this_remote_client_skip", "Already on this remote client (skip)"), tr("snapshots.local_snapshot_restore_preview_panel.review_original_torrent_in_remote_add",
                "Review original .torrent in remote Add"), supportsLowPriority = false) }
    }
}

/**
 * Engine-neutral comparison. [targetHashes] must be one complete, fresh
 * inventory of a single engine or profile; any change revokes the result.
 */
@Composable
internal fun SnapshotRestorePreviewPanel(
    targetHashes: List<String>,
    localObservations: List<SnapshotRestorePreviewV1.LocalObservation>? = null,
    target: SnapshotRestoreTarget,
    inventoryConfirmed: Boolean,
    inventoryStale: Boolean,
    busyEngine: Boolean,
    mutationGeneration: Long,
    /** Only primes the existing Add review. Never adds a torrent. */
    onPrepareAdd: ((ByteArray) -> Unit)? = null,
    /** Only primes an Add review with a magnet-only record. Never adds. */
    onPrepareMagnet: ((String) -> Unit)? = null,
    onReviewOneRestore: ((SnapshotManifestV1.Verified, SnapshotVerifiedTorrentDocumentV1.Prepared,
        List<String>, Long) -> Unit)? = null,
    onReviewBatchRestore: ((SnapshotManifestV1.Verified, List<SnapshotRestorePreviewV1.Entry>,
        List<String>, Long) -> Unit)? = null,
    onReviewBatchRecovery: ((SnapshotManifestV1.Verified, List<SnapshotRestorePreviewV1.Entry>,
        List<String>, Long) -> Unit)? = null,
    onReviewPreviousRestore: ((SnapshotManifestV1.Verified, SnapshotRestorePreviewV1.Entry,
        List<String>, Long) -> Unit)? = null,
    onApplyAlias: ((SnapshotRestorePreviewV1.Entry, Long, (String) -> Unit) -> Unit)? = null,
    readPriorityReview: (suspend (SnapshotRestorePreviewV1.Entry) -> LocalSnapshotPriorityRestore?)? = null,
    onApplyPriorities: ((LocalSnapshotPriorityRestore, Long, (String) -> Unit) -> Unit)? = null,
    /** Independently read current files on this exact connected rTorrent account. No writes. */
    readRemotePriorityReview: (suspend (SnapshotRestorePreviewV1.Entry) -> SnapshotRemotePriorityComparison?)? = null,
    /** Explicit consent and exact-session fencing for rTorrent-only priority writes. */
    onApplyRemotePriorities: ((SnapshotRestorePreviewV1.Entry,
        SnapshotRemotePriorityComparison, Long, (String) -> Unit) -> Unit)? = null,
    remoteDefinitionRestore: SnapshotRemoteDefinitionRestore? = null,
    remoteBatchStoppedRestore: SnapshotRemoteBatchStoppedRestore? = null,
    remoteDefinitionActionScope: CoroutineScope? = null,
    remoteDefinitionAccountLabel: String? = null,
    /** Only the currently authenticated exact account supplies browse capability. */
    remoteDefinitionFolderAccount: RTorrentRemote? = null,
    restorePlace: io.github.gamesbyian.chunks.LocalDownloadPlace? = null,
    onBep52: ((LocalBep52Restore.Review, Boolean) -> Unit)? = null,
    onBep52Group: ((LocalBep52Restore.Group, Boolean) -> Unit)? = null,
    onBep52Alias: ((LocalBep52Restore.Review) -> Unit)? = null,
    readBep52Priorities: (suspend (LocalBep52Restore.Review) -> LocalSnapshotPriorityRestore?)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var preparingRow by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SnapshotRestorePreviewV1.Preview?>(null) }
    // The verified source stays in process memory only while the exact target
    // inventory/revision that was compared remains current.
    var verifiedSource by remember { mutableStateOf<SnapshotManifestV1.Verified?>(null) }
    var comparedHashes by remember { mutableStateOf<List<String>?>(null) }
    var comparedLocal by remember { mutableStateOf<List<SnapshotRestorePreviewV1.LocalObservation>?>(null) }
    var comparedGeneration by remember { mutableLongStateOf(-1L) }
    var manualNotice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    var chosenDecision by remember {
        mutableStateOf<SnapshotRestorePreviewV1.Decision?>(null)
    }
    var aliasNotice by remember { mutableStateOf<String?>(null) }
    var priorityNotice by remember { mutableStateOf<String?>(null) }
    var priorityReview by remember { mutableStateOf<LocalSnapshotPriorityRestore?>(null) }
    var remotePriorityReview by remember { mutableStateOf<SnapshotRemotePriorityComparison?>(null) }
    var remotePriorityEntry by remember { mutableStateOf<SnapshotRestorePreviewV1.Entry?>(null) }
    var confirmRemotePriorities by remember { mutableStateOf(false) }
    var remoteApplying by remember { mutableStateOf(false) }
    var checkingPriorities by remember { mutableStateOf(false) }
    var pageIndex by remember { mutableIntStateOf(0) }
    var remoteDefinitionReview by remember(remoteDefinitionRestore) {
        mutableStateOf<SnapshotRemoteDefinitionRestore.Review?>(null)
    }
    var remoteDefinitionBusy by remember { mutableStateOf(false) }
    var remoteDefinitionNotice by remember { mutableStateOf<String?>(null) }
    var remoteBatchDraft by remember(remoteBatchStoppedRestore) {
        mutableStateOf<SnapshotRemoteBatchStoppedRestore.Draft?>(null)
    }
    var remoteBatchBusy by remember(remoteBatchStoppedRestore) { mutableStateOf(false) }
    var remoteBatchNotice by remember(remoteBatchStoppedRestore) { mutableStateOf<String?>(null) }
    var remotePreviousReport by remember(remoteDefinitionRestore) {
        mutableStateOf<SnapshotRemoteDefinitionRestore.PreviousReport?>(null)
    }
    // The destination is an ephemeral draft. No manually entered text becomes
    // restore authority until the coordinator verifies the exact server folder.
    var remoteSelectedPlace by remember(remoteDefinitionRestore) { mutableStateOf<String?>(null) }
    var chooseRemotePlace by remember(remoteDefinitionRestore) { mutableStateOf(false) }

    // Local status counters and peers may update each second. Identity changes
    // are the relevant source boundary. A stale/unverified frame remains
    // unavailable even if its old hash list appears unchanged.
    val observedHashes = remember(targetHashes) { targetHashes.map { it.lowercase(Locale.ROOT) } }
    val targetReady = inventoryConfirmed && !inventoryStale && !busyEngine
    val latestLocal by rememberUpdatedState(localObservations)
    val latestHashes by rememberUpdatedState(observedHashes)
    val latestReady by rememberUpdatedState(targetReady)
    val latestGeneration by rememberUpdatedState(mutationGeneration)
    LaunchedEffect(observedHashes, localObservations, targetReady, mutationGeneration) {
        result = null
        verifiedSource = null
        comparedHashes = null
        manualNotice = null
        priorityReview = null
        remotePriorityReview = null
        remotePriorityEntry = null
        confirmRemotePriorities = false
        remoteDefinitionReview = null
        remotePreviousReport = null
        // A changed comparison revokes an unconfirmed bulk review, but not a
        // series already separately confirmed and executing on its own lease.
        if (!remoteBatchBusy) remoteBatchDraft = null
        if (!targetReady) error = tr("snapshots.local_snapshot_restore_preview_panel.a_fresh_complete_transfer_list_is_required",
            "A fresh, complete {noun} transfer list is required before comparison.",
            target.noun)
    }

    fun <T> prepareComparedRow(
        entry: SnapshotRestorePreviewV1.Entry,
        failurePrefix: String,
        prepare: (SnapshotManifestV1.Verified, SnapshotRestorePreviewV1.Entry, List<String>, Long) -> T,
        use: (SnapshotManifestV1.Verified, T, List<String>, Long) -> String
    ) {
        val source = verifiedSource ?: return
        val hashes = comparedHashes ?: return
        val generation = comparedGeneration
        val local = comparedLocal
        val selection = Triple(search, chosenDecision, pageIndex)
        fun current() = verifiedSource === source && latestReady &&
            latestGeneration == generation && latestHashes == hashes && latestLocal == local &&
            Triple(search, chosenDecision, pageIndex) == selection
        if (reading || preparingRow || !current()) return
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            coroutineContext.ensureActive()
            preparingRow = true
            manualNotice = null
            error = null
            try {
                val prepared = withContext(Dispatchers.Default) { prepare(source, entry, hashes, generation) }
                if (current()) manualNotice = use(source, prepared, hashes, generation)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failed: Exception) {
                if (current()) error = failurePrefix + (failed.message ?: tr("snapshots.local_snapshot_restore_preview_panel.refresh_and_compare_the_archive_again",
                    "Refresh and compare the archive again."))
            } finally {
                preparingRow = false
            }
        }
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            reading = false
        } else {
            // Freeze exactly the local inventory that was present when the
            // document picker returned. Later native updates revoke the result.
            val frozen = latestHashes.toList()
            val frozenLocal = latestLocal
            val frozenGeneration = latestGeneration
            if (!latestReady) {
                reading = false
                result = null
                verifiedSource = null
                comparedHashes = null
                error = tr("snapshots.local_snapshot_restore_preview_panel.transfer_inventory_became_stale_refresh_before_trying",
                    "{targetTitle} transfer inventory became stale. Refresh before trying again.",
                    target.title)
            } else {
                reading = true
                result = null
                verifiedSource = null
                comparedHashes = null
                manualNotice = null
                error = null
                scope.launch {
                    try {
                        val candidate = withContext(Dispatchers.IO) {
                            val inspected = SnapshotDocumentReaderV1.inspect(
                                context.contentResolver, uri)
                            inspected to SnapshotRestorePreviewV1.plan(
                                inspected, frozen, targetInventoryComplete = true, local = frozenLocal)
                        }
                        if (latestReady && latestHashes == frozen && latestLocal == frozenLocal &&
                            latestGeneration == frozenGeneration) {
                            result = candidate.second
                            verifiedSource = candidate.first
                            comparedHashes = frozen
                            comparedLocal = frozenLocal
                            comparedGeneration = frozenGeneration
                        } else {
                            error = tr("snapshots.local_snapshot_restore_preview_panel.torrent_identities_changed_during_review_the_comparison",
                                "{targetTitle} torrent identities changed during review. The comparison was discarded; reopen the " +
                                "snapshot.",
                                target.title)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        error = tr("snapshots.local_snapshot_restore_preview_panel.cannot_verify_this_snapshot_against_the",
                            "Cannot verify this snapshot against the {noun}: {failureMessage}",
                            target.noun, (failure.message ?: tr("snapshots.local_snapshot_restore_preview_panel.unsupported_or_unsafe_archive",
                                "Unsupported or unsafe archive")))
                    } finally {
                        reading = false
                    }
                }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    expanded = !expanded
                    aliasNotice = null
                    priorityNotice = null
                    priorityReview = null
                    remotePriorityReview = null
                    result = null
                    verifiedSource = null
                    comparedHashes = null
                    manualNotice = null
                    remoteDefinitionReview = null
                    remoteDefinitionNotice = null
                    remoteBatchDraft = null
                    remoteBatchNotice = null
                    remotePreviousReport = null
                    error = null
                    search = ""
                    chosenDecision = null
                    pageIndex = 0
                },
                enabled = !reading && !remoteBatchBusy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) {
                GlyphLabel(R.drawable.chunks_glyph_preview, if (expanded) tr("snapshots.local_snapshot_restore_preview_panel.close_restore_comparison",
                    "Close {noun} restore comparison",
                    target.noun)
                    else tr("snapshots.local_snapshot_restore_preview_panel.compare_saved_snapshot_with",
                        "Compare saved snapshot with {noun}",
                        target.noun))
            }
            if (expanded) {
                Text(if (onReviewOneRestore != null || onReviewPreviousRestore != null ||
                    remoteDefinitionRestore != null)
                    tr("snapshots.local_snapshot_restore_preview_panel.compare_snapshot_and_review_stopped_restore",
                        "Compare snapshot and review stopped restore")
                    else tr("snapshots.local_snapshot_restore_preview_panel.snapshot_restore_comparison_read_only",
                        "Snapshot restore comparison (read-only)"),
                    style = MaterialTheme.typography.titleMedium)
                Text(tr("snapshots.local_snapshot_restore_preview_panel.compares_a_verified_chunksnap_against_every_torrent",
                    "Compares a verified .chunksnap against every torrent in a fresh, complete {observation} observation. It can " +
                    "identify missing definitions. An explicitly confirmed stopped restore adds only a stopped transfer definition: " +
                    "no downloaded payload files are migrated.",
                    target.observation))
                Text(tr("snapshots.local_snapshot_restore_preview_panel.comparison_leaves_existing_transfers_untouched_a_match",
                    "Comparison leaves existing {noun} transfers untouched. A match means the exact torrent identity already exists " +
                    "here; it does not prove its payload is complete or correctly seeded.",
                    target.noun),
                    style = MaterialTheme.typography.bodySmall)
                if (!targetReady) {
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.inventory_is_not_yet_confirmed_is_stale",
                        "{targetTitle} inventory is not yet confirmed, is stale, or {busyOperation} is in progress. Wait for a fresh " +
                        "full read.",
                        target.title, target.busyOperation),
                        color = MaterialTheme.colorScheme.error)
                } else {
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.current_verified_queue_transfer_identities_comparisons_a",
                        "Current verified {noun} queue: {observedHashesCount} transfer identities. Comparisons are discarded if this " +
                        "list changes.",
                        target.noun, observedHashes.size),
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(
                    onClick = {
                        reading = true
                        aliasNotice = null
                        priorityNotice = null
                        priorityReview = null
                        remotePriorityReview = null
                        result = null
                        verifiedSource = null
                        comparedHashes = null
                        manualNotice = null
                        remoteDefinitionReview = null
                        remoteBatchDraft = null
                        remoteBatchNotice = null
                        error = null
                        remotePreviousReport = null
                        open.launch(arrayOf("*/*"))
                    },
                    enabled = targetReady && !reading && !remoteDefinitionBusy && !remoteBatchBusy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                ) {
                    Text(if (reading) tr("snapshots.local_snapshot_restore_preview_panel.inspecting_snapshot", "Inspecting snapshot…")
                        else tr("snapshots.local_snapshot_restore_preview_panel.choose_chunksnap_to_compare",
                            "Choose .chunksnap to compare"))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                aliasNotice?.let {
                    Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                priorityNotice?.let {
                    Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                remoteDefinitionNotice?.let {
                    Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                remoteBatchNotice?.let {
                    Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                remotePreviousReport?.let { previous ->
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.previous_rtorrent_restore_journals_originals_independent",
                        "Previous rTorrent restore journals: {itemsCount} originals, {verifiedCount} independently verified stopped " +
                        "at this Place, {unresolvedCount} requiring individual investigation.",
                        previous.items.size, previous.verifiedCount, previous.unresolvedCount),
                        style = MaterialTheme.typography.bodyMedium)
                    val grouped = previous.items.groupingBy { it.state }.eachCount()
                    val neverSubmitted = grouped[
                        SnapshotRemoteDefinitionRestore.PreviousState.NO_SUBMISSION_IN_THIS_JOURNAL] ?: 0
                    if (neverSubmitted > 0) Text(tr("snapshots.local_snapshot_restore_preview_panel.with_no_submission_recorded_in_this_exact",
                        "{neverSubmitted} with no submission recorded in this exact journal. This does not authorize another Add.",
                        neverSubmitted),
                        style = MaterialTheme.typography.bodySmall)
                    previous.items.filter {
                        it.state != SnapshotRemoteDefinitionRestore.PreviousState.VERIFIED_STOPPED
                    }.take(8).forEach { item ->
                        val explanation = when (item.state) {
                            SnapshotRemoteDefinitionRestore.PreviousState.VERIFIED_STOPPED -> tr("snapshots.local_snapshot_restore_preview_panel.verified_stopped",
                                "Verified stopped")
                            SnapshotRemoteDefinitionRestore.PreviousState.NO_SUBMISSION_IN_THIS_JOURNAL ->
                                tr("snapshots.local_snapshot_restore_preview_panel.no_add_recorded_in_this_journal",
                                    "No Add recorded in this journal")
                            SnapshotRemoteDefinitionRestore.PreviousState.JOURNAL_UNAVAILABLE ->
                                tr("snapshots.local_snapshot_restore_preview_panel.journal_unavailable_previous_add_unknown",
                                    "Journal unavailable; previous Add unknown")
                            SnapshotRemoteDefinitionRestore.PreviousState.DIFFERENT_REVIEWED_PLACE ->
                                tr("snapshots.local_snapshot_restore_preview_panel.previously_reviewed_place_differs",
                                    "Previously reviewed Place differs")
                            SnapshotRemoteDefinitionRestore.PreviousState.UNRESOLVED ->
                                tr("snapshots.local_snapshot_restore_preview_panel.no_exact_stopped_place_verification",
                                    "No exact stopped/Place verification")
                        }
                        Text(item.name + " · " + item.hash.take(12) + ": " + explanation,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (previous.items.count {
                            it.state != SnapshotRemoteDefinitionRestore.PreviousState.VERIFIED_STOPPED
                        } > 8) Text(tr("snapshots.local_snapshot_restore_preview_panel.additional_unresolved_journal_entries_are_not_shown",
                            "Additional unresolved journal entries are not shown. Use individual read-only checks for their " +
                            "identities."),
                        style = MaterialTheme.typography.bodySmall)
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.read_only_on_the_remote_client_this",
                        "Read-only on the remote client. This check did not submit, start or retry a torrent. Journal verification " +
                        "may update only Chunks-owned local receipts."),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (remoteDefinitionRestore != null && remoteDefinitionFolderAccount != null &&
                    remoteDefinitionAccountLabel != null && target == SnapshotRestoreTarget.SERVER) {
                    Text(if (remoteSelectedPlace == null)
                        tr("snapshots.local_snapshot_restore_preview_panel.stopped_restore_uses_this_remote_clients_current",
                            "Stopped restore uses this remote client's current default folder.")
                    else tr("snapshots.local_snapshot_restore_preview_panel.selected_restore_folder_chunks_will_check_this",
                        "Selected restore folder: {remoteSelectedPlace}. Chunks will check this exact remote folder again before " +
                        "restoring.",
                        remoteSelectedPlace),
                        style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { chooseRemotePlace = true },
                            enabled = !remoteDefinitionBusy && !remoteBatchBusy && !reading,
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            GlyphLabel(R.drawable.chunks_glyph_folder, tr("snapshots.local_snapshot_restore_preview_panel.choose_restore_folder",
                                "Choose restore folder"))
                        }
                        if (remoteSelectedPlace != null) OutlinedButton(onClick = {
                            remoteSelectedPlace = null
                            remoteDefinitionReview = null
                            remoteBatchDraft = null
                            remoteBatchNotice = null
                            remotePreviousReport = null
                            remoteDefinitionNotice = null
                        }, enabled = !remoteDefinitionBusy && !remoteBatchBusy && !reading,
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("snapshots.local_snapshot_restore_preview_panel.use_remote_default", "Use remote default"))
                        }
                    }
                    if (chooseRemotePlace) RemoteFolderPicker(
                        remote = remoteDefinitionFolderAccount,
                        connectionName = remoteDefinitionAccountLabel,
                        initialFolder = remoteSelectedPlace,
                        onChoose = { selected ->
                            remoteSelectedPlace = selected
                            remoteDefinitionReview = null
                            remoteBatchDraft = null
                            remoteBatchNotice = null
                            remotePreviousReport = null
                            remoteDefinitionNotice = null
                            chooseRemotePlace = false
                        },
                        onDismiss = { chooseRemotePlace = false }
                    )
                }
                val bulkReview = remoteBatchDraft
                if (bulkReview != null && remoteBatchStoppedRestore != null &&
                    remoteDefinitionAccountLabel != null) {
                    RemoteSnapshotBatchStoppedConfirmation(
                        draft = bulkReview,
                        accountLabel = remoteDefinitionAccountLabel,
                        onCancel = { remoteBatchDraft = null },
                        onConfirm = {
                            remoteBatchDraft = null
                            if (!remoteBatchBusy && latestReady &&
                                latestHashes == comparedHashes &&
                                latestGeneration == comparedGeneration) {
                                remoteBatchBusy = true
                                remoteBatchNotice =
                                    tr("snapshots.local_snapshot_restore_preview_panel.checking_all_restore_journals_before_stopped_remote",
                                        "Checking all restore journals before stopped remote Adds…")
                                scope.launch {
                                    try {
                                        val report = remoteBatchStoppedRestore.execute(
                                            bulkReview, confirmed = true)
                                        remoteBatchNotice = if (report.complete) {
                                            tr("snapshots.local_snapshot_restore_preview_panel.stopped_remote_definitions_independently_verified_no_sta",
                                                "{verified}/{total} stopped remote definitions independently verified. No Start or " +
                                                "payload copy. Refresh the comparison to review saved priorities.",
                                                report.verified, report.total)
                                        } else {
                                            tr("snapshots.local_snapshot_restore_preview_panel.definitions_verified_before_the_group_stopped_reason",
                                                "{verified}/{total} definitions verified before the group stopped{stoppedAtHash}. " +
                                                "Reason: {stopName}. No automatic retry or rollback. Check previous remote restores " +
                                                "before considering another Add.",
                                                report.verified, report.total, (report.stoppedAtHash?.let {
                                                    tr("snapshots.local_snapshot_restore_preview_panel.at_infohash",
                                                        " at infohash {value}",
                                                        it.take(12))
                                                } ?: ""), (report.stop?.name ?: tr("common.unknown", "unknown")))
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        remoteBatchNotice =
                                            tr("snapshots.local_snapshot_restore_preview_panel.the_group_outcome_could_not_be_verified",
                                                "The group outcome could not be verified. No automatic retry. Check previous remote " +
                                                "restores.")
                                    } finally {
                                        remoteBatchBusy = false
                                    }
                                }
                            } else {
                                remoteBatchNotice = tr("snapshots.local_snapshot_restore_preview_panel.the_remote_comparison_changed_no_group_submission",
                                    "The remote comparison changed. No group submission was authorized.")
                            }
                        }
                    )
                }
                val definitionReview = remoteDefinitionReview
                if (definitionReview != null && remoteDefinitionRestore != null &&
                    remoteDefinitionActionScope != null && remoteDefinitionAccountLabel != null) {
                    RemoteSnapshotDefinitionConfirmation(
                        review = definitionReview, accountLabel = remoteDefinitionAccountLabel,
                        onDismiss = { remoteDefinitionReview = null },
                        onConfirm = {
                            remoteDefinitionReview = null
                            if (!remoteDefinitionBusy && latestReady && latestHashes == comparedHashes &&
                                latestGeneration == comparedGeneration) {
                                remoteDefinitionBusy = true
                                remoteDefinitionNotice = if (definitionReview.recoveryOnly)
                                    tr("snapshots.local_snapshot_restore_preview_panel.checking_the_previous_restore",
                                        "Checking the previous restore…") else tr("snapshots.local_snapshot_restore_preview_panel.restoring_one_stopped_definition",
                                        "Restoring one stopped definition…")
                                remoteDefinitionActionScope.launch {
                                    try {
                                        val outcome = if (definitionReview.recoveryOnly)
                                            remoteDefinitionRestore.reconcile(definitionReview)
                                        else remoteDefinitionRestore.restore(definitionReview, confirmed = true)
                                        remoteDefinitionNotice = when (outcome) {
                                            SnapshotRemoteDefinitionRestore.Outcome.VERIFIED ->
                                                tr("snapshots.local_snapshot_restore_preview_panel.stopped_at_the_reviewed_place_to_restore",
                                                    "Stopped at the reviewed Place. To restore saved priorities, compare this " +
                                                    "snapshot again and check the transfer’s current priorities.")
                                            SnapshotRemoteDefinitionRestore.Outcome.OBSERVED_STOPPED ->
                                                tr("snapshots.local_snapshot_restore_preview_panel.the_exact_transfer_is_stopped_at_the",
                                                    "The exact transfer is stopped at the reviewed Place. The origin of the " +
                                                    "registration could not be confirmed.")
                                            SnapshotRemoteDefinitionRestore.Outcome.STALE ->
                                                tr("snapshots.local_snapshot_restore_preview_panel.the_rtorrent_account_or_comparison_changed_review",
                                                    "The rTorrent account or comparison changed. Review again.")
                                            SnapshotRemoteDefinitionRestore.Outcome.BLOCKED ->
                                                tr("snapshots.local_snapshot_restore_preview_panel.no_add_was_sent_by_this_action",
                                                    "No Add was sent by this action. Check a previous stopped restore or refresh the " +
                                                    "comparison and review again.")
                                            SnapshotRemoteDefinitionRestore.Outcome.UNCERTAIN ->
                                                tr("snapshots.local_snapshot_restore_preview_panel.restore_not_verified_compare_again_and_check",
                                                    "Restore not verified. Compare again and check the previous stopped restore. " +
                                                    "Chunks did not retry the Add.")
                                        }
                                    } finally {
                                        remoteDefinitionBusy = false
                                    }
                                }
                            }
                        }
                    )
                }
                priorityReview?.let { review ->
                    if (onApplyPriorities != null) LocalSnapshotPriorityConfirmation(
                        review = review,
                        onConfirm = {
                            priorityReview = null
                            remotePriorityReview = null
                            if (latestReady && latestHashes == comparedHashes &&
                                latestGeneration == comparedGeneration) {
                                priorityNotice = tr("snapshots.local_snapshot_restore_preview_panel.applying_reviewed_priorities",
                                    "Applying reviewed priorities…")
                                onApplyPriorities(review, comparedGeneration) { priorityNotice = it }
                            } else priorityNotice = tr("common.the_local_inventory_changed_compare_the_snapshot",
                                "The Local inventory changed. Compare the snapshot again.")
                        },
                        onDismiss = { priorityReview = null }
                    )
                }
                remotePriorityReview?.let { review ->
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.current_rtorrent_priorities_independently_checked_change",
                        "Current rTorrent priorities independently checked. Changed: {changeCount}; unsupported Low choices: " +
                        "{unsupportedCount}. No remote priority was changed during review.",
                        review.changeCount, review.unsupportedCount),
                        style = MaterialTheme.typography.bodySmall)
                    val changes = review.rows.filter { it.saved != it.current }
                    changes.take(8).forEach { row ->
                        Text("#${row.file.index} ${row.file.path} · " +
                            "${row.current.label} → ${row.saved.label}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (changes.size > 8) Text(
                        tr("snapshots.local_snapshot_restore_preview_panel.additional_file_differences_none_applied_yet",
                            "{changesCount} additional file differences. None applied yet.",
                            changes.size - 8),
                        style = MaterialTheme.typography.bodySmall)
                    if (onApplyRemotePriorities != null && remotePriorityEntry != null &&
                        review.changeCount > 0 && review.unsupportedCount == 0) {
                        OutlinedButton(onClick = { confirmRemotePriorities = true },
                            enabled = !remoteApplying && latestReady,
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("snapshots.local_snapshot_restore_preview_panel.review_applying_saved_priorities",
                                "Review applying {changeCount} saved priorities",
                                review.changeCount))
                        }
                    }
                    val reviewedEntry = remotePriorityEntry
                    if (confirmRemotePriorities && reviewedEntry != null &&
                        onApplyRemotePriorities != null) {
                        RemoteSnapshotPriorityConfirmation(
                            entry = reviewedEntry, review = review,
                            onDismiss = { confirmRemotePriorities = false },
                            onConfirm = {
                                confirmRemotePriorities = false
                                remotePriorityReview = null
                                remotePriorityEntry = null
                                if (latestReady && latestHashes == comparedHashes &&
                                    latestGeneration == comparedGeneration && !remoteApplying) {
                                    remoteApplying = true
                                    priorityNotice = tr("snapshots.local_snapshot_restore_preview_panel.submitting_confirmed_rtorrent_priorities",
                                        "Submitting confirmed rTorrent priorities…")
                                    onApplyRemotePriorities(reviewedEntry, review, comparedGeneration) { notice ->
                                        remoteApplying = false
                                        priorityNotice = notice
                                    }
                                } else {
                                    priorityNotice =
                                        tr("snapshots.local_snapshot_restore_preview_panel.the_rtorrent_session_inventory_changed_compare_again",
                                            "The rTorrent session inventory changed. Compare again.")
                                }
                            }
                        )
                    }
                }
                result?.let { preview ->
                    // A sentence, not a heading: the readable sans (see ChunksTypography).
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.compared_with_current_transfers",
                        "Compared with {targetInventoryCount} current {noun} transfers.",
                        preview.targetInventoryCount, target.noun),
                        style = MaterialTheme.typography.titleSmall)
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.already_present_missing_definitions_needing_individual_r",
                        "Already present: {alreadyPresentCount}. Missing definitions needing individual review: {candidateCount}. Not " +
                        "recoverable from this file: {unavailableCount}.",
                        preview.alreadyPresentCount, preview.candidateCount, preview.unavailableCount))
                    if (preview.bep52Count > 0) {
                        Text(tr("snapshots.local_snapshot_restore_preview_panel.v2_and_hybrid_records_excluded_from_automatic",
                            "V2 and hybrid records excluded from automatic restore: {bep52Count}. {bep52Matches}",
                            preview.bep52Count, (preview.bep52Matches?.let { tr("snapshots.local_snapshot_restore_preview_panel.full_local_identity_matches",
                                "Full Local identity matches: {value}.",
                                it) }
                                ?: tr("snapshots.local_snapshot_restore_preview_panel.full_identities_could_not_be_compared_on",
                                    "Full identities could not be compared on this target."))))
                    }
                    fun checkLocalPriorities(read: suspend () -> LocalSnapshotPriorityRestore?) {
                        if (checkingPriorities) return
                        val generation = comparedGeneration
                        checkingPriorities = true
                        priorityNotice = tr("snapshots.local_snapshot_restore_preview_panel.checking_the_stopped_transfers_files",
                            "Checking the stopped transfer’s files…")
                        scope.launch {
                            try {
                                val review = read()
                                if (result !== preview) return@launch
                                priorityNotice = when {
                                    !latestReady || latestHashes != comparedHashes ||
                                        latestGeneration != generation || latestLocal != comparedLocal ->
                                        tr("common.the_local_inventory_changed_compare_the_snapshot",
                                            "The Local inventory changed. Compare the snapshot again.")
                                    review == null ->
                                        tr("snapshots.local_snapshot_restore_preview_panel.could_not_verify_a_stopped_local_transfer",
                                            "Could not verify a stopped Local transfer with matching files and no partial-piece " +
                                            "sidecar.")
                                    review.wouldReselectSkippedFile ->
                                        tr("snapshots.local_snapshot_restore_preview_panel.the_snapshot_would_reselect_skipped_files_use",
                                            "The snapshot would reselect skipped files. Use transfer Details to review those files.")
                                    review.changeCount == 0 ->
                                        tr("common.the_stopped_local_transfer_already_has_these",
                                            "The stopped Local transfer already has these file priorities.")
                                    else -> {
                                        priorityReview = review
                                        null
                                    }
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                if (result === preview)
                                    priorityNotice = tr("snapshots.local_snapshot_restore_preview_panel.could_not_verify_the_stopped_local_transfers",
                                        "Could not verify the stopped Local transfer’s files.")
                            } finally {
                                checkingPriorities = false
                            }
                        }
                    }
                    val localArchive = verifiedSource
                    if (target == SnapshotRestoreTarget.LOCAL && targetReady && !reading && localArchive != null &&
                        localObservations != null && comparedLocal == localObservations &&
                        onBep52 != null && restorePlace != null &&
                        comparedGeneration == mutationGeneration && comparedHashes == observedHashes) {
                        if (onBep52Group != null) LocalBep52GroupReview(localArchive, localObservations,
                            mutationGeneration, restorePlace, !checkingPriorities, onBep52Group)
                        LocalBep52RestoreReview(localArchive, localObservations, mutationGeneration, restorePlace,
                            onBep52, onBep52Alias, !checkingPriorities,
                            if (readBep52Priorities == null || onApplyPriorities == null) null else { source ->
                                checkLocalPriorities { readBep52Priorities(source) }
                            })
                    }
                    if (preview.blockedLocators > 0) {
                        Text(tr("snapshots.local_snapshot_restore_preview_panel.v1_records_share_a_local_id_with",
                            "{blockedLocators} v1 records share a Local ID with another or unverified identity. Restore and settings " +
                            "are unavailable for these records.",
                            preview.blockedLocators))
                    }
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.this_comparison_made_no_changes_separately_confirmed",
                        "This comparison made no changes. Separately confirmed file-priority or saved-alias actions can modify an " +
                        "already-present transfer."),
                        color = MaterialTheme.colorScheme.primary)
                    val batchReady = preview.entries.filter {
                        it.decision == SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW
                    }
                    val remoteMissingOriginals = batchReady.filter { candidate ->
                        verifiedSource?.manifest?.items?.any { original ->
                            original.infoHashV1 == candidate.infoHashV1 &&
                                original.recovery == SnapshotManifestV1.Recovery.METAINFO
                        } == true
                    }
                    if (remoteBatchStoppedRestore != null &&
                        remoteDefinitionAccountLabel != null &&
                        remoteMissingOriginals.size >= 2) {
                        val originals = remoteMissingOriginals.map { it.infoHashV1 to it.originalName }
                        androidx.compose.runtime.key(verifiedSource, comparedGeneration, remoteBatchStoppedRestore) {
                            RemoteRestoreSelection(originals, targetReady && !reading && !remoteBatchBusy &&
                                !remoteDefinitionBusy && remoteBatchDraft == null) { selectedHashes ->
                                val source = verifiedSource
                                val frozen = comparedHashes
                                val generation = comparedGeneration
                                val selected = remoteSelectedPlace
                                if (!remoteBatchBusy && !remoteDefinitionBusy &&
                                    source != null && frozen != null &&
                                    latestReady && latestHashes == frozen &&
                                    latestGeneration == generation) {
                                    remoteBatchDraft = null
                                    remoteBatchBusy = true
                                    remoteBatchNotice = tr("snapshots.local_snapshot_restore_preview_panel.preflighting_each_selected_original_the_remote_roster",
                                        "Preflighting each selected original, the remote roster and all previous Add journals…")
                                    scope.launch {
                                        try {
                                            val draft = remoteBatchStoppedRestore.prepare(
                                                source,
                                                selectedHashes,
                                                frozen, selectedPlace = selected)
                                            if (verifiedSource === source && result === preview &&
                                                latestReady && latestHashes == frozen &&
                                                latestGeneration == generation &&
                                                remoteSelectedPlace == selected) {
                                                remoteBatchDraft = draft
                                                remoteBatchNotice = if (draft == null)
                                                    tr("snapshots.local_snapshot_restore_preview_panel.could_not_verify_every_original_journal_exact",
                                                        "Could not verify every original, journal, exact account and chosen folder. " +
                                                        "No remote Add was sent.")
                                                else null
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            remoteBatchNotice =
                                                tr("snapshots.local_snapshot_restore_preview_panel.stopped_batch_review_failed_safely_no_remote",
                                                    "Stopped batch review failed safely. No remote Add was sent.")
                                        } finally {
                                            remoteBatchBusy = false
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (onReviewBatchRestore != null && batchReady.size >= 2) {
                        OutlinedButton(
                            onClick = {
                                try {
                                    check(latestReady && latestHashes == comparedHashes &&
                                        latestGeneration == comparedGeneration) {
                                        tr("snapshots.local_snapshot_restore_preview_panel.current_local_inventory_changed",
                                            "Current local inventory changed")
                                    }
                                    val verified = requireNotNull(verifiedSource) {
                                        tr("snapshots.local_snapshot_restore_preview_panel.verified_snapshot_has_expired",
                                            "Verified snapshot has expired")
                                    }
                                    check(batchReady.all { item ->
                                        verified.manifest.items.any { source ->
                                            source.infoHashV1 == item.infoHashV1 &&
                                                source.recovery == SnapshotManifestV1.Recovery.METAINFO
                                        }
                                    })
                                    onReviewBatchRestore(
                                        verified, batchReady.toList(),
                                        requireNotNull(comparedHashes).toList(), comparedGeneration)
                                    manualNotice = tr("snapshots.local_snapshot_restore_preview_panel.batch_is_awaiting_a_separate_local_place",
                                        "Batch is awaiting a separate Local Place and explicit stopped-restore confirmation. Nothing " +
                                        "was added.")
                                    error = null
                                } catch (_: Exception) {
                                    manualNotice = null
                                    error = tr("snapshots.local_snapshot_restore_preview_panel.batch_review_could_not_be_prepared_refresh",
                                        "Batch review could not be prepared. Refresh the local inventory and compare the snapshot " +
                                        "again.")
                                }
                            },
                            enabled = targetReady && !reading,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.review_missing_stopped_restores",
                            "Review {batchReadyCount} missing stopped restores",
                            batchReady.size)) }
                    }
                    // Read-only recovery must include exact metainfo identities
                    // already present in the target: a previous batch may have
                    // verified some items before dying. This never selects them
                    // for another Add or creates a missing restore journal.
                    val previousCandidates = preview.entries.filter { item ->
                        item.decision in setOf(
                            SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT,
                            SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW
                        ) && verifiedSource?.manifest?.items?.any { original ->
                            original.infoHashV1 == item.infoHashV1 &&
                                original.recovery == SnapshotManifestV1.Recovery.METAINFO
                        } == true
                    }
                    if (onReviewBatchRecovery != null && previousCandidates.size >= 2) {
                        OutlinedButton(
                            onClick = {
                                try {
                                    check(latestReady && latestHashes == comparedHashes &&
                                        latestGeneration == comparedGeneration) {
                                        tr("snapshots.local_snapshot_restore_preview_panel.current_local_inventory_changed",
                                            "Current local inventory changed")
                                    }
                                    onReviewBatchRecovery(
                                        requireNotNull(verifiedSource),
                                        previousCandidates.toList(),
                                        requireNotNull(comparedHashes).toList(),
                                        comparedGeneration)
                                    manualNotice = tr("snapshots.local_snapshot_restore_preview_panel.previous_group_check_is_awaiting_an_explicit",
                                        "Previous group check is awaiting an explicit read-only review of the original Local " +
                                        "destination. No transfer was changed.")
                                    error = null
                                } catch (_: Exception) {
                                    manualNotice = null
                                    error = tr("snapshots.local_snapshot_restore_preview_panel.the_previous_batch_check_could_not_be",
                                        "The previous batch check could not be prepared. Refresh the Local inventory and compare " +
                                        "again.")
                                }
                            },
                            enabled = targetReady && !reading,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.check_previous_restores_read_only",
                            "Check {previousCandidatesCount} previous restores (read-only)",
                            previousCandidates.size)) }
                    }
                    if (remoteDefinitionRestore != null && remoteDefinitionAccountLabel != null &&
                        previousCandidates.size >= 2) {
                        OutlinedButton(
                            onClick = {
                                val source = verifiedSource
                                val hashes = comparedHashes
                                val selected = remoteSelectedPlace
                                val generation = comparedGeneration
                                if (!remoteDefinitionBusy && source != null && hashes != null &&
                                    latestReady && latestHashes == hashes &&
                                    latestGeneration == generation) {
                                    remoteDefinitionReview = null
                                    remotePreviousReport = null
                                    remoteDefinitionBusy = true
                                    remoteDefinitionNotice =
                                        tr("snapshots.local_snapshot_restore_preview_panel.reading_existing_journals_and_current_stopped_remote",
                                            "Reading existing journals and current stopped remote transfers…")
                                    scope.launch {
                                        try {
                                            val report = remoteDefinitionRestore.inspectPreviousBatch(
                                                source, hashes, selectedPlace = selected)
                                            if (verifiedSource === source && result === preview &&
                                                latestReady && latestHashes == hashes &&
                                                latestGeneration == generation &&
                                                remoteSelectedPlace == selected) {
                                                remotePreviousReport = report
                                                remoteDefinitionNotice = if (report == null)
                                                    tr("snapshots.local_snapshot_restore_preview_panel.could_not_establish_a_complete_current_authenticated",
                                                        "Could not establish a complete, current authenticated remote and journal " +
                                                        "comparison. No Add was sent.")
                                                else null
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            remoteDefinitionNotice =
                                                tr("snapshots.local_snapshot_restore_preview_panel.previous_remote_batch_could_not_be_verified",
                                                    "Previous remote batch could not be verified. No Add was sent.")
                                        } finally {
                                            remoteDefinitionBusy = false
                                        }
                                    }
                                }
                            },
                            enabled = targetReady && !reading && !remoteDefinitionBusy && !remoteBatchBusy,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.check_previous_remote_restores_read_only",
                            "Check {previousCandidatesCount} previous remote restores (read-only)",
                            previousCandidates.size)) }
                    }
                    io.github.gamesbyian.chunks.ClearableTransferSearchField(
                        value = search,
                        onValueChange = { search = it; pageIndex = 0 },
                        label = tr("snapshots.local_snapshot_restore_preview_panel.search_compared_names_or_infohashes",
                            "Search compared names or infohashes")
                    )
                    // Wrap so every decision filter is reachable without sideways scrolling.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = chosenDecision == null,
                            onClick = { chosenDecision = null; pageIndex = 0 },
                            label = { Text(tr("common.all", "All")) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                        SnapshotRestorePreviewV1.Decision.entries.forEach { choice ->
                            FilterChip(
                                selected = chosenDecision == choice,
                                onClick = { chosenDecision = choice; pageIndex = 0 },
                                label = { Text(choice.name.replace('_', ' ').lowercase()) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            )
                        }
                    }
                    manualNotice?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    if (preview.containsSettings) Text(
                        tr("snapshots.local_snapshot_restore_preview_panel.restore_and_add_actions_below_do_not",
                            "Restore and Add actions below do not apply saved settings. {detail}",
                            when {
                                onApplyPriorities != null ->
                                    tr("snapshots.local_snapshot_restore_preview_panel.to_apply_priorities_review_a_stopped_local",
                                        "To apply priorities, review a stopped Local transfer separately.")
                                onApplyRemotePriorities != null ->
                                    tr("snapshots.local_snapshot_restore_preview_panel.to_apply_priorities_review_the_current_files",
                                        "To apply priorities, review the current files and confirm separately.")
                                else -> tr("snapshots.local_snapshot_restore_preview_panel.file_priorities_are_shown_for_review",
                                    "File priorities are shown for review.")
                            }),
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (onApplyAlias != null && target == SnapshotRestoreTarget.SERVER &&
                        preview.containsSettings) Text(
                        tr("snapshots.local_snapshot_restore_preview_panel.applying_a_saved_display_alias_only_changes",
                            "Applying a saved display alias only changes this device's Chunks label. It never renames the remote " +
                            "torrent or any files."),
                        style = MaterialTheme.typography.bodySmall
                    )
                    val shown = SnapshotRestoreCompareCatalogV1.select(
                        preview.entries, search, chosenDecision, pageIndex)
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.showing_of_matching_records_compared",
                        "Showing {shownFirst}–{shownLast} of {matches} matching records ({total} compared).",
                        shown.first, shown.last, shown.matches, shown.total),
                        style = MaterialTheme.typography.bodySmall)
                    shown.entries.forEach { entry ->
                        val category = when (entry.decision) {
                            SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT ->
                                target.presentLabel
                            SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW ->
                                tr("snapshots.local_snapshot_restore_preview_panel.missing_verified_torrent_metadata_needs_add_review",
                                    "Missing: verified torrent metadata needs Add review")
                            SnapshotRestorePreviewV1.Decision.MAGNET_NEEDS_REVIEW ->
                                tr("snapshots.local_snapshot_restore_preview_panel.missing_magnet_needs_metadata_discovery_and_add",
                                    "Missing: magnet needs metadata discovery and Add review")
                            SnapshotRestorePreviewV1.Decision.INVENTORY_ONLY ->
                                tr("snapshots.local_snapshot_restore_preview_panel.inventory_only_no_recovery_definition",
                                    "Inventory only: no recovery definition")
                            SnapshotRestorePreviewV1.Decision.SOURCE_FAILED ->
                                tr("snapshots.local_snapshot_restore_preview_panel.source_failed_no_recovery_definition",
                                    "Source failed: no recovery definition")
                        }
                        Text(entry.originalName + " · " + category,
                            style = MaterialTheme.typography.bodySmall)
                        if (preview.containsSettings) {
                            if (entry.displayAlias != null || entry.fileMappings.isNotEmpty()) {
                                Text(tr("snapshots.local_snapshot_restore_preview_panel.infohash",
                                    "Infohash {infoHashV1}",
                                    entry.infoHashV1),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            SnapshotSettingsPreview(entry, target)
                            if (readRemotePriorityReview != null &&
                                entry.fileMappings.isNotEmpty() &&
                                entry.decision == SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT) {
                                OutlinedButton(
                                    onClick = {
                                        val generation = comparedGeneration
                                        remotePriorityReview = null
                                        remotePriorityEntry = null
                                        checkingPriorities = true
                                        priorityNotice = tr("snapshots.local_snapshot_restore_preview_panel.reading_this_remote_clients_current_file_priorities",
                                            "Reading this remote client's current file priorities…")
                                        scope.launch {
                                            try {
                                                val checked = readRemotePriorityReview(entry)
                                                if (result !== preview) return@launch
                                                priorityNotice = when {
                                                    !latestReady || latestHashes != comparedHashes ||
                                                        latestGeneration != generation ->
                                                        tr("snapshots.local_snapshot_restore_preview_panel.the_remote_inventory_changed_compare_the_snapshot",
                                                            "The remote inventory changed. Compare the snapshot again.")
                                                    checked == null ->
                                                        tr("snapshots.local_snapshot_restore_preview_panel.the_exact_remote_transfer_original_file_layout",
                                                            "The exact remote transfer, original file layout or priorities could not " +
                                                            "be confirmed. No changes were made.")
                                                    else -> {
                                                        remotePriorityReview = checked
                                                        remotePriorityEntry = entry
                                                        tr("snapshots.local_snapshot_restore_preview_panel.current_rtorrent_priorities_checked_differ_saved_low",
                                                            "Current rTorrent priorities checked. {changeCount} differ; " +
                                                            "{unsupportedCount} saved Low choices are unsupported. {detail}",
                                                            checked.changeCount, checked.unsupportedCount, (if (onApplyRemotePriorities == null ||
                                                                checked.unsupportedCount > 0)
                                                                tr("snapshots.local_snapshot_restore_preview_panel.this_review_cannot_apply_changes",
                                                                    "This review cannot apply changes.")
                                                            else if (checked.changeCount == 0)
                                                                tr("snapshots.local_snapshot_restore_preview_panel.no_changes_are_needed",
                                                                    "No changes are needed.")
                                                            else tr("snapshots.local_snapshot_restore_preview_panel.apply_only_after_separate_confirmation",
                                                                "Apply only after separate confirmation.")))
                                                    }
                                                }
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (_: Exception) {
                                                if (result === preview)
                                                    priorityNotice = tr("snapshots.local_snapshot_restore_preview_panel.could_not_check_this_remote_clients_current",
                                                        "Could not check this remote client's current file priorities.")
                                            } finally {
                                                checkingPriorities = false
                                            }
                                        }
                                    },
                                    enabled = !checkingPriorities && !remoteApplying,
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.check_current_rtorrent_file_priorities",
                                    "Check current rTorrent file priorities")) }
                            }
                            if (readPriorityReview != null && onApplyPriorities != null &&
                                entry.fileMappings.isNotEmpty() &&
                                entry.decision == SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT) {
                                OutlinedButton(
                                    onClick = {
                                        checkLocalPriorities { readPriorityReview(entry) }
                                    },
                                    enabled = !checkingPriorities,
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.check_local_files_for_priority_restore",
                                    "Check Local files for priority restore")) }
                            }

                            if (onApplyAlias != null && entry.displayAlias != null &&
                                entry.displayAlias != entry.originalName &&
                                entry.decision == SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT) {
                                OutlinedButton(
                                    onClick = {
                                        if (latestReady && latestHashes == comparedHashes &&
                                            latestGeneration == comparedGeneration) {
                                            aliasNotice = tr("snapshots.local_snapshot_restore_preview_panel.checking_the_display_alias",
                                                "Checking the {targetTitle} display alias…",
                                                target.title)
                                            onApplyAlias(entry, comparedGeneration) { aliasNotice = it }
                                        } else {
                                            error = tr("snapshots.local_snapshot_restore_preview_panel.the_inventory_changed_compare_the_snapshot_again",
                                                "The {noun} inventory changed. Compare the snapshot again.",
                                                target.noun)
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.apply_saved_alias_if_this_transfer_has",
                                    "Apply saved alias if this transfer has none")) }
                            } else if (entry.displayAlias != null) {
                                Text(tr("snapshots.local_snapshot_restore_preview_panel.alias_application_is_unavailable_for_this_target",
                                    "Alias application is unavailable for this target transfer."),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        // Both present and missing snapshot identities may have
                        // an interrupted journal. Checking its status never
                        // authorizes another Add, even if inventory is absent.
                        if (entry.decision in setOf(
                                SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT,
                                SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW
                            ) && onReviewPreviousRestore != null &&
                            verifiedSource?.manifest?.items?.singleOrNull {
                                it.infoHashV1 == entry.infoHashV1
                            }?.recovery == SnapshotManifestV1.Recovery.METAINFO) {
                            OutlinedButton(
                                onClick = {
                                    try {
                                        check(latestReady &&
                                            latestHashes == comparedHashes &&
                                            latestGeneration == comparedGeneration) {
                                            tr("snapshots.local_snapshot_restore_preview_panel.current_local_inventory_changed",
                                                "Current local inventory changed")
                                        }
                                        val source = requireNotNull(verifiedSource)
                                        SnapshotVerifiedTorrentDocumentV1.prepare(
                                            source, entry.infoHashV1)
                                        onReviewPreviousRestore(
                                            source, entry,
                                            requireNotNull(comparedHashes).toList(),
                                            comparedGeneration)
                                        manualNotice = tr("snapshots.local_snapshot_restore_preview_panel.previous_restore_check_is_ready_for_a",
                                            "Previous restore check is ready for a separate read-only destination review. No Add " +
                                            "occurred.")
                                        error = null
                                    } catch (_: Exception) {
                                        manualNotice = null
                                        error = tr("snapshots.local_snapshot_restore_preview_panel.the_previous_restore_check_could_not_be",
                                            "The previous restore check could not be prepared. Refresh this snapshot comparison.")
                                    }
                                },
                                enabled = targetReady && !reading,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text(tr("common.check_previous_stopped_restore", "Check previous stopped restore")) }
                        }
                        if (remoteDefinitionRestore != null && remoteDefinitionAccountLabel != null &&
                            entry.decision in setOf(
                                SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT,
                                SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW
                            ) && verifiedSource?.manifest?.items?.any {
                                it.infoHashV1 == entry.infoHashV1 &&
                                    it.recovery == SnapshotManifestV1.Recovery.METAINFO
                            } == true) {
                            val canRestore = entry.decision ==
                                SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val choices = if (canRestore) listOf(false, true) else listOf(true)
                                for (recoveryOnly in choices) {
                                    OutlinedButton(
                                        onClick = {
                                            val source = verifiedSource
                                            val hashes = comparedHashes
                                            if (!remoteDefinitionBusy && source != null && hashes != null &&
                                                latestReady && latestHashes == hashes &&
                                                latestGeneration == comparedGeneration) {
                                                remoteDefinitionBusy = true
                                                remoteDefinitionNotice = tr("snapshots.local_snapshot_restore_preview_panel.checking_the_rtorrent_account_and_place",
                                                    "Checking the rTorrent account and Place…")
                                                scope.launch {
                                                    try {
                                                        val review = remoteDefinitionRestore.review(
                                                            source, entry.infoHashV1, hashes, recoveryOnly,
                                                            selectedPlace = remoteSelectedPlace)
                                                        if (latestReady && latestHashes == hashes &&
                                                            latestGeneration == comparedGeneration &&
                                                            verifiedSource === source) {
                                                            remoteDefinitionReview = review
                                                            remoteDefinitionNotice = if (review == null)
                                                                tr("snapshots.local_snapshot_restore_preview_panel.could_not_verify_this_rtorrent_account_stopped",
                                                                    "Could not verify this rTorrent account, stopped Add capability, " +
                                                                    "or selected remote folder. No Add was sent.")
                                                            else null
                                                        }
                                                    } finally {
                                                        remoteDefinitionBusy = false
                                                    }
                                                }
                                            }
                                        },
                                        enabled = targetReady && !reading && !remoteDefinitionBusy && !remoteBatchBusy,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    ) {
                                        Text(if (recoveryOnly) tr("common.check_previous_remote_restore", "Check previous remote restore")
                                            else tr("snapshots.local_snapshot_restore_preview_panel.review_stopped_remote_restore",
                                                "Review stopped remote restore"))
                                    }
                                }
                            }
                        }
                        if (entry.decision == SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW &&
                            onPrepareAdd != null) {
                            OutlinedButton(
                                onClick = {
                                    prepareComparedRow(entry, tr("snapshots.local_snapshot_restore_preview_panel.cannot_prepare_this_torrent",
                                        "Cannot prepare this torrent: "),
                                        prepare = { source, row, hashes, generation ->
                                            SnapshotManualAddReviewV1.prepareDocument(
                                                source, row, hashes, hashes, generation, generation, true
                                            ).copyVerifiedBytes()
                                        },
                                        use = { _, bytes, _, _ ->
                                            onPrepareAdd(bytes)
                                            tr("snapshots.local_snapshot_restore_preview_panel.original_torrent_prepared_for_add_review_choose",
                                                "Original torrent prepared for {noun} Add review. Choose its Place and confirm Add " +
                                                "separately. No restore occurred.",
                                                target.noun)
                                        })
                                },
                                enabled = targetReady && !reading && !preparingRow,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text(target.addLabel) }
                        }
                        if (entry.decision == SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW &&
                            onReviewOneRestore != null) {
                            OutlinedButton(
                                onClick = {
                                    prepareComparedRow(entry, tr("snapshots.local_snapshot_restore_preview_panel.restore_preparation_failed",
                                        "Restore preparation failed: "),
                                        prepare = { source, row, hashes, generation ->
                                            SnapshotManualAddReviewV1.prepareDocument(
                                                source, row, hashes, hashes, generation, generation, true)
                                        },
                                        use = { source, original, hashes, generation ->
                                            onReviewOneRestore(source, original, hashes.toList(), generation)
                                            tr("snapshots.local_snapshot_restore_preview_panel.stopped_restore_is_awaiting_a_separate_destination",
                                                "Stopped restore is awaiting a separate destination and action review. Nothing was " +
                                                "added.")
                                        })
                                },
                                enabled = targetReady && !reading && !preparingRow,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.review_journalled_stopped_restore",
                                "Review journalled stopped restore")) }
                        }
                        if (entry.decision == SnapshotRestorePreviewV1.Decision.MAGNET_NEEDS_REVIEW &&
                            onPrepareMagnet != null) {
                            OutlinedButton(
                                onClick = {
                                    prepareComparedRow(entry, tr("snapshots.local_snapshot_restore_preview_panel.cannot_prepare_this_magnet",
                                        "Cannot prepare this magnet: "),
                                        prepare = { source, row, hashes, generation ->
                                            SnapshotManualAddReviewV1.prepareMagnet(
                                                source, row, hashes, hashes, generation, generation, true)
                                        },
                                        use = { _, link, _, _ ->
                                            onPrepareMagnet(link)
                                            tr("snapshots.local_snapshot_restore_preview_panel.magnet_prepared_for_add_review_confirm_add",
                                                "Magnet prepared for {noun} Add review. Confirm Add separately. No restore occurred.",
                                                target.noun)
                                        })
                                },
                                enabled = targetReady && !reading && !preparingRow,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text(tr("snapshots.local_snapshot_restore_preview_panel.review_magnet_in_add",
                                "Review magnet in {noun} Add",
                                target.noun)) }
                        }
                    }
                    if (shown.entries.isEmpty()) {
                        Text(tr("snapshots.local_snapshot_restore_preview_panel.no_records_match_these_filters_no_restore",
                            "No records match these filters. No restore action was attempted."))
                    }
                    if (shown.hasPrevious || shown.hasNext) {
                        Row(Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                OutlinedButton(
                                    onClick = { pageIndex = (shown.page - 1).coerceAtLeast(0) },
                                    enabled = shown.hasPrevious,
                                    modifier = place) { Text(tr("snapshots.local_snapshot_restore_preview_panel.previous_comparisons",
                                        "Previous comparisons")) }
                                OutlinedButton(
                                    onClick = { pageIndex = shown.page + 1 },
                                    enabled = shown.hasNext,
                                    modifier = place) { Text(tr("snapshots.local_snapshot_restore_preview_panel.next_comparisons",
                                        "Next comparisons")) }
                            }
                        }
                    }
                    Text(tr("snapshots.local_snapshot_restore_preview_panel.next_steps_are_explicit_place_remapping_a",
                        "Next steps are explicit Place remapping, a durable per-item import journal and exact-hash readback. A " +
                        "preview alone cannot authorize restoration."),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
