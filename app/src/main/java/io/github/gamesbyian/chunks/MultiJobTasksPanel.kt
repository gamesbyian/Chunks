package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

@Composable
internal fun MultiJobTasksPanel(
    selected: Set<UnifiedTransferKey>, visible: List<UnifiedTransferObservation>,
    sources: Map<EnvironmentId, EnvironmentTransferSnapshot>, scopes: Map<EnvironmentId, String>,
    labels: Map<EnvironmentId, String>, current: () -> Boolean, open: (UnifiedTransferKey) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "Close tasks" else "Saved tasks and next steps")
    }
    if (!expanded) return
    val context = LocalContext.current
    val store = remember { MultiJobStore(context.noBackupFilesDir) }
    val owners = remember(scopes) { scopes.mapValues { TaskJob.ownerOf(it.value) } }
    val scope = rememberCoroutineScope()
    var records by remember { mutableStateOf<List<MultiJobTask>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        val read = withContext(Dispatchers.IO) { taskResult { store.read() } }
        records = read.getOrNull()
        failed = read.isFailure
    }
    if (failed) {
        Text("Couldn’t verify saved tasks. Reload before editing.")
        OutlinedButton(onClick = { failed = false; records = null; reload++ }) { Text("Reload tasks") }
        return
    }
    val before = records ?: return
    fun save(after: List<MultiJobTask>) {
        if (busy || !current()) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { taskResult { store.save(before, after) } }
            if (result.isSuccess) records = after else failed = true
            busy = false
        }
    }
    Text("Keep a private goal on this device. Select up to 500 jobs below. Opening a job takes you to Details for review.")
    Text("Saving or linking jobs records when each client listed them and any verified data reported. A listing alone cannot confirm downloaded files.")
    val jobs = remember(selected, visible, sources, owners) {
        if (selected.isEmpty()) emptyList() else {
            val observed = observeTaskJobs(sources, selected)
            visible.mapNotNull { item ->
                val k = item.privateRecordKey?.takeIf { it in selected } ?: return@mapNotNull null
                val owner = owners[k.environment] ?: return@mapNotNull null
                val observation = observed[k] ?: return@mapNotNull null
                TaskJob(k, owner).refresh(observation)
            }
        }
    }
    if (selected.isNotEmpty()) key(selected, before.size) {
        if (jobs.size != selected.size || jobs.size > 500) Text("Select only visible jobs with current, complete inventories.")
        else if (before.size >= 100) Text("Task limit reached. Remove a saved task to make room.")
        else {
            var title by remember { mutableStateOf("") }
            var next by remember { mutableStateOf("") }
            TaskField("Goal", title) { title = it }
            TaskField("Next step", next) { next = it }
            Button(enabled = !busy && TransferOutcome.validGoal(title) && TransferOutcome.validGoal(next),
                onClick = { save(listOf(MultiJobTask(title, next, jobs)) + before) }) {
                Text("Save task with ${jobs.size} jobs")
            }
        }
    }
    val allowed = before.filter { it.visible(owners) }
    if (allowed.isEmpty()) Text("No tasks available for these unlocked accounts.")
    var archived by remember { mutableStateOf(false) }
    if (archived || allowed.any { it.archived }) {
        OutlinedButton({ archived = !archived }) {
            Text(if (archived) "Show current tasks" else "Show archived tasks (${allowed.count { it.archived }})")
        }
    }
    allowed.filter { it.archived == archived }.forEach { task ->
        key(task.id) {
            val proposed = remember(task, jobs, owners, selected.size) {
                if (jobs.isNotEmpty() && jobs.size == selected.size) task.attach(jobs, owners) else null
            }
            TaskReadout(task, proposed, sources, labels, !busy, store, { current() && !busy && records === before }, { if (current()) open(it) }) { replacement ->
                save(before.mapNotNull { if (it.id == task.id) replacement?.copy(updatedAt = System.currentTimeMillis()) else it })
            }
        }
    }
}

private fun <T> taskResult(block: () -> T): Result<T> = runCatching(block)

@Composable
private fun TaskField(label: String, text: String, change: (String) -> Unit) {
    OutlinedTextField(text, { if (it.length <= TransferOutcome.MAX_GOAL_LENGTH) change(it) },
        singleLine = true, label = { Text(label) })
}

