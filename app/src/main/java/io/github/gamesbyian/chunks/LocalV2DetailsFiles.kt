package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalVerifiedFileInventory
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** The short Local ID locates a candidate. The full digest, native generation and Place own this review. */
internal fun LocalTorrentEngine.reviewV2Files(expected: UnifiedTransferObservation): LocalVerifiedFileInventory? {
    val identity = expected.key.identity
    if (expected.key.environment != EnvironmentSnapshots.LOCAL || identity.v1 != null || identity.v2 == null ||
        expected.localRegistration.isNullOrBlank()) return null
    val key = identity.legacyLocator()
    val inventory = readVerifiedFileInventory(key) ?: return null
    val row = inventory.status
    if (row.verifiedV2Identity != identity || row.nativeReviewToken != expected.localRegistration ||
        row.savePath != expected.reportedSaveFolder || row.infoHash != key) return null
    return inventory.takeIf { registrationCurrent(row) }
}

/** Use current verified counts. A new owner or layout invalidates even a completed scan. */
internal fun LocalTorrentEngine.checkV2Disk(
    expected: UnifiedTransferObservation, shown: List<LocalTransferFile>, current: () -> Boolean
): io.github.gamesbyian.chunks.engine.LocalFileDiskCheck.Report? {
    fun matches(files: List<LocalTransferFile>) = files.size == shown.size && files.indices.all {
        files[it].copy(doneBytes = shown[it].doneBytes) == shown[it]
    }
    if (!current()) return null
    val start = reviewV2Files(expected) ?: return null
    if (!matches(start.files)) return null
    val report = checkLocalAllocation(
        java.io.File(start.status.savePath), start.files)
    val after = reviewV2Files(expected) ?: return null
    return report.takeIf { matches(after.files) && current() }
}

/** Copies and deliveries of this exact v2 registration, offered once its status is read back. */
@Composable
internal fun LocalV2FileDelivery(expected: UnifiedTransferObservation) {
    val engine = LocalEngineHolder.current() ?: return
    val revision = LocalDetailsRuns.revisions[expected.key.infoHash] ?: 0
    val finished = expected.progressPpm == 1_000_000
    var reviewed by remember(engine, expected.localRegistration, revision, finished) { mutableStateOf<LocalTransferStatus?>(null) }
    LaunchedEffect(engine, expected.localRegistration, revision, finished) {
        reviewed = withContext(Dispatchers.IO) { engine.reviewV2Files(expected)?.status }
    }
    reviewed?.let { row ->
        if (row.progressPpm == 1_000_000) LocalLibraryCopyPanel(row)
        if (row.error == null) LocalFolderDeliveryPanel(row)
    }
}

