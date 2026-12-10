package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface TaskCheckpointReview {
    data class Evidence(val members: List<TransferTaskCheckpoint.Member>) : TaskCheckpointReview
    data class Goal(val markDone: Boolean) : TaskCheckpointReview
}

/** The canonical Transfers view owns both selection and exact visibility. No action here calls a client. */
@Composable
internal fun TransferTaskCheckpointControls(
    creationSelection: Set<UnifiedTransferKey>? = null,
    current: () -> Boolean,
    mayShow: (EnvironmentId) -> Boolean,
    resolve: (UnifiedTransferKey) -> UnifiedTransferObservation?,
    label: (EnvironmentId) -> String,
    onOpen: (UnifiedTransferKey) -> Unit = {},
    onConnections: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val store = remember(context) { TransferOutcomeStore(context) }
    val scope = rememberCoroutineScope()
    val latestCurrent by rememberUpdatedState(current)
    val latestResolve by rememberUpdatedState(resolve)
    val latestMayShow by rememberUpdatedState(mayShow)
    var opened by remember(creationSelection) { mutableStateOf(false) }
    var saved by remember { mutableStateOf<List<TransferTaskCheckpoint>?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var activeId by remember { mutableStateOf<UUID?>(null) }
    var removeId by remember { mutableStateOf<UUID?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun authorized(task: TransferTaskCheckpoint): Boolean = latestCurrent() &&
        task.members.all { latestMayShow(it.key.environment) }
    fun needsConnection(member: TransferTaskCheckpoint.Member, observation: TransferTaskCheckpoint.Current) =
        member.key.environment != EnvironmentSnapshots.LOCAL && observation == TransferTaskCheckpoint.Current.Unavailable
    LaunchedEffect(opened) {
        if (opened) {
            saved = withContext(Dispatchers.IO) { store.readTasks() }
            loaded = true
        }
    }
    fun save(expected: List<TransferTaskCheckpoint>, next: List<TransferTaskCheckpoint>, success: String,
             qualified: () -> Boolean, confirmed: () -> Unit = {}) {
        if (busy || !latestCurrent() || !qualified()) return
        busy = true
        scope.launch {
            try {
                val (written, observed) = withContext(Dispatchers.IO) {
                    store.saveTasks(expected, next) { latestCurrent() && qualified() } to store.readTasks()
                }
                if (!latestCurrent()) return@launch
                saved = observed
                notice = if (written) success else "The task change could not be confirmed. Review the saved task again."
                if (written) confirmed()
            } finally {
                busy = false
            }
        }
    }

    if (creationSelection != null && creationSelection.size !in 2..TransferTaskCheckpoint.MAX_MEMBERS) return
    OutlinedButton(onClick = { opened = !opened; activeId = null; removeId = null; notice = null },
        enabled = !busy, modifier = target) {
        Text(when {
            opened -> "Hide task checkpoints"
            creationSelection == null -> "Task checkpoints"
            else -> "Save a task for selected transfers"
        })
    }
    if (!opened) {
        notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        return
    }
    val tasks = saved
    if (tasks == null) {
        Text(if (loaded) "Saved task checkpoints are unavailable." else "Reading tasks…")
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (creationSelection != null) {
            if (tasks.size == TransferTaskCheckpoint.MAX_TASKS) {
                Text("Remove a saved task in View options before saving another.")
            } else {
                val rows = creationSelection.mapNotNull(resolve).sortedWith(compareBy({ it.key.environment.value }, { it.key.infoHash }))
                if (rows.size != creationSelection.size || !current()) Text("The selected transfers need a current, unlocked inventory.")
                else {
                    Text("New task checkpoint", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    rows.forEach { row -> Text("${row.displayName} · ${label(row.key.environment)}") }
                    TaskCheckpointFields("", "", busy, "Save task checkpoint") { title, step ->
                        val now = System.currentTimeMillis()
                        val checkpoint = TransferTaskCheckpoint(UUID.randomUUID(), title, step, now, now,
                            rows.map { TransferTaskCheckpoint.Member.capture(it) })
                        save(tasks, tasks + checkpoint, "Task checkpoint saved. You can continue it from View options.",
                            qualified = {
                                authorized(checkpoint) && checkpoint.members.all { member ->
                                    latestResolve(member.key)?.let { live ->
                                        TransferTaskCheckpoint.Member.capture(live).registeredAtMillis == member.registeredAtMillis
                                    } == true
                                }
                            }) { opened = false }
                    }
                }
            }
        } else {
            val visible = tasks.filter(::authorized)
            val hidden = tasks.size != visible.size
            if (hidden) Text("Some task checkpoints need an available, unlocked client.")
            if (hidden && onConnections != null) OutlinedButton(onClick = {
                if (!busy && latestCurrent() && tasks.any { !authorized(it) }) onConnections()
            }, enabled = !busy, modifier = target) { Text("Open Connections to recover a task") }
            if (tasks.isEmpty()) Text("Select two or more transfers to save a task checkpoint.")
            for (task in visible) key(task.id) {
                val continues = activeId == task.id
                OutlinedButton(onClick = { activeId = if (continues) null else task.id; removeId = null },
                    enabled = !busy, modifier = target) {
                    Text(if (continues) "Hide ${task.title}" else "Continue ${task.title}")
                }
                if (continues) {
                    Text("Last saved ${DateFormat.getDateTimeInstance().format(Date(task.savedAtMillis))}")
                    Text("Next step: ${task.nextStep}")
                    val dateFormat = remember { DateFormat.getDateTimeInstance() }
                    var review by remember(task) { mutableStateOf<TaskCheckpointReview?>(null) }
                    val markedAt = task.goalMarkedAtMillis
                    Text(when {
                        task.allDataVerified && markedAt != null -> "Task complete with your confirmation."
                        task.allDataVerified -> "All linked data checks recorded. Your goal needs confirmation."
                        markedAt != null -> "Your goal is marked done. Some data checks are still needed."
                        else -> "Task in progress."
                    }, style = MaterialTheme.typography.titleSmall)
                    if (markedAt != null) Text("Goal marked done by you on ${dateFormat.format(Date(markedAt))}.")
                    val members = task.members.associateWith { it.reconcile(resolve(it.key)) }
                    for ((member, observation) in members) {
                        val client = label(member.key.environment)
                        val title = if (observation is TransferTaskCheckpoint.Current.Observed) observation.row.displayName else client
                        Text("$title · ${when (observation) {
                            TransferTaskCheckpoint.Current.Unavailable -> "Current transfer unavailable"
                            TransferTaskCheckpoint.Current.RegistrationUnknown -> "The registration date could not be confirmed"
                            TransferTaskCheckpoint.Current.RegistrationChanged -> "A different registration is on this client"
                            is TransferTaskCheckpoint.Current.Observed -> "Saved ${taskProgress(member.progressAtSave)} · Now ${taskProgress(observation.progress)}"
                        }}")
                        member.dataReceipt?.let { evidence ->
                            Text("Data check saved on ${dateFormat.format(Date(evidence.observedAtMillis))} · ${evidence.source.label}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (observation is TransferTaskCheckpoint.Current.Observed) OutlinedButton(onClick = {
                            if (authorized(task) && member.reconcile(latestResolve(member.key)) is TransferTaskCheckpoint.Current.Observed)
                                onOpen(member.key)
                        }, enabled = !busy, modifier = target) { Text("Open ${observation.row.displayName} on $client") }
                    }
                    when (val step = review) {
                        is TaskCheckpointReview.Evidence -> {
                            val ready = step.members.all { it.mayVerifyData(resolve(it.key)) }
                            Text(if (ready) "Save data checks for the ${step.members.size} exact transfers reviewed here?"
                                else "A reviewed transfer changed. Read the current task before saving these checks.")
                            if (ready) step.members.forEach { member ->
                                val observed = members[member] as? TransferTaskCheckpoint.Current.Observed
                                if (observed != null) Text("${observed.row.displayName} · ${label(member.key.environment)}",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            LocalTransferConfirmationActions("Save reviewed data checks", "Cancel", enabled = !busy && ready,
                                onConfirm = {
                                    val time = maxOf(task.savedAtMillis, System.currentTimeMillis())
                                    val next = task.copy(savedAtMillis = time, members = task.members.map { member ->
                                        if (member in step.members) member.recordData(latestResolve(member.key), time) else member
                                    })
                                    val updated = next.members.count { it.dataReceipt != null } - task.members.count { it.dataReceipt != null }
                                    if (updated == step.members.size) {
                                        save(tasks, tasks.map { if (it.id == task.id) next else it }, "Reviewed data checks saved.",
                                            qualified = { authorized(task) && step.members.all { it.mayVerifyData(latestResolve(it.key)) } }) {
                                            review = null
                                        }
                                    }
                                }, onCancel = { review = null })
                        }
                        is TaskCheckpointReview.Goal -> {
                            Text(if (step.markDone) "Confirm that you reached your goal for ${task.title}."
                                else "Remove your goal confirmation for ${task.title}?")
                            LocalTransferConfirmationActions(if (step.markDone) "Mark goal done" else "Remove goal confirmation",
                                "Cancel", enabled = !busy, onConfirm = {
                                    val time = maxOf(task.savedAtMillis, System.currentTimeMillis())
                                    val next = task.copy(savedAtMillis = time, goalMarkedAtMillis = time.takeIf { step.markDone })
                                    val result = if (step.markDone) "Goal marked done by you." else "Goal confirmation removed."
                                    save(tasks, tasks.map { if (it.id == task.id) next else it }, result,
                                        qualified = { authorized(task) }) { review = null }
                                }, onCancel = { review = null })
                        }
                        null -> {
                            val eligible = task.members.filter { it.dataReceipt == null && it.mayVerifyData(resolve(it.key)) }
                            if (eligible.isNotEmpty()) OutlinedButton(onClick = { review = TaskCheckpointReview.Evidence(eligible) },
                                enabled = !busy, modifier = target) { Text("Review current data checks") }
                            OutlinedButton(onClick = { review = TaskCheckpointReview.Goal(markedAt == null) },
                                enabled = !busy, modifier = target) {
                                Text(if (markedAt == null) "Review marking your goal done" else "Review removing goal confirmation")
                            }
                        }
                    }
                    if (markedAt != null || task.members.any { it.dataReceipt != null }) {
                        TaskCheckpointEvidenceCopy(task, store, DetailCopyOwner(task.id) {
                            activeId == task.id && !busy && authorized(task)
                        })
                    }
                    if (onConnections != null && members.any { (member, live) -> needsConnection(member, live) }) OutlinedButton(onClick = {
                        if (!busy && authorized(task) && task.members.any { member ->
                                needsConnection(member, member.reconcile(latestResolve(member.key)))
                            }) onConnections()
                    }, enabled = !busy, modifier = target) { Text("Check task clients in Connections") }
                    key(task.savedAtMillis) {
                        TaskCheckpointFields(task.title, task.nextStep, busy, "Save updated checkpoint") { title, step ->
                            val refreshed = members.map { (member, observation) ->
                                if (observation is TransferTaskCheckpoint.Current.Observed)
                                    member.copy(progressAtSave = observation.progress) else member
                            }
                            val next = task.copy(title = title, nextStep = step, members = refreshed,
                                goalMarkedAtMillis = task.goalMarkedAtMillis.takeIf { title == task.title },
                                savedAtMillis = maxOf(task.savedAtMillis, System.currentTimeMillis()))
                            save(tasks, tasks.map { if (it.id == task.id) next else it }, "Task checkpoint updated.",
                                qualified = { authorized(task) && task.members.all { member ->
                                    // Keep the reviewed progress and recheck the same registration before writing.
                                    val reviewed = members.getValue(member)
                                    val live = member.reconcile(latestResolve(member.key))
                                    if (reviewed is TransferTaskCheckpoint.Current.Observed) {
                                        live is TransferTaskCheckpoint.Current.Observed
                                    } else live == reviewed
                                } })
                        }
                    }
                    if (removeId == task.id) {
                        Text("Remove this task and its notes? The linked transfers and their files stay where they are.")
                        LocalTransferConfirmationActions("Remove task", "Cancel", enabled = !busy, onConfirm = {
                            save(tasks, tasks.filterNot { it.id == task.id }, "Task checkpoint removed.",
                                qualified = { authorized(task) }) { activeId = null; removeId = null }
                        }, onCancel = { removeId = null })
                    } else OutlinedButton(onClick = { removeId = task.id }, enabled = !busy, modifier = target) {
                        Text("Review removing task")
                    }
                }
            }
        }
    }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@Composable
private fun TaskCheckpointFields(savedTitle: String, savedStep: String, busy: Boolean, action: String,
                                 onSave: (String, String) -> Unit) {
    var title by remember(savedTitle) { mutableStateOf(savedTitle) }
    var step by remember(savedStep) { mutableStateOf(savedStep) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedTextField(title, { title = it }, enabled = !busy, label = { Text("Task name") },
        singleLine = true, modifier = target)
    OutlinedTextField(step, { step = it }, enabled = !busy, label = { Text("Next step") },
        singleLine = true, modifier = target)
    OutlinedButton(onClick = { onSave(title.trim(), step.trim()) }, enabled = !busy &&
        TransferOutcome.validGoal(title.trim()) && TransferOutcome.validGoal(step.trim()), modifier = target) { Text(action) }
}

private fun taskProgress(progressPpm: Int?): String = progressPpm?.let {
    String.format(Locale.getDefault(), "%.1f%%", it / 10_000.0)
} ?: "progress unavailable"