@Composable
private fun TaskReadout(
    task: MultiJobTask, proposed: MultiJobTask?, sources: Map<EnvironmentId, EnvironmentTransferSnapshot>,
    labels: Map<EnvironmentId, String>, enabled: Boolean, store: MultiJobStore, current: () -> Boolean,
    open: (UnifiedTransferKey) -> Unit,
    replace: (MultiJobTask?) -> Unit
) {
    var details by remember { mutableStateOf(false) }
    var remove by remember(task) { mutableStateOf(false) }
    OutlinedButton(onClick = { details = !details }) { Text(task.title) }
    Text("${task.jobs.count { it.verifiedAt != null }}/${task.jobs.size} jobs with data receipts • " +
        if (task.marked) "Marked done by you" else task.next)
    if (task.paused) Text("Task tracking paused")
    if (!details) return
    key(task) { TaskReceiptReview(task, store, current) }
    task.createdAt?.let { Text("Created · ${Date(it)}") }
    task.updatedAt?.let { Text("Last saved · ${Date(it)}") }
    OutlinedButton(enabled = enabled, onClick = { replace(task.copy(archived = !task.archived)) }) {
        Text(if (task.archived) "Restore task" else "Archive task without changing jobs")
    }
    if (remove) {
        Text("Forget this task and its receipts? Jobs and files stay where they are.")
        OutlinedButton(enabled = enabled, onClick = { replace(null) }) { Text("Forget task only") }
        TextButton(onClick = { remove = false }) { Text("Cancel") }
    } else TextButton(onClick = { remove = true }) { Text("Forget task…") }
    if (task.archived) return
    OutlinedButton({ replace(task.copy(paused = !task.paused)) }, enabled = enabled) {
        Text(if (task.paused) "Resume task tracking" else "Pause task tracking")
    }
    if (task.paused) {
        Text("Progress comparisons and edits are paused. Resuming keeps your saved position. Transfers continue independently.")
        return
    }
    val actions = rememberTaskActions(task)
    val observed = remember(sources, task.jobs, proposed?.jobs) {
        val keys = (proposed?.jobs ?: task.jobs).mapTo(HashSet()) { it.key }
        observeTaskJobs(sources, keys)
    }
    if (proposed != null) {
        val additions = proposed.jobs.drop(task.jobs.size)
        var linking by remember(task, additions.map { it.key }) { mutableStateOf(false) }
        OutlinedButton({ linking = !linking }, enabled = enabled) {
            Text(if (linking) "Cancel linking" else "Review ${additions.size} new jobs for this task")
        }
        if (linking) {
            Text("Only these jobs will be linked. Existing receipts and steps stay with their original jobs. No files or transfers will move.")
            additions.forEach { job ->
                Text("${labels[job.key.environment].orEmpty()} · ${observed[job.key]?.row?.displayName} · ${job.key.storedIdentity()}")
            }
            OutlinedButton({ replace(proposed) }, enabled = enabled) { Text("Link these jobs and reopen goal") }
        }
    }
    var title by remember(task.title) { mutableStateOf(task.title) }
    TaskField("Goal", title) { title = it }
    OutlinedButton(enabled = enabled && TransferOutcome.validGoal(title) && title != task.title,
        onClick = { replace(task.copy(title = title, marked = false)) }) { Text("Rename goal and reopen") }
    task.checkpoint?.let { point ->
        val job = task.jobs[point.job]
        val now = task.observe(point.job, observed[job.key])
        Text("Saved at job ${point.job + 1} · ${labels[job.key.environment].orEmpty()} · ${Date(point.observedAt)}")
        Text("Then · ${point.summary()}")
        Text(point.change(now))
        Text("Next step · ${task.next}")
        if (now != null && now.observedAt >= point.observedAt) {
            OutlinedButton(enabled = enabled, onClick = { open(job.key) }) { Text("Review saved job in Details") }
        }
        TextButton(enabled = enabled, onClick = { replace(task.copy(checkpoint = null)) }) {
            Text("Clear saved position")
        }
    }
    var next by remember(task.next) { mutableStateOf(task.next) }
    TaskField("Next step", next) { next = it }
    OutlinedButton(enabled = enabled && TransferOutcome.validGoal(next) && next != task.next,
        onClick = { replace(task.copy(next = next, marked = false)) }) { Text("Update next step and reopen") }
    Text("Manual milestones · ${task.milestones.count { it.done }} of ${task.milestones.size} marked by you")
    if (!task.ready) Text("Record required receipts and finish required manual steps before marking the goal done.")
    Text("Changing a requirement reopens the goal. A saved receipt counts even if the job later changes.")
    if (task.jobs.size > 1) SharedRequirements(task, enabled, replace)
    val remaining = remember(task) { task.remainingIndices() }
    var outstanding by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf((task.decisionIndex ?: task.checkpoint?.job ?: 0) / 10) }
    val indices = if (outstanding) remaining else remember(task.jobs.size) { task.jobs.indices.toList() }
    val last = (indices.size - 1).coerceAtLeast(0) / 10
    val shown = page.coerceAtMost(last)
    val pageIndices = indices.subList(shown * 10, minOf((shown + 1) * 10, indices.size))
    task.decision?.let { point ->
        val step = requireNotNull(task.decisionStep)
        val index = requireNotNull(task.decisionIndex)
        Text("Saved decision · job ${index + 1} · ${step.title}")
        Text(point.prompt)
        Text("Saved ${Date(point.at)} · ${point.status.label}. Now · ${step.progress.label}. No action queued.")
        ResponsiveActionGroup(maxColumns = 2) { place ->
            TextButton({ outstanding = false; page = index / 10 }, modifier = place) { Text("Show job ${index + 1} and its milestones") }
            TextButton({ replace(task.copy(decision = null)) }, enabled = enabled, modifier = place) { Text("Clear saved decision only") }
        }
    }
    FilterChip(outstanding, { outstanding = !outstanding; page = 0 },
        { Text("Only jobs with unfinished requirements (${remaining.size})") })
    if (indices.isEmpty()) Text("All requirements met. Marking the goal done is still your choice.")
    if (last > 0) {
        Text("Page ${shown + 1} of ${last + 1} · ${indices.size} jobs")
        Row {
            TextButton({ page = shown - 1 }, enabled = shown > 0) { Text("Previous jobs") }
            TextButton({ page = shown + 1 }, enabled = shown < last) { Text("Next jobs") }
        }
    }
    task.checkpoint?.let { point ->
        if (point.job !in pageIndices) {
            TextButton({ outstanding = false; page = point.job / 10 }) { Text("Return to saved position") }
        }
    }
    for (index in pageIndices) {
        val job = task.jobs[index]
        val row = observed[job.key]?.row
        Text("${index + 1}. ${labels[job.key.environment].orEmpty()} • " +
            (row?.displayName ?: "Unavailable here. Reconnect or show all environments."))
        key(job.key) {
            if (!outstanding && task.jobs.size > 1) {
                TaskPosition(index, task.jobs.size, enabled) { position ->
                    replace(task.position(job, position))
                    page = position / 10
                }
            }
            JobMilestones(task, job, index, enabled, replace)
            if (task.jobs.size > 1) {
                var unlinking by remember(task) { mutableStateOf(false) }
                TextButton({ unlinking = !unlinking }, enabled = enabled) {
                    Text(if (unlinking) "Cancel unlink" else "Unlink job ${index + 1}…")
                }
                if (unlinking) {
                    Text("${labels[job.key.environment].orEmpty()} · ${job.key.storedIdentity()}")
                    Text("Forget job ${index + 1} and its saved receipts, milestones, decision, history and position in this task? " +
                        "The transfer, files, task text and other jobs stay unchanged. The goal will reopen. This account must still be unlocked to see the task.")
                    OutlinedButton({ replace(task.unlink(job)) }, enabled = enabled) { Text("Unlink only from this task") }
                }
            }
        }
        FilterChip(job.requireListing, { replace(task.listingRequirement(job, !job.requireListing)) },
            { Text("Require a saved listing for job ${index + 1}") }, enabled = enabled)
        job.listedAt?.let { Text("Client listed this job on ${Date(it)}. Its files and current presence are separate checks.") }
            ?: Text("No listing receipt recorded.")
        FilterChip(job.requireData, { replace(task.dataRequirement(job, !job.requireData)) },
            { Text("Require a saved data receipt for job ${index + 1}") }, enabled = enabled)
        job.verifiedAt?.let { Text("Engine reported data verified on ${Date(it)}") }
            ?: Text("No data receipt recorded.")
        key(job.key, "results") { JobResults(task, job, index, enabled, replace) }
        if (row != null) {
            Text(when {
                row.hasError -> "Job reports an error"
                row.metadataPending == true -> "Waiting for metadata"
                row.checkingExistingData == true -> "Checking data"
                else -> row.progressPpm?.let { "Current progress ${it / 10000}%" } ?: "Progress unknown"
            })
            val here = task.observe(index, observed[job.key])
            ResponsiveActionGroup(maxColumns = 2) { place ->
                if (here != null) OutlinedButton(enabled = enabled && (here != task.checkpoint || next != task.next) &&
                    here.observedAt >= (task.checkpoint?.takeIf { it.job == index }?.observedAt ?: 0L) && TransferOutcome.validGoal(next),
                    onClick = { replace(task.copy(next = next, checkpoint = here, marked = false)) }, modifier = place) {
                    Text("Save next step here and reopen task")
                }
                OutlinedButton(enabled = enabled, onClick = { open(job.key) }, modifier = place) { Text("Continue in Details") }
            }
        }
    }
    val updated = remember(task.jobs, observed, actions) {
        task.jobs.map { it.refresh(observed[it.key]).record(actions[it.key].orEmpty()) }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = enabled && updated != task.jobs, onClick = { replace(task.copy(jobs = updated)) }, modifier = place) {
            Text("Record new receipts across all pages")
        }
        OutlinedButton(enabled = enabled && task.ready, onClick = { replace(task.copy(marked = !task.marked)) }, modifier = place) {
            Text(if (task.marked) "Reopen task" else "Mark goal done myself")
        }
    }

}

