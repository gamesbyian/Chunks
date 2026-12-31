package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.gamesbyian.chunks.LocalCapacityStartReview.Approval
import io.github.gamesbyian.chunks.LocalCapacityStartReview.Request
import io.github.gamesbyian.chunks.LocalStartCapacity.Action
import io.github.gamesbyian.chunks.LocalStartCapacity.Slot
import io.github.gamesbyian.chunks.l10n.tr

/** Owned by the authenticated view, never by an evictable row. Consent does not survive recreation. */
internal class LocalCapacityDialog {
    private val consent = CapacityReviewHost<Request, Approval>()

    suspend fun review(request: Request): Approval? = consent.review(request)

    @Composable
    fun Host() = consent.Host { request, finish -> LocalCapacityPrompt(request, finish) }
}

@Composable
internal fun LocalCapacityPrompt(request: Request, finish: (Approval?) -> Unit) {
    val plan = request.plan
    if (request.heldFiles != null) {
        HeldMagnetFilesPrompt(request, finish)
        return
    }
    if (request.pending != null) {
        PendingCapacityPrompt(request, finish)
        return
    }
    var excluded by remember(request) { mutableStateOf(emptySet<String>()) }
    // Draft exclusions never alter the engine roster or the separate Queue next review.
    val draft = remember(plan, excluded) {
        if (excluded.isEmpty()) plan else LocalStartCapacity(plan.target, plan.roster, plan.limits, plan.protected + excluded)
    }
    var choices by remember(request) { mutableStateOf(emptyMap<String, Action>()) }
    var preview by remember(request) { mutableStateOf(false) }
    var waiting by remember(request) { mutableStateOf(false) }
    var deleting by remember(request) { mutableStateOf(false) }
    val deletes = choices.filterValues { it == Action.DELETE }.keys
    val selectedRows = plan.active.filter { it.infoHash in choices }
    fun available(action: Action, row: io.github.gamesbyian.chunks.engine.LocalTransferStatus) = when (action) {
        Action.RETURN -> plan.canReturn(row)
        Action.DELETE -> row.infoHash in request.deletionScopes && row.verifiedV2Identity?.let {
            val scope = request.deletionScopes.getValue(row.infoHash)
            it.legacyLocator() == row.infoHash && scope.owner == it && scope.registration == row.nativeReviewToken
        } != false
        else -> true
    }
    val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    val list = androidx.compose.runtime.key(preview, deleting) { rememberLazyListState() }
    val touch = Modifier.heightIn(min = 48.dp)
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text(when {
                        waiting -> tr("local_capacity_dialog.review", "Review {queueLabel}", plan.queueLabel)
                        deleting -> tr("local_capacity_dialog.confirm_permanent_deletion", "Confirm permanent deletion")
                        preview -> tr("local_capacity_dialog.review_changes", "Review changes")
                        else -> tr("local_capacity_dialog.queue_full_this_device", "Queue full · This device")
                    }, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    Text(tr("local_capacity_dialog.start_on_this_device", "Start on this device · {targetName}", plan.target.name))
                    Text(plan.target.queueTopics())
                    if (plan.category(plan.target) == null || plan.active.any { plan.category(it) == null })
                        Text(tr("local_capacity_dialog.some_categories_are_unknown_only_the_overall",
                            "Some categories are unknown. Only the overall count includes those jobs. Make room is unavailable."))
                    if (plan.active.any { !it.metadataKnown && plan.category(it) == Slot.DOWNLOAD })
                        Text(tr("local_capacity_dialog.active_metadata_fetches_count_as_downloads_and",
                            "Active metadata fetches count as downloads and stay protected. You can make room with other eligible " +
                            "transfers. File deletion waits for metadata."))
                    Text(tr("local_capacity_dialog.native_automatic_limits_observed_predicted_manual_starts",
                        "Native automatic limits · observed → predicted. Manual starts may exceed these limits."))
                    plan.counts(plan.freed(choices)).forEach {
                        Text(if (waiting) it.copy(predicted = it.observed).line() else it.line())
                    }
                    if (waiting) Text(tr("local_capacity_dialog.no_active_transfer_will_be_stopped_this",
                        "No active transfer will be stopped. This download waits in its current position and can start automatically " +
                        "when a slot opens. Stop cancels the wait. An engine restart restores it stopped."))
                    Text(tr("local_capacity_dialog.selected_of_active",
                        "{choicesCount} selected of {activeCount} active",
                        choices.size, plan.active.size), Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    })
                    if (!preview) {
                        Text(tr("local_capacity_dialog.choose_any_number_pause_and_stop_both",
                            "Choose any number. Pause and Stop both hold until resumed. Return to queue allows automatic starts until " +
                            "engine restart. It may keep running and frees no guaranteed slot. Restored jobs start stopped."))
                        plan.queueNextBlock()?.let { Text(tr("local_capacity_dialog.unavailable",
                            "{queueLabel} unavailable. {value}",
                            plan.queueLabel, it)) }
                        if (excluded.isNotEmpty()) {
                            Text(tr("local_capacity_dialog.left_out_of_this_selection_automatic_queue",
                                "{excludedCount} left out of this selection. Automatic queue rules still apply.",
                                excluded.size))
                            OutlinedButton({ excluded = emptySet() }, touch) { Text(tr("local_capacity_dialog.clear_exclusions",
                                "Clear exclusions")) }
                        }
                        draft.remainingSlots(choices).forEach { line ->
                            Text(line, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                        draft.suggestHolds(choices)?.let { proposal ->
                            Text(tr("local_capacity_dialog.keep_your_choices_and_add_the_fewest",
                                "Keep your choices and add the fewest pauses needed. Within the required groups, prefer lower " +
                                "combined traffic and leave checks until last."))
                            OutlinedButton({ choices = proposal }, touch) {
                                Text(tr("local_capacity_dialog.suggest_pauses_add",
                                    "Suggest pauses · add {proposalCount}",
                                    proposal.size - choices.size))
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ choices = draft.eligible.associate { it.infoHash to Action.HOLD } },
                                touch, enabled = draft.eligible.isNotEmpty()) { Text(tr("local_capacity_dialog.select_all_eligible_for_pause",
                                    "Select all eligible for Pause")) }
                            val groups = draft.eligible.mapNotNull(plan::category).distinct()
                            if (groups.size > 1) for (group in groups) {
                                val next = draft.addHolds(choices, group)
                                OutlinedButton({ choices = next }, touch, enabled = next != choices) {
                                    Text(tr("local_capacity_dialog.add_unselected_for_pause",
                                        "Add unselected for Pause · {groupLabel}",
                                        group.label))
                                }
                            }
                            OutlinedButton({ choices = emptyMap() }, touch) { Text(tr("common.clear_selection", "Clear selection")) }
                            if (selectedRows.isNotEmpty()) {
                                for (action in Action.entries) {
                                    OutlinedButton({ choices = choices.mapValues { action } }, touch,
                                        enabled = selectedRows.all { available(action, it) }) {
                                        Text(tr("local_capacity_dialog.all_selected", "All selected · {actionLabel}", action.label))
                                    }
                                }
                            }
                        }
                    }
                    OutlinedButton({ finish(null) }, touch) { Text(tr("common.cancel", "Cancel")) }
                }
                if (waiting && plan.waiters.isNotEmpty()) {
                    item { Text(tr("local_capacity_dialog.already_waiting_ahead_of_this_download",
                        "Already waiting ahead of this download · {waitersCount}",
                        plan.waiters.size)) }
                    items(plan.waiters, key = { it.infoHash }) { row ->
                        Text(tr("local_capacity_dialog.keep_waiting",
                            "{rowName} · Keep waiting\n{queueTopics}",
                            row.name, row.queueTopics()))
                    }
                }
                items(if (preview && !waiting) selectedRows else plan.active, key = { it.infoHash }) { row ->
                    val id = row.infoHash
                    val chosen = choices[id]
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(row.name, Modifier.semantics { heading() })
                        Text(tr("local_capacity_dialog.this_device", "This device · {queueTopics}", row.queueTopics()))
                        Text(tr("local_capacity_dialog.overall",
                            "{categoryLabel} · Overall · {progressPpm}%",
                            plan.category(row)?.label ?: tr("common.other", "Other"), row.progressPpm / 10_000))
                        Text(tr("local_capacity_dialog.down_b_s_up_b_s",
                            "Down {downloadPayloadRateBytesPerS} B/s · Up {uploadPayloadRateBytesPerSec} B/s",
                            row.downloadPayloadRateBytesPerSecond, row.uploadPayloadRateBytesPerSecond))
                        if (row.payloadDownloadedBytes > 0)
                            RatioBadge(row.payloadUploadedBytes.toDouble() / row.payloadDownloadedBytes)
                        if (preview) {
                            Text(if (waiting) tr("local_capacity_dialog.keep_downloading", "Keep downloading") else requireNotNull(chosen).label)
                            if (chosen == Action.DELETE) Text(tr("local_capacity_dialog.delete_files_permanently",
                                "Delete {filesCount} files permanently",
                                request.deletionScopes.getValue(id).files.size))
                        } else if (id in plan.protected) {
                            Text(tr("local_capacity_dialog.unavailable_2", "Unavailable · {protectionReason}", plan.protectionReason(row)))
                        } else if (id in excluded) {
                            OutlinedButton({ excluded = excluded - id }, touch) { Text(tr("local_capacity_dialog.allow_changes_to",
                                "Allow changes to {rowName}",
                                row.name)) }
                        } else {
                            OutlinedButton({
                                choices = choices - id
                                excluded = excluded + id
                            }, touch) { Text(tr("local_capacity_dialog.leave_unchanged", "Leave {rowName} unchanged", row.name)) }
                            for (action in Action.entries) {
                                val enabled = available(action, row)
                                OutlinedButton(onClick = {
                                    choices = if (chosen == action) choices - id else choices + (id to action)
                                }, enabled = enabled, modifier = touch.semantics {
                                    selected = chosen == action
                                    contentDescription = tr("local_capacity_dialog.this_device_2",
                                        "{actionLabel} · {rowName} · This device",
                                        action.label, row.name)
                                }) {
                                    Text(if (chosen == action) tr("local_capacity_dialog.selected",
                                        "Selected · {actionLabel}",
                                        action.label) else action.label)
                                }
                                if (!enabled && action == Action.RETURN)
                                    Text(requireNotNull(plan.returnBlock(row)))
                                if (!enabled && action == Action.DELETE)
                                    Text(request.unavailable[id] ?: tr("local_capacity_dialog.deletion_needs_verified_exclusive_files_and_stable",
                                        "Deletion needs verified exclusive files and stable file identities."))
                            }
                        }
                    }
                }
                if (deleting) {
                    item {
                        Text(tr("local_capacity_dialog.permanent_deletion_stops_seeding_and_removes_the",
                            "Permanent deletion stops seeding and removes the selected transfers and listed files from this device. " +
                            "Each file must have exclusive ownership. Changed or shared files block the request. Cancel sends no " +
                            "changes."))
                    }
                    for (id in deletes.sorted()) {
                        item { Text(tr("local_capacity_dialog.delete_files_for",
                            "Delete files for {queueTopics}",
                            selectedRows.single { it.infoHash == id }.queueTopics()), Modifier.semantics { heading() }) }
                        val scope = request.deletionScopes.getValue(id)
                        val transfer = selectedRows.single { it.infoHash == id }
                        item {
                            Text(tr("local_capacity_dialog.this_device_3", "This device · {transferName}", transfer.name))
                            Text(tr("local_capacity_dialog.folder", "Folder · {savePath}", transfer.savePath))
                            Text(tr("local_capacity_dialog.files_bytes_at_review",
                                "Files · {filesCount} · {scopeBytes} bytes at review",
                                scope.files.size, scope.bytes))
                        }
                        items(scope.files) { file ->
                            Text(file.path)
                            Text(tr("local_capacity_dialog.bytes", "{fileBytes} bytes", file.bytes))
                        }
                    }
                }
                item {
                    if (!preview && choices.isNotEmpty() && !plan.approved(choices))
                        Text(tr("local_capacity_dialog.select_transfers_that_free_every_required_slot",
                            "Select transfers that free every required slot."))
                    if (!preview && choices.isEmpty() && plan.canQueueNext())
                        OutlinedButton({ waiting = true; preview = true }, touch) { Text(plan.queueLabel) }
                    if (!waiting && choices.isEmpty()) Text(tr("local_capacity_dialog.start_anyway_may_exceed_the_automatic_limits",
                        "Start anyway may exceed the automatic limits. No changes will be sent to other transfers."))
                    Button(onClick = {
                        when {
                            waiting -> finish(Approval(emptyMap(), emptySet(), false, queueNext = true))
                            !preview -> preview = true
                            deletes.isNotEmpty() && !deleting -> deleting = true
                            deletes.isNotEmpty() -> confirmSensitive(tr("local_capacity_dialog.delete_the_listed_files",
                                "Delete the listed files")) {
                                finish(Approval(choices, deletes, choices.isEmpty()))
                            }
                            else -> finish(Approval(choices, deletes, choices.isEmpty()))
                        }
                    }, enabled = choices.isEmpty() || plan.approved(choices), modifier = touch) {
                        Text(when {
                            waiting -> tr("local_capacity_dialog.confirm", "Confirm {queueLabel}", plan.queueLabel)
                            deleting -> tr("local_capacity_dialog.delete_listed_files_apply_changes_and_start",
                                "Delete listed files, apply changes and start")
                            preview && deletes.isNotEmpty() -> tr("local_capacity_dialog.review_permanent_deletion",
                                "Review permanent deletion")
                            preview && choices.isEmpty() -> tr("common.start_anyway", "Start anyway")
                            preview -> tr("local_capacity_dialog.apply_changes_and_start", "Apply changes and start")
                            choices.isEmpty() -> tr("common.review_start_anyway", "Review Start anyway")
                            else -> tr("common.review_make_room_and_start", "Review Make room and start")
                        })
                    }
                    if (preview) OutlinedButton({ preview = false; deleting = false; waiting = false }, touch) { Text(tr("common.edit_choices",
                        "Edit choices")) }
                    OutlinedButton({ finish(null) }, touch) { Text(tr("common.cancel_without_changes", "Cancel without changes")) }
                }
            }
        }
    }
}

