package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Only compose inside the exact client's already-authorized Details route. */
@Composable
internal fun TransferOutcomeSection(
    scope: String,
    infoHash: String,
    observation: OutcomeObservation,
    copyOwner: DetailCopyOwner? = null,
    localRegistration: String? = null,
    clock: () -> Long = System::currentTimeMillis
) {
    val context = LocalContext.current
    val store = remember(context) { TransferOutcomeStore(context) }
    key(scope, infoHash) { ScopedTransferOutcome(scope, infoHash, observation, store, copyOwner, localRegistration, clock) }
}

internal fun outcomeTime(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

/** Plain wording for the data milestone; never claims more than the receipt or the current read shows. */
internal fun dataMilestoneLines(outcome: TransferOutcome, observation: OutcomeObservation): List<String> {
    val receipt = outcome.dataVerified
    if (receipt != null) {
        val lines = mutableListOf(tr("common.data_verified_complete",
            "Data verified: complete. {sourceLabel}, {outcomeTime}.",
            receipt.source.label, outcomeTime(receipt.observedAtMillis)))
        if (observation.current && !observation.verifiesData)
            lines += tr("transfer_outcome_section.the_current_read_shows_less_than_complete",
                "The current read shows less than complete. The earlier receipt stays until you clear it.")
        return lines
    }
    return listOf(tr("transfer_outcome_section.data_verified_not_yet", "Data verified: not yet. {detail}", when {
        !observation.current -> tr("transfer_outcome_section.waiting_for_a_current_read_of_this",
            "Waiting for a current read of this transfer.")
        observation.metadataPending == true -> tr("transfer_outcome_section.waiting_for_the_torrents_metadata",
            "Waiting for the torrent's metadata.")
        observation.checkingExistingData == true -> tr("transfer_outcome_section.the_client_is_checking_existing_data",
            "The client is checking existing data.")
        observation.hasError -> tr("common.the_client_reports_an_error_for_this", "The client reports an error for this transfer.")
        else -> observation.settledProgressPpm?.let { tr("transfer_outcome_section.verified_so_far",
            "{value}% verified so far.",
            it / 10_000) }
            ?: tr("transfer_outcome_section.the_client_does_not_report_verified_progress", "The client does not report verified progress.")
    }))
}

@Composable
private fun ScopedTransferOutcome(
    scope: String,
    infoHash: String,
    observation: OutcomeObservation,
    store: TransferOutcomeStore,
    copyOwner: DetailCopyOwner?,
    localRegistration: String?,
    clock: () -> Long
) {
    var loaded by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<TransferOutcome?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    var writeUnverified by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var editingGoal by remember { mutableStateOf(false) }
    var goalDraft by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val coroutine = rememberCoroutineScope()

    LaunchedEffect(reload, store) {
        loaded = false
        unavailable = false
        try {
            val read = withContext(Dispatchers.IO) { store.read(scope, infoHash) }
            outcome = read.outcome
            writeUnverified = read.writeUnverified
            loaded = true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            unavailable = true
        }
    }

    fun requestSave(expected: TransferOutcome?, proposed: TransferOutcome?, done: String, onVerified: () -> Unit = {}) {
        if (saving) return
        saving = true
        coroutine.launch {
            try {
                val result = withContext(Dispatchers.IO) { store.save(scope, infoHash, expected, proposed) }
                outcome = result.observed
                when (result.status) {
                    TransferOutcomeStore.SaveStatus.VERIFIED -> {
                        writeUnverified = false
                        editingGoal = false
                        status = done
                        onVerified()
                    }
                    TransferOutcomeStore.SaveStatus.CONFLICT -> { unavailable = true; status = tr("transfer_outcome_section.the_outcome_changed_reload_it",
                        "The outcome changed. Reload it.") }
                    TransferOutcomeStore.SaveStatus.UNVERIFIED -> {
                        writeUnverified = true
                        status = tr("transfer_outcome_section.save_could_not_be_verified_review_the",
                            "Save could not be verified. Review the observed outcome.")
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                unavailable = true
                status = tr("transfer_outcome_section.save_outcome_uncertain_reload_the_current_outcome",
                    "Save outcome uncertain. Reload the current outcome.")
            } finally {
                saving = false
            }
        }
    }

    // Record the data receipt only from a current exact read, once, through the same verified write.
    val current = outcome
    LaunchedEffect(current, observation.verifiesData, loaded, unavailable, writeUnverified) {
        if (loaded && !unavailable && !writeUnverified && current != null && current.dataVerified == null &&
            observation.verifiesData) {
            requestSave(current, current.observe(observation, clock()), tr("transfer_outcome_section.data_verified_receipt_recorded",
                "Data verified: receipt recorded."))
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("transfer_outcome_section.outcome", "Outcome"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            when {
                unavailable -> {
                    Text(tr("transfer_outcome_section.saved_outcome_unavailable", "Saved outcome unavailable."), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    OutlinedButton(onClick = { reload++ }, enabled = !saving,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_outcome_section.reload_outcome", "Reload outcome")) }
                }
                !loaded -> Text(tr("transfer_outcome_section.loading_outcome", "Loading outcome…"))
                current == null -> {
                    Text(tr("transfer_outcome_section.optional_chunks_can_record_when_this_transfers",
                        "Optional. Chunks can record when this transfer's data is verified, and you can add your own goal. Stored on " +
                        "this device only."), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { requestSave(null, TransferOutcome.start(clock()), tr("transfer_outcome_section.tracking_this_outcome",
                        "Tracking this outcome.")) },
                        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_outcome_section.track_outcome",
                            "Track outcome")) }
                }
                else -> {
                    if (writeUnverified) Text(tr("transfer_outcome_section.the_current_outcome_is_not_confirmed_saved",
                        "The current outcome is not confirmed saved."),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Text(when (current.aggregate) {
                        TransferOutcome.Aggregate.IN_PROGRESS -> tr("transfer_outcome_section.outcome_in_progress", "Outcome: in progress")
                        TransferOutcome.Aggregate.COMPLETE_VERIFIED -> tr("transfer_outcome_section.outcome_complete_verified_by_chunks",
                            "Outcome: complete, verified by Chunks")
                        TransferOutcome.Aggregate.COMPLETE_WITH_YOUR_CONFIRMATION ->
                            tr("transfer_outcome_section.outcome_complete_including_your_own_confirmation",
                                "Outcome: complete, including your own confirmation")
                    }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    dataMilestoneLines(current, observation).forEachIndexed { index, line ->
                        Text(line, modifier = Modifier.exactValues { if (index == 0) time(tr("common.observed", "Observed"), current.dataVerified?.observedAtMillis) })
                    }
                    if (!saving && !writeUnverified && observation.current && copyOwner != null) {
                        current.dataVerified?.let { receipt ->
                            TransferOutcomeReceiptCopy(scope, infoHash, store, receipt, copyOwner)
                        }
                    }
                    if (current.dataVerified != null) OutlinedButton(
                        onClick = { requestSave(current, current.clearVerification(clock()), tr("transfer_outcome_section.data_receipt_cleared",
                            "Data receipt cleared.")) },
                        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_outcome_section.clear_data_receipt",
                            "Clear data receipt")) }
                    val goal = current.ownGoal
                    if (goal == null && !editingGoal && !saving && !writeUnverified && observation.current &&
                        copyOwner != null && localRegistration != null && scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE) {
                        EarlierLocalRecordReview(infoHash, localRegistration, copyOwner, "goal",
                            { proof -> store.earlierGoal(proof)?.takeIf { it.target == current } },
                            store::copyEarlierGoal, { reload++ }) {
                            Text(requireNotNull(it.source.ownGoal))
                            Text(tr("transfer_outcome_section.only_the_goal_text_will_be_copied",
                                "Only the goal text will be copied. It starts unmarked. Data receipts and next steps stay separate."))
                        }
                    }
                    when {
                        editingGoal -> {
                            OutlinedTextField(value = goalDraft, onValueChange = {
                                if (it.length <= TransferOutcome.MAX_GOAL_LENGTH && it.none { c -> c == '\u0000' || c == '\n' || c == '\r' })
                                    goalDraft = it
                            }, label = { Text(tr("transfer_outcome_section.your_own_goal", "Your own goal")) }, singleLine = true, enabled = !saving,
                                modifier = Modifier.fillMaxWidth().testTag("transfer-outcome-goal-input"))
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                OutlinedButton(onClick = { requestSave(current, current.withGoal(goalDraft, clock()),
                                    if (goalDraft.isBlank()) tr("transfer_outcome_section.your_goal_removed", "Your goal removed.") else tr("transfer_outcome_section.your_goal_saved",
                                        "Your goal saved.")) },
                                    enabled = !saving && goalDraft.trim() != goal.orEmpty(),
                                    modifier = place) { Text(tr("transfer_outcome_section.save_your_goal", "Save your goal")) }
                                OutlinedButton(onClick = { editingGoal = false }, enabled = !saving,
                                    modifier = place) { Text(tr("transfer_outcome_section.cancel_goal_edit", "Cancel goal edit")) }
                            }
                        }
                        goal == null -> OutlinedButton(onClick = { goalDraft = ""; editingGoal = true }, enabled = !saving,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_outcome_section.add_your_own_goal",
                                "Add your own goal")) }
                        else -> {
                            val marked = current.ownGoalMarkedAtMillis
                            Text(tr("transfer_outcome_section.your_goal", "Your goal: {goal}", goal))
                            Text(if (marked == null) tr("transfer_outcome_section.not_marked_done_chunks_cannot_check_this",
                                "Not marked done. Chunks cannot check this goal.")
                                else tr("transfer_outcome_section.marked_done_by_you_chunks_did_not",
                                    "Marked done by you, {outcomeTime}. Chunks did not verify it.",
                                    outcomeTime(marked)),
                                modifier = Modifier.exactValues { time(tr("transfer_outcome_section.marked_done", "Marked done"), marked) })
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                OutlinedButton(onClick = {
                                    requestSave(current, current.markGoalDone(marked == null, clock()),
                                        if (marked == null) tr("transfer_outcome_section.marked_done_by_you", "Marked done by you.") else tr("transfer_outcome_section.your_mark_removed",
                                            "Your mark removed."))
                                }, enabled = !saving, modifier = place) {
                                    Text(if (marked == null) tr("transfer_outcome_section.mark_your_goal_done", "Mark your goal done") else tr("transfer_outcome_section.undo_your_mark",
                                        "Undo your mark"))
                                }
                                OutlinedButton(onClick = { goalDraft = goal; editingGoal = true }, enabled = !saving,
                                    modifier = place) { Text(tr("transfer_outcome_section.edit_your_goal", "Edit your goal")) }
                            }
                        }
                    }
                    if (!editingGoal) TransferTaskCheckpoint(current.checkpoint, observation, saving,
                        reviewCopy = if (!saving && !writeUnverified && observation.current && copyOwner != null) {
                            { step -> TransferNextStepCopy(scope, infoHash, store, step, copyOwner) }
                        } else null) { step, onVerified ->
                            requestSave(current, current.withNextStep(step, observation, clock()),
                                if (step == null) tr("transfer_outcome_section.next_step_cleared", "Next step cleared.") else tr("transfer_outcome_section.next_step_saved_on_this_device",
                                    "Next step saved on this device."), onVerified)
                        }
                    Text(tr("transfer_outcome_section.stopping_tracking_keeps_the_transfer_its_files",
                        "Stopping tracking keeps the transfer, its files and its note."),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { requestSave(current, null, tr("transfer_outcome_section.stopped_tracking_this_outcome",
                        "Stopped tracking this outcome.")) },
                        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_outcome_section.stop_tracking_outcome",
                            "Stop tracking outcome")) }
                }
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}

@Composable
private fun TransferTaskCheckpoint(
    checkpoint: OutcomeCheckpoint?,
    observation: OutcomeObservation,
    saving: Boolean,
    reviewCopy: (@Composable (OutcomeCheckpoint) -> Unit)?,
    onSave: (String?, () -> Unit) -> Unit
) {
    var draft by remember { mutableStateOf<String?>(null) }
    var opened by remember { mutableStateOf(false) }
    val text = draft
    when {
        text != null -> {
            OutlinedTextField(value = text, onValueChange = { value ->
                if (value.length <= TransferOutcome.MAX_GOAL_LENGTH &&
                    value.none { it == '\u0000' || it == '\n' || it == '\r' }) draft = value
            }, label = { Text(tr("transfer_outcome_section.your_next_step", "Your next step")) }, singleLine = true, enabled = !saving,
                modifier = Modifier.fillMaxWidth())
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { onSave(text.trim()) { draft = null; opened = true } },
                    enabled = !saving && TransferOutcome.validGoal(text.trim()) && text.trim() != checkpoint?.nextStep,
                    modifier = place) { Text(tr("transfer_outcome_section.save_next_step", "Save next step")) }
                OutlinedButton(onClick = { draft = null }, enabled = !saving,
                    modifier = place) { Text(tr("transfer_outcome_section.cancel_next_step_edit", "Cancel next step edit")) }
            }
        }
        checkpoint == null -> OutlinedButton(onClick = { draft = "" }, enabled = !saving,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_outcome_section.save_a_next_step", "Save a next step")) }
        !opened -> OutlinedButton(onClick = { opened = true }, enabled = !saving,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_outcome_section.continue_task", "Continue task")) }
        else -> {
            Text(tr("transfer_outcome_section.your_next_step_2", "Your next step: {nextStep}", checkpoint.nextStep))
            Text(tr("transfer_outcome_section.saved_on_this_device",
                "Saved on this device {outcomeTime}.",
                outcomeTime(checkpoint.savedAtMillis)),
                modifier = Modifier.exactValues { time(tr("common.saved_2", "Saved"), checkpoint.savedAtMillis) })
            val before = checkpoint.progressPpm
            val now = observation.settledProgressPpm
            Text(when {
                !observation.current -> tr("transfer_outcome_section.reconnect_to_this_client_or_refresh_it",
                    "Reconnect to this client or refresh it to check current progress.")
                observation.checkingExistingData == true -> tr("transfer_outcome_section.the_client_is_checking_existing_data",
                    "The client is checking existing data.")
                observation.hasError -> tr("common.the_client_reports_an_error_for_this", "The client reports an error for this transfer.")
                now == null -> tr("transfer_outcome_section.the_client_has_not_reported_current_verified",
                    "The client has not reported current verified progress.")
                before == null -> tr("transfer_outcome_section.the_client_now_reports_verified",
                    "The client now reports {now}% verified.",
                    now / 10_000)
                before == now -> tr("transfer_outcome_section.the_client_still_reports_verified",
                    "The client still reports {now}% verified.",
                    now / 10_000)
                else -> tr("transfer_outcome_section.verified_progress_when_saved_was_the_client",
                    "Verified progress when saved was {before}%. The client now reports {now}%.",
                    before / 10_000, now / 10_000)
            }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            reviewCopy?.invoke(checkpoint)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { draft = checkpoint.nextStep }, enabled = !saving,
                    modifier = place) { Text(tr("transfer_outcome_section.edit_next_step", "Edit next step")) }
                OutlinedButton(onClick = { onSave(null) { opened = false } }, enabled = !saving,
                    modifier = place) { Text(tr("transfer_outcome_section.clear_next_step", "Clear next step")) }
            }
        }
    }
}