@Composable
internal fun LocalV2DetailsFiles(expected: UnifiedTransferObservation, locked: Boolean,
                                 parent: DetailCopyOwner?,
                                 inspection: @Composable (LocalTransferStatus, DetailCopyOwner?) -> Unit) {
    val digest = expected.key.infoHash
    val engine = LocalEngineHolder.current() ?: return
    val revision = LocalDetailsRuns.revisions[digest] ?: 0
    val startOpen = startsOpen()
    var expanded by rememberSaveable(digest) { mutableStateOf(startOpen) }
    var refresh by remember { mutableStateOf(0) }
    val fence = LocalMutationFence.revision
    val scope = parent?.generation to fence.snapshot()
    var review by remember(refresh, scope, engine, expected.key, expected.localRegistration, expected.reportedSaveFolder,
        expected.started, expanded, revision, locked) { mutableStateOf<LocalVerifiedFileInventory?>(null) }
    var unavailable by remember(refresh, scope, expanded, revision, locked, expected.localRegistration) { mutableStateOf(false) }
    if (!startOpen) OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_FILES)
            .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
        Text(if (expanded) tr("common.hide_files_priorities", "Hide files & priorities") else tr("common.files_priorities", "Files & priorities…"))
    }
    if (!expanded) return
    LaunchedEffect(refresh, scope, engine, expected.key, expected.localRegistration, expected.reportedSaveFolder,
        expected.started, revision, locked) {
        if (locked) return@LaunchedEffect
        val inventory = withContext(Dispatchers.IO) { engine.reviewV2Files(expected) }
        review = inventory
        unavailable = inventory == null
    }
    if (locked) { Text(tr("local_v2_details_files.waiting_for_fresh_local_status", "Waiting for fresh Local status…")); return }
    OutlinedButton(onClick = { refresh++ }, modifier = Modifier.heightIn(min = 48.dp)) {
        GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_v2_details_files.refresh_file_progress", "Refresh file progress"))
    }
    val inventory = review
    if (inventory == null) {
        Text(if (unavailable) tr("local_v2_details_files.the_current_v2_file_list_could_not",
            "The current v2 file list could not be verified. If a stopped check is pending, use Recheck files first.") else tr("common.loading_files",
            "Loading files…"))
        return
    }
    val row = inventory.status
    val editable = expected.started == false && row.stopped && !row.automaticallyManaged && !row.waitingForSlot
    if (!editable) Text(tr("local_v2_details_files.stop_this_transfer_outside_the_automatic_queue",
        "Stop this transfer outside the automatic queue to change its files."))
    fun change(action: () -> String) {
        if (!editable || locked || review !== inventory) return
        LocalDetailsRuns.run(digest) {
            val fresh = engine.reviewV2Files(expected)?.status
            if (LocalEngineHolder.current() !== engine || fresh == null || fresh.automaticallyManaged ||
                fresh.waitingForSlot || !engine.registrationStillStopped(row))
                localFileBatchFeedback(LocalFileBatchOutcome.STALE_REVIEW)
            else action()
        }
    }
    fun wanted(files: List<LocalTransferFile>, want: Boolean) = change {
        localFileBatchFeedback(engine.setFilesWantedBatch(row.infoHash, files, want, registration = row, checkpoint = true))
    }
    val generation = remember(inventory, scope, revision, refresh) { Any() }
    var attached by remember(generation) { mutableStateOf(true) }
    androidx.compose.runtime.DisposableEffect(generation) { onDispose { attached = false } }
    val owner = parent?.let {
        DetailCopyOwner(generation) {
            attached && expanded && review === inventory && it.current() &&
                fence.isCurrent(scope.second) && !fence.blocksMutations() &&
                LocalEngineHolder.current() === engine && engine.fileCopyGeneration(row.infoHash) == row.nativeReviewToken
        }
    }
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val fileSource = remember(app, row, expected, locked) { if (locked) null else localFileSource(app, row.infoHash, { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }, expected) }
    FileActionsHost(fileSource, digest) {
        LocalFileSelection(inventory.files, locked || !editable, transferKey = digest, copyOwner = owner,
            finishInOrder = { shown ->
                if (editable && !locked && owner != null)
                    FinishInOrderPanel(row.infoHash, shown, false, registration = row) { refresh++ }
            },
            onFocusEpisodes = { plan -> change {
                localEpisodeFocusFeedback(FinishInOrderController.focusOnce(FinishInOrderStore(app), plan) {
                    engine.focusEpisodesOnce(row.infoHash, plan, registration = row, checkpoint = true)
                })
            } },
            onBatchFileWanted = ::wanted,
            onFilePriority = { file, priority -> change {
                localFilePriorityFeedback(engine.setFilePriority(row.infoHash, file, priority, registration = row, checkpoint = true))
            } },
            onFileWanted = { index, want ->
                inventory.file(index)?.let { wanted(listOf(it), want) }
            })
    }
    androidx.compose.runtime.key(revision, row.nativeReviewToken) {
        LocalFilesOnDiskCheck(digest, row.savePath, inventory.files, owner) { _, shown ->
            engine.checkV2Disk(expected, shown) { LocalEngineHolder.current() === engine }
        }
        io.github.gamesbyian.chunks.media.ui.PlexNameCheck(digest,
            remember(inventory.files) { inventory.files.map { it.path } }, owner)
        if (owner != null) {
            val completed = rememberLocalCompletedMediaFiles(row.savePath, inventory.files)
            io.github.gamesbyian.chunks.media.ui.LocalMediaInspectionPicker(completed, owner) { owner.current() }
        }
        inspection(row, owner)
    }
}