private fun io.github.gamesbyian.chunks.engine.LocalTransferStatus.queueTopics(): String {
    val identity = verifiedV2Identity ?: return infoHash
    return listOfNotNull(identity.v1?.let { "v1 · $it" }, identity.v2?.let { "v2 · $it" }).joinToString("\n")
}

@Composable
private fun PendingCapacityPrompt(request: Request, finish: (Approval?) -> Unit) {
    val pending = requireNotNull(request.pending)
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text(tr("local_capacity_dialog.queue_full_fetch_metadata", "Queue full · Fetch metadata?"), Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge)
                    Text(request.plan.target.name)
                    Text(tr("local_capacity_dialog.requested_v1", "Requested v1 · {v1}", pending.v1))
                    pending.proposedV2?.let { Text(tr("common.requested_v2", "Requested v2 · {value}", it)) }
                    Text(tr("local_capacity_dialog.folder", "Folder · {savePath}", request.plan.target.savePath))
                    pending.indices?.let { Text(tr("local_capacity_dialog.requested_file_numbers", "Requested file numbers · {value}", it)) }
                    request.plan.counts().forEach { Text(it.line()) }
                    Text(tr("local_capacity_dialog.this_lookup_can_exceed_the_current_limits",
                        "This lookup can exceed the current limits. No other transfers will change. Payload download can start " +
                        "automatically when metadata arrives if the file, folder and queue checks pass."))
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ finish(null) }, place) { Text(tr("local_capacity_dialog.keep_stopped", "Keep stopped")) }
                        Button({ finish(Approval(emptyMap(), emptySet(), overrideLimit = true)) }, place) {
                            Text(tr("local_capacity_dialog.fetch_metadata_and_request_start", "Fetch metadata and request Start"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeldMagnetFilesPrompt(request: Request, finish: (Approval?) -> Unit) {
    val files = requireNotNull(request.heldFiles)
    val target = request.plan.target
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text(tr("local_capacity_dialog.review_magnet_files", "Review magnet files"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    Text(target.name)
                    Text(target.savePath)
                    target.deferredStartNotice?.let { Text(it) }
                    Text(tr("local_capacity_dialog.current_selection_of_files",
                        "Current selection · {filesCount} of {filesCount2} files",
                        files.count { it.wanted }, files.size))
                    Text(tr("local_capacity_dialog.keep_stopped_to_change_files_in_details",
                        "Keep stopped to change files in Details. Queue limits are checked separately."))
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ finish(null) }, place) { Text(tr("local_capacity_dialog.keep_stopped", "Keep stopped")) }
                        Button({ finish(Approval(emptyMap(), emptySet(), false, confirmFiles = true)) }, place) {
                            Text(tr("local_capacity_dialog.continue_with_current_selection", "Continue with current selection"))
                        }
                    }
                }
                items(files, key = { it.index }) { file ->
                    Text(tr("local_capacity_dialog.download",
                        "{wanted, select, yes {Download} other {Skip}} · {index} · {path}",
                        file.wanted, file.index, file.path))
                }
            }
        }
    }
}