/** What Chunks on this device recorded for these exact jobs, reread whenever a command settles. */
@Composable
private fun rememberTaskActions(task: MultiJobTask): Map<UnifiedTransferKey, List<TransferAction>> {
    val context = LocalContext.current
    val store = remember(context) { TransferActionStore.shared(context) }
    val revision by TransferActionStore.revision.collectAsState()
    val keys = remember(task) { task.jobs.map { it.key } }
    var actions by remember(keys) { mutableStateOf<Map<UnifiedTransferKey, List<TransferAction>>>(emptyMap()) }
    LaunchedEffect(keys, revision) { actions = withContext(Dispatchers.IO) { store.of(keys) } }
    return actions
}

@Composable
private fun JobResults(task: MultiJobTask, job: TaskJob, index: Int, enabled: Boolean, replace: (MultiJobTask?) -> Unit) {
    job.results.toSortedMap().forEach { (evidence, result) ->
        Text((if (result.required) "Required · " else "") + evidence.label + " · " +
            (result.at?.let { "confirmed ${Date(it)}" } ?: "not confirmed yet"))
    }
    var choosing by remember { mutableStateOf(false) }
    TextButton({ choosing = !choosing }, enabled = enabled) {
        Text(if (choosing) "Close required results" else "Choose required results for job ${index + 1}…")
    }
    if (!choosing) return
    Text("Chunks confirms these itself, from commands sent on this device while its command history is on. Requests and " +
        "unconfirmed results never count.")
    TaskEvidence.entries.filter { it.offeredFor(job.key) }.forEach { evidence ->
        val required = job.results[evidence]?.required == true
        FilterChip(required, { replace(task.resultRequirement(job, evidence, !required)) }, { Text(evidence.label) }, enabled = enabled)
    }
}

