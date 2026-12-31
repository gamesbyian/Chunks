package io.github.gamesbyian.chunks

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.engine.LocalPendingDefinition
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPendingRequest
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalPendingRequestReview(row: UnifiedTransferObservation, owner: DetailCopyOwner) {
    val key = row.key.identity.v1 ?: return
    val token = row.localRegistration ?: return
    val place = row.reportedSaveFolder ?: return
    val engine = LocalEngineHolder.current() ?: return
    val current by rememberUpdatedState(owner.current)
    var open by remember(key, token, place, engine, owner.generation, row.started) { mutableStateOf(false) }
    OutlinedButton({ open = !open }, Modifier.heightIn(min = 48.dp)) {
        Text(if (open) tr("local_pending_request_review.close_saved_magnet_review", "Close saved magnet review") else tr("local_pending_request_review.check_saved_magnet_request",
            "Check saved magnet request"))
    }
    if (!open) return
    val revision = LocalDetailsRuns.revisions[key] ?: 0
    var reading by remember(revision) { mutableStateOf(true) }
    var request by remember(revision) { mutableStateOf<LocalPendingRequest?>(null) }
    LaunchedEffect(revision) {
        val result = withContext(Dispatchers.IO) {
            try {
                if (current() && engine === LocalEngineHolder.current()) engine.pendingRequest(key, token, place)
                else null
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (current() && engine === LocalEngineHolder.current()) request = result
        reading = false
    }
    val saved = request
    when {
        reading -> Text(tr("local_pending_request_review.checking_saved_magnet", "Checking saved magnet…"))
        saved == null -> Text(tr("local_pending_request_review.could_not_confirm_the_saved_request_refresh",
            "Could not confirm the saved request. Refresh the transfer to check for metadata."))
        else -> {
            Text(tr("local_pending_request_review.requested_topics_at_last_check_metadata_must",
                "Requested topics at last check. Metadata must still verify these hashes."))
            Text(tr("common.v1_2", "v1 · {v1}", saved.v1))
            saved.proposedV2?.let { Text(tr("local_pending_request_review.v2", "v2 · {value}", it)) }
            Text(saved.indices?.let { tr("local_pending_request_review.requested_file_numbers_starting_at_0",
                "Requested file numbers (starting at 0) · {value}",
                it) }
                ?: tr("local_pending_request_review.no_file_filter_in_the_saved_magnet", "No file filter in the saved magnet"))
            Text(if (saved.startRequested) tr("local_pending_request_review.start_requested_after_metadata_and_transfer_checks",
                "Start requested after metadata and transfer checks.")
                else tr("local_pending_request_review.no_automatic_start_requested_after_metadata",
                    "No automatic Start requested after metadata."))
            if (row.started == false && !saved.startRequested) {
                androidx.compose.runtime.key(engine, owner.generation, token, place, revision) {
                    PendingDocumentReview(engine, key, token, place) {
                        current() && engine === LocalEngineHolder.current()
                    }
                }
            }
            if (saved.startRequested) {
                val locked by LocalMutationFence.revision.blockingState
                OutlinedButton(onClick = {
                    if (current() && engine === LocalEngineHolder.current()) LocalDetailsRuns.run(key) {
                        if (engine === LocalEngineHolder.current() && engine.cancelPendingStart(key, token, place))
                            tr("local_pending_request_review.automatic_start_cancelled_the_magnet_can_keep",
                                "Automatic Start cancelled. The magnet can keep fetching metadata.")
                        else tr("local_pending_request_review.automatic_start_cancellation_was_not_confirmed_refresh",
                            "Automatic Start cancellation was not confirmed. Refresh and check this transfer.")
                    }
                }, enabled = !locked && LocalDetailsRuns.running[key] != true,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("local_pending_request_review.cancel_automatic_start_and_keep_fetching_metadata",
                        "Cancel automatic Start and keep fetching metadata"))
                }
            }
        }
    }
}

@Composable
private fun PendingDocumentReview(engine: LocalTorrentEngine, hash: String, token: String, place: String,
                                  authorized: () -> Boolean) {
    val allowed by rememberUpdatedState(authorized)
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val locked by LocalMutationFence.revision.blockingState
    var choosing by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }
    var donors by remember { mutableStateOf(emptyList<LocalStoppedSwarmReview.Sample>()) }
    var choosingCopies by remember { mutableStateOf(false) }
    var copies by remember { mutableStateOf(emptyList<android.net.Uri>()) }
    var proposal by remember { mutableStateOf<LocalPendingDefinition?>(null) }
    var problem by remember { mutableStateOf("") }
    val copyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!choosingCopies) return@rememberLauncherForActivityResult
        choosingCopies = false
        if (uris.isEmpty() || !allowed()) return@rememberLauncherForActivityResult
        val next = addLayerDocuments(copies, uris)
        if (next == null) problem = tr("local_pending_request_review.choose_up_to_32_distinct_files_your",
            "Choose up to 32 distinct files. Your previous selection is unchanged.")
        else copies = next
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!choosing) return@rememberLauncherForActivityResult
        choosing = false
        val selected = donors
        donors = emptyList()
        if (uri == null || !allowed()) return@rememberLauncherForActivityResult
        val sources = copies
        reading = true
        scope.launch {
            try {
                val review = withContext(Dispatchers.IO) {
                    try {
                        val bytes = SharedTorrentDocument.readPickedCandidate(resolver, uri)
                        if (!allowed() || uri in sources) return@withContext null
                        val payload = if (sources.isEmpty()) null else resolver.readLayerCopies(sources, selected) ?: return@withContext null
                        if (selected.isNotEmpty()) return@withContext LocalStoppedSwarmReview.pendingLayers(
                            engine, hash, token, place, bytes, selected, payload.orEmpty()) { isActive && allowed() }
                        if (allowed()) LocalPendingDefinition.review(engine, hash, token, place, bytes, payload?.map { io.github.gamesbyian.chunks.engine.PieceBytes.Memory(it) }) else null
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { null }
                }
                if (allowed()) {
                    proposal = review
                    if (review != null) copies = emptyList()
                    if (review == null) problem = tr("local_pending_request_review.could_not_confirm_the_public_definition_requested",
                        "Could not confirm the public definition, requested files or stopped folder. The magnet is unchanged.")
                }
            } finally { reading = false }
        }
    }
    val enabled = !finding && !choosing && !choosingCopies && !reading && !locked && LocalDetailsRuns.running[hash] != true
    val touch = Modifier.heightIn(min = 48.dp)
    fun choose(selected: List<LocalStoppedSwarmReview.Sample>) {
        if (!enabled || !allowed()) return
        donors = selected.toList()
        proposal = null
        problem = ""
        choosing = true
        try { picker.launch(arrayOf("*/*")) }
        catch (_: android.content.ActivityNotFoundException) {
            choosing = false
            donors = emptyList()
            problem = tr("common.no_document_picker_is_available", "No document picker is available.")
        }
    }
    OutlinedButton(onClick = { choose(emptyList()) }, enabled = enabled, modifier = touch) {
        Text(if (reading) tr("common.checking_definition", "Checking definition…") else tr("local_pending_request_review.check_a_matching_torrent_offline",
            "Check a matching .torrent offline"))
    }
    if (proposal == null) {
        Text(tr("local_pending_request_review.if_a_hybrid_torrent_lacks_piece_layers",
            "If a hybrid .torrent lacks piece layers, choose the matching files first. Chunks reads up to 32 files: 64 GiB total from " +
            "other transfers, 8 MiB from the file picker, without changing them."))
        OutlinedButton(onClick = {
            if (allowed()) {
                choosingCopies = true
                problem = ""
                try { copyPicker.launch(arrayOf("*/*")) }
                catch (_: android.content.ActivityNotFoundException) {
                    choosingCopies = false
                    problem = tr("common.no_document_picker_is_available", "No document picker is available.")
                }
            }
        }, enabled = enabled && copies.size < 32, modifier = touch) {
            Text(if (copies.isEmpty()) tr("local_pending_request_review.choose_files_for_missing_layers", "Choose files for missing layers") else tr("local_pending_request_review.add_matching_files",
                "Add matching files"))
        }
        LocalLayerSourcePicker(engine, null, enabled, { finding = it },
            LocalPendingDefinition.Target(hash, token, place)) { chosen, total, _ ->
            val extra = if (copies.isEmpty()) "" else tr("local_pending_request_review.and_selected_documents",
                " and {copiesCount} selected documents",
                copies.size)
            OutlinedButton(enabled = enabled && chosen.size + copies.size <= 32,
                modifier = touch, onClick = { choose(chosen) }) {
                Text(tr("local_pending_request_review.choose_a_hybrid_torrent_and_check_bytes",
                    "Choose a hybrid .torrent and check {total} bytes{extra} offline",
                    total, extra))
            }
        }
        if (copies.isNotEmpty()) OutlinedButton(onClick = { copies = emptyList(); problem = "" },
            enabled = enabled, modifier = touch) { Text(tr("local_pending_request_review.clear_selected_files",
                "Clear {copiesCount} selected files",
                copies.size)) }
    }
    if (problem.isNotEmpty()) Text(problem)
    val review = proposal ?: return
    Text(tr("local_pending_request_review.bytes", "{reviewName} · {reviewCount} bytes\n{place}", review.name, review.size, place))
    review.identity.v2?.let { Text(tr("local_pending_request_review.verified_v2", "Verified v2 · {value}", it)) }
    Text(tr("local_pending_request_review.replace_the_pending_magnet_with_this_stopped",
        "Replace the pending magnet with this stopped definition in the same folder. Keep the magnet’s trackers, web seeds and " +
        "requested file numbers. Those addresses may be contacted after Start. Ignore the document’s trackers and web seeds. Existing " +
        "files stay in place."))
    OutlinedButton(onClick = {
        if (allowed() && proposal === review) {
            proposal = null
            LocalDetailsRuns.run(hash) {
                when (engine.supplyPendingDocument(review) { allowed() }) {
                    LocalCommandOutcome.VERIFIED -> tr("local_pending_request_review.verified_the_stopped_transfer_open_it_in",
                        "Verified the stopped transfer. Open it in Transfers to review its files.")
                    LocalCommandOutcome.REFUSED -> tr("local_pending_request_review.the_request_folder_or_review_changed_nothing",
                        "The request, folder or review changed. Nothing was replaced.")
                    else -> tr("local_pending_request_review.recovery_could_not_be_confirmed_reopen_the",
                        "Recovery could not be confirmed. Reopen the Local engine to check the saved transfer.")
                }
            }
        }
    }, enabled = enabled, modifier = touch) { Text(tr("local_pending_request_review.use_definition_and_keep_stopped",
        "Use definition and keep stopped")) }
}
