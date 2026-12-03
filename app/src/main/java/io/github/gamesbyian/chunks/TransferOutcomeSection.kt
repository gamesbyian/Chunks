package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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

/** Only compose inside the exact client's already-authorized Details route. */
@Composable
internal fun TransferOutcomeSection(
    scope: String,
    infoHash: String,
    observation: OutcomeObservation,
    clock: () -> Long = System::currentTimeMillis
) {
    val context = LocalContext.current
    val store = remember(context) { TransferOutcomeStore(context) }
    key(scope, infoHash) { ScopedTransferOutcome(scope, infoHash, observation, store, clock) }
}

internal fun outcomeTime(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

/** Plain wording for the data milestone; never claims more than the receipt or the current read shows. */
internal fun dataMilestoneLines(outcome: TransferOutcome, observation: OutcomeObservation): List<String> {
    val receipt = outcome.dataVerified
    if (receipt != null) {
        val lines = mutableListOf("Data verified: complete. " + receipt.source.label + ", " +
            outcomeTime(receipt.observedAtMillis) + ".")
        if (observation.current && !observation.verifiesData)
            lines += "The current read shows less than complete. The earlier receipt stays until you clear it."
        return lines
    }
    return listOf("Data verified: not yet. " + when {
        !observation.current -> "Waiting for a current read of this transfer."
        observation.metadataPending == true -> "Waiting for the torrent's metadata."
        observation.checkingExistingData == true -> "The client is checking existing data."
        observation.hasError -> "The client reports an error for this transfer."
        observation.progressPpm == null -> "The client does not report verified progress."
        else -> "${observation.progressPpm / 10_000}% verified so far."
    })
}

@Composable
private fun ScopedTransferOutcome(
    scope: String,
    infoHash: String,
    observation: OutcomeObservation,
    store: TransferOutcomeStore,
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

    fun requestSave(expected: TransferOutcome?, proposed: TransferOutcome?, done: String) {
        if (saving) return
        saving = true
        coroutine.launch {
            try {
                val result = withContext(Dispatchers.IO) { store.save(scope, infoHash, expected, proposed) }
                outcome = result.observed
                when (result.status) {
                    TransferOutcomeStore.SaveStatus.VERIFIED -> { writeUnverified = false; editingGoal = false; status = done }
                    TransferOutcomeStore.SaveStatus.CONFLICT -> { unavailable = true; status = "The outcome changed. Reload it." }
                    TransferOutcomeStore.SaveStatus.UNVERIFIED -> {
                        writeUnverified = true
                        status = "Save could not be verified. Review the observed outcome."
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                unavailable = true
                status = "Save outcome uncertain. Reload the current outcome."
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
            requestSave(current, current.observe(observation, clock()), "Data verified: receipt recorded.")
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Outcome", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            when {
                unavailable -> {
                    Text("Saved outcome unavailable.", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    OutlinedButton(onClick = { reload++ }, enabled = !saving,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Reload outcome") }
                }
                !loaded -> Text("Loading outcome…")
                current == null -> {
                    Text("Optional. Chunks can record when this transfer's data is verified, and you can add your " +
                        "own goal. Stored on this device only.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { requestSave(null, TransferOutcome.start(clock()), "Tracking this outcome.") },
                        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text("Track outcome") }
                }
                else -> {
                    if (writeUnverified) Text("The current outcome is not confirmed saved.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Text(when (current.aggregate) {
                        TransferOutcome.Aggregate.IN_PROGRESS -> "Outcome: in progress"
                        TransferOutcome.Aggregate.COMPLETE_VERIFIED -> "Outcome: complete, verified by Chunks"
                        TransferOutcome.Aggregate.COMPLETE_WITH_YOUR_CONFIRMATION ->
                            "Outcome: complete, including your own confirmation"
                    }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    dataMilestoneLines(current, observation).forEach { Text(it) }
                    if (current.dataVerified != null) OutlinedButton(
                        onClick = { requestSave(current, current.clearVerification(clock()), "Data receipt cleared.") },
                        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear data receipt") }
                    val goal = current.ownGoal
                    when {
                        editingGoal -> {
                            OutlinedTextField(value = goalDraft, onValueChange = {
                                if (it.length <= TransferOutcome.MAX_GOAL_LENGTH && it.none { c -> c == '\u0000' || c == '\n' || c == '\r' })
                                    goalDraft = it
                            }, label = { Text("Your own goal") }, singleLine = true, enabled = !saving,
                                modifier = Modifier.fillMaxWidth().testTag("transfer-outcome-goal-input"))
                            OutlinedButton(onClick = { requestSave(current, current.withGoal(goalDraft, clock()),
                                if (goalDraft.isBlank()) "Your goal removed." else "Your goal saved.") },
                                enabled = !saving && goalDraft.trim() != goal.orEmpty(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Save your goal") }
                            OutlinedButton(onClick = { editingGoal = false }, enabled = !saving,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel goal edit") }
                        }
                        goal == null -> OutlinedButton(onClick = { goalDraft = ""; editingGoal = true }, enabled = !saving,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Add your own goal") }
                        else -> {
                            val marked = current.ownGoalMarkedAtMillis
                            Text("Your goal: $goal")
                            Text(if (marked == null) "Not marked done. Chunks cannot check this goal."
                                else "Marked done by you, ${outcomeTime(marked)}. Chunks did not verify it.")
                            OutlinedButton(onClick = {
                                requestSave(current, current.markGoalDone(marked == null, clock()),
                                    if (marked == null) "Marked done by you." else "Your mark removed.")
                            }, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(if (marked == null) "Mark your goal done" else "Undo your mark")
                            }
                            OutlinedButton(onClick = { goalDraft = goal; editingGoal = true }, enabled = !saving,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("Edit your goal") }
                        }
                    }
                    Text("Stopping tracking keeps the transfer, its files and its note.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { requestSave(current, null, "Stopped tracking this outcome.") },
                        enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text("Stop tracking outcome") }
                }
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}