/** The same required step for every job, with how many of them already have it. */
@Composable
private fun SharedRequirements(task: MultiJobTask, enabled: Boolean, replace: (MultiJobTask?) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    TextButton({ choosing = !choosing }, enabled = enabled) {
        Text(if (choosing) "Close steps for all jobs" else "Choose steps for all ${task.jobs.size} jobs…")
    }
    if (!choosing) return
    Text("Every job must have the result before the goal can be marked done. Chunks starts nothing by itself.")
    val total = task.jobs.size
    val listed = task.jobs.all { it.requireListing }
    FilterChip(listed, { replace(task.listingForAll(!listed)) }, enabled = enabled,
        label = { Text("Listed by its client · ${task.jobs.count { it.listedAt != null }} of $total") })
    val data = task.jobs.all { it.requireData }
    FilterChip(data, { replace(task.dataForAll(!data)) }, enabled = enabled,
        label = { Text("Data verified · ${task.jobs.count { it.verifiedAt != null }} of $total") })
    TaskEvidence.entries.forEach { evidence ->
        val offered = task.jobs.filter { evidence.offeredFor(it.key) }
        if (offered.isEmpty()) return@forEach
        val required = offered.all { it.results[evidence]?.required == true }
        FilterChip(required, { replace(task.resultForAll(evidence, !required)) }, enabled = enabled, label = {
            Text(evidence.label + " · ${offered.count { it.results[evidence]?.at != null }} of ${offered.size}" +
                if (offered.size < total) " on this device" else "")
        })
    }
}

@Composable
private fun JobMilestones(task: MultiJobTask, job: TaskJob, index: Int, enabled: Boolean,
                          replace: (MultiJobTask?) -> Unit) {
    task.milestones.filter { it.job == job.key }.forEach { step ->
        key(step.id) {
            Text((if (step.required) "Required" else "Optional") + " · " + step.title)
            Text(step.progress.label + if (step.changes.isEmpty() || step.done) "" else " · recorded by you")
            var choosing by remember(step) { mutableStateOf(false) }
            TextButton({ choosing = !choosing }, enabled = enabled) {
                Text(if (choosing) "Cancel status change" else "Update milestone status…")
            }
            if (choosing) {
                Text("Only marking a required step done counts toward this goal. Not applicable is for optional steps.")
                for (state in ManualProgress.entries) {
                    if (state == ManualProgress.DONE || state == step.progress || (step.required && state == ManualProgress.NA)) continue
                    OutlinedButton({ replace(task.record(step, state, System.currentTimeMillis())) }, enabled = enabled) {
                        Text(state.label)
                    }
                }
            }
            TextButton({ replace(task.toggle(step, System.currentTimeMillis())) }, enabled = enabled) {
                Text(if (step.done) "Reopen milestone" else "Mark milestone done myself")
            }
            DecisionEditor(task, step, enabled, replace)
            key(task.decision?.step == step.id) { MilestoneEditor(task, step, enabled, replace) }
            var history by remember { mutableStateOf(false) }
            TextButton({ history = !history }) { Text(if (history) "Hide history" else "Milestone history") }
            if (history) {
                Text("Created · ${Date(step.created)}. Up to 16 recent changes.")
                step.changes.asReversed().forEach { (state, at) ->
                    Text((if (state == ManualProgress.OPEN) "Reopened by you" else state.label) + " · " + Date(at))
                }
            }
        }
    }
    if (task.milestones.size >= 32) return
    var adding by remember { mutableStateOf(false) }
    TextButton({ adding = !adding }) { Text(if (adding) "Cancel new milestone" else "Add milestone for job ${index + 1}") }
    if (adding) {
        var title by remember { mutableStateOf("") }
        var required by remember { mutableStateOf(true) }
        TaskField("What will you confirm?", title) { title = it }
        FilterChip(required, { required = !required }, { Text("Required for this goal") })
        Text("Only you can confirm this step. Chunks won’t claim another app completed it.")
        OutlinedButton({
            replace(task.add(ManualMilestone(job.key, title, required)))
            adding = false
        }, enabled = enabled && TransferOutcome.validGoal(title)) {
            Text(if (required) "Add required step and reopen goal" else "Add optional step")
        }
    }
}

@Composable
private fun TaskReceiptReview(task: MultiJobTask, store: MultiJobStore, current: () -> Boolean) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = !open }) {
        Text(if (open) "Close receipt review" else "Review redacted task receipts")
    }
    if (!open) return
    var token by remember { mutableStateOf<Any?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(task) {
        token = withContext(Dispatchers.IO) { taskResult { store.review(task) }.getOrNull() }
        failed = token == null
    }
    val checked = token
    if (failed || (checked != null && !store.current(checked))) {
        Text("Saved tasks changed or could not be checked. Reopen tasks.")
    } else if (checked != null) {
        val text = remember(task) { task.receiptSummary() }
        val clipboard = rememberInformationClipboard(checked, sensitive = true) {
            open && current() && store.current(checked)
        }
        Text("Includes job order, source types, times and manual counts. Leaves out names, accounts, identifiers and private text.")
        SelectableInformation(clipboard) { Text(text) }
        OutlinedButton({ clipboard.copy(text) }) { Text("Copy reviewed task receipts") }
    }
}

@Composable
private fun TaskPosition(index: Int, count: Int, enabled: Boolean, move: (Int) -> Unit) {
    var editing by remember(index, count) { mutableStateOf(false) }
    TextButton({ editing = !editing }, enabled = enabled) {
        Text(if (editing) "Cancel position change" else "Change position in task…")
    }
    if (!editing) return
    var text by remember { mutableStateOf((index + 1).toString()) }
    OutlinedTextField(text, { if (it.length <= 3 && it.all(Char::isDigit)) text = it },
        label = { Text("Position in task (1–$count)") }, singleLine = true, enabled = enabled)
    Text("Only the task order changes. Saved steps and receipts follow this job. Transfer queues stay unchanged.")
    val position = text.toIntOrNull() ?: 0
    OutlinedButton({ editing = false; move(position - 1) },
        enabled = enabled && position in 1..count && position != index + 1) {
        Text("Move within task")
    }
}

@Composable
private fun MilestoneEditor(task: MultiJobTask, step: ManualMilestone, enabled: Boolean,
                            replace: (MultiJobTask?) -> Unit) {
    var editing by remember(step) { mutableStateOf(false) }
    TextButton({ editing = !editing }) { Text(if (editing) "Cancel milestone edit" else "Edit milestone…") }
    if (!editing) return
    var title by remember(step) { mutableStateOf(step.title) }
    var required by remember(step) { mutableStateOf(step.required) }
    if (task.decision?.step == step.id) Text("Clear the saved decision before renaming this milestone.")
    else if (step.changes.isEmpty()) TaskField("Milestone", title) { title = it }
    else Text("The name stays with its history. For a different step, add a new milestone.")
    if (step.progress == ManualProgress.NA) Text("Choose a different status before making this step required.")
    else FilterChip(required, { required = !required }, { Text("Required for this goal") })
    OutlinedButton({ replace(task.revise(step, title, required)) }, enabled = enabled &&
        TransferOutcome.validGoal(title) && (title != step.title || required != step.required)) {
        Text("Save milestone and reopen goal")
    }
    var forgetting by remember(step) { mutableStateOf(false) }
    TextButton({ forgetting = !forgetting }) { Text(if (forgetting) "Keep milestone" else "Forget milestone…") }
    if (forgetting) {
        Text("Forget “${step.title}” and any saved decision and history permanently? The goal will reopen. Jobs, data receipts and files stay unchanged.")
        OutlinedButton({ replace(task.forget(step)) }, enabled = enabled) { Text("Forget this milestone and its history") }
    }
}

@Composable
private fun DecisionEditor(task: MultiJobTask, step: ManualMilestone, enabled: Boolean,
                           replace: (MultiJobTask?) -> Unit) {
    val previous = task.decision
    val here = previous?.step == step.id
    var editing by remember(previous, step) { mutableStateOf(false) }
    TextButton({ editing = !editing }, enabled = enabled) {
        Text(when {
            editing -> "Cancel decision draft"
            here -> "Edit saved decision…"
            else -> "Save a decision for later…"
        })
    }
    if (!editing) return
    var prompt by remember(previous, step) { mutableStateOf(if (here) previous?.prompt.orEmpty() else "") }
    Text("Private reminder only. Leave out credentials. Saving this will not run an action or change milestone status.")
    if (previous != null && !here) Text("This replaces the decision for “${task.decisionStep?.title}” in this task.")
    TaskField("What do you need to decide?", prompt) { prompt = it }
    OutlinedButton({ replace(task.bookmark(step, prompt, System.currentTimeMillis())) },
        enabled = enabled && TransferOutcome.validGoal(prompt) && (!here || prompt != previous?.prompt)) {
        Text(if (previous == null) "Save decision" else "Replace saved decision")
    }
}
