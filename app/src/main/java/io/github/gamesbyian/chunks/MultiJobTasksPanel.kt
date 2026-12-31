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
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun MultiJobTasksPanel(
    selected: Set<UnifiedTransferKey>, visible: List<UnifiedTransferObservation>,
    sources: Map<EnvironmentId, EnvironmentTransferSnapshot>, scopes: Map<EnvironmentId, String>,
    labels: Map<EnvironmentId, String>, current: () -> Boolean, open: (UnifiedTransferKey) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) tr("multi_job_tasks_panel.close_tasks", "Close tasks") else tr("multi_job_tasks_panel.saved_tasks_and_next_steps", "Saved tasks and next steps"))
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
        Text(tr("multi_job_tasks_panel.couldnt_verify_saved_tasks_reload_before_editing",
            "Couldn’t verify saved tasks. Reload before editing."))
        OutlinedButton(onClick = { failed = false; records = null; reload++ }) { Text(tr("multi_job_tasks_panel.reload_tasks",
            "Reload tasks")) }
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
    Text(tr("multi_job_tasks_panel.keep_a_private_goal_on_this_device",
        "Keep a private goal on this device. Select up to 500 jobs below. Opening a job takes you to Details for review."))
    Text(tr("multi_job_tasks_panel.saving_or_linking_jobs_records_when_each",
        "Saving or linking jobs records when each client listed them and any verified data reported. A listing alone cannot confirm " +
        "downloaded files."))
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
        if (jobs.size != selected.size || jobs.size > 500) Text(tr("multi_job_tasks_panel.select_only_visible_jobs_with_current_complete",
            "Select only visible jobs with current, complete inventories."))
        else if (before.size >= 100) Text(tr("multi_job_tasks_panel.task_limit_reached_remove_a_saved_task",
            "Task limit reached. Remove a saved task to make room."))
        else {
            var title by remember { mutableStateOf("") }
            var next by remember { mutableStateOf("") }
            TaskField(tr("multi_job_tasks_panel.goal", "Goal"), title) { title = it }
            TaskField(tr("multi_job_tasks_panel.next_step", "Next step"), next) { next = it }
            Button(enabled = !busy && TransferOutcome.validGoal(title) && TransferOutcome.validGoal(next),
                onClick = { save(listOf(MultiJobTask(title, next, jobs)) + before) }) {
                Text(tr("multi_job_tasks_panel.save_task_with_jobs", "Save task with {jobsCount} jobs", jobs.size))
            }
        }
    }
    val allowed = before.filter { it.visible(owners) }
    if (allowed.isEmpty()) Text(tr("multi_job_tasks_panel.no_tasks_available_for_these_unlocked_accounts",
        "No tasks available for these unlocked accounts."))
    var archived by remember { mutableStateOf(false) }
    if (archived || allowed.any { it.archived }) {
        OutlinedButton({ archived = !archived }) {
            Text(if (archived) tr("multi_job_tasks_panel.show_current_tasks", "Show current tasks") else tr("multi_job_tasks_panel.show_archived_tasks",
                "Show archived tasks ({allowedCount})",
                allowed.count { it.archived }))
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
    Text(tr("multi_job_tasks_panel.jobs_with_data_receipts",
        "{jobsCount}/{jobsCount2} jobs with data receipts • {detail}",
        task.jobs.count { it.verifiedAt != null }, task.jobs.size, if (task.marked) tr("common.marked_done_by_you", "Marked done by you") else task.next))
    if (task.paused) Text(tr("multi_job_tasks_panel.task_tracking_paused", "Task tracking paused"))
    if (!details) return
    key(task) { TaskReceiptReview(task, store, current) }
    task.createdAt?.let { Text(tr("multi_job_tasks_panel.created", "Created · {date}", Date(it))) }
    task.updatedAt?.let { Text(tr("multi_job_tasks_panel.last_saved", "Last saved · {date}", Date(it))) }
    OutlinedButton(enabled = enabled, onClick = { replace(task.copy(archived = !task.archived)) }) {
        Text(if (task.archived) tr("multi_job_tasks_panel.restore_task", "Restore task") else tr("multi_job_tasks_panel.archive_task_without_changing_jobs",
            "Archive task without changing jobs"))
    }
    if (remove) {
        Text(tr("multi_job_tasks_panel.forget_this_task_and_its_receipts_jobs",
            "Forget this task and its receipts? Jobs and files stay where they are."))
        OutlinedButton(enabled = enabled, onClick = { replace(null) }) { Text(tr("multi_job_tasks_panel.forget_task_only",
            "Forget task only")) }
        TextButton(onClick = { remove = false }) { Text(tr("common.cancel", "Cancel")) }
    } else TextButton(onClick = { remove = true }) { Text(tr("multi_job_tasks_panel.forget_task", "Forget task…")) }
    if (task.archived) return
    OutlinedButton({ replace(task.copy(paused = !task.paused)) }, enabled = enabled) {
        Text(if (task.paused) tr("multi_job_tasks_panel.resume_task_tracking", "Resume task tracking") else tr("multi_job_tasks_panel.pause_task_tracking", "Pause task tracking"))
    }
    if (task.paused) {
        Text(tr("multi_job_tasks_panel.progress_comparisons_and_edits_are_paused_resuming",
            "Progress comparisons and edits are paused. Resuming keeps your saved position. Transfers continue independently."))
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
            Text(if (linking) tr("multi_job_tasks_panel.cancel_linking", "Cancel linking") else tr("multi_job_tasks_panel.review_new_jobs_for_this_task",
                "Review {additionsCount} new jobs for this task",
                additions.size))
        }
        if (linking) {
            Text(tr("multi_job_tasks_panel.only_these_jobs_will_be_linked_existing",
                "Only these jobs will be linked. Existing receipts and steps stay with their original jobs. No files or transfers " +
                "will move."))
            additions.forEach { job ->
                Text("${labels[job.key.environment].orEmpty()} · ${observed[job.key]?.row?.displayName} · ${job.key.storedIdentity()}")
            }
            OutlinedButton({ replace(proposed) }, enabled = enabled) { Text(tr("multi_job_tasks_panel.link_these_jobs_and_reopen_goal",
                "Link these jobs and reopen goal")) }
        }
    }
    var title by remember(task.title) { mutableStateOf(task.title) }
    TaskField(tr("multi_job_tasks_panel.goal", "Goal"), title) { title = it }
    OutlinedButton(enabled = enabled && TransferOutcome.validGoal(title) && title != task.title,
        onClick = { replace(task.copy(title = title, marked = false)) }) { Text(tr("multi_job_tasks_panel.rename_goal_and_reopen",
            "Rename goal and reopen")) }
    task.checkpoint?.let { point ->
        val job = task.jobs[point.job]
        val now = task.observe(point.job, observed[job.key])
        Text(tr("multi_job_tasks_panel.saved_at_job",
            "Saved at job {job} · {labels} · {date}",
            point.job + 1, labels[job.key.environment].orEmpty(), Date(point.observedAt)))
        Text(tr("multi_job_tasks_panel.then", "Then · {summary}", point.summary()))
        Text(point.change(now))
        Text(tr("multi_job_tasks_panel.next_step_2", "Next step · {next}", task.next))
        if (now != null && now.observedAt >= point.observedAt) {
            OutlinedButton(enabled = enabled, onClick = { open(job.key) }) { Text(tr("multi_job_tasks_panel.review_saved_job_in_details",
                "Review saved job in Details")) }
        }
        TextButton(enabled = enabled, onClick = { replace(task.copy(checkpoint = null)) }) {
            Text(tr("multi_job_tasks_panel.clear_saved_position", "Clear saved position"))
        }
    }
    var next by remember(task.next) { mutableStateOf(task.next) }
    TaskField(tr("multi_job_tasks_panel.next_step", "Next step"), next) { next = it }
    OutlinedButton(enabled = enabled && TransferOutcome.validGoal(next) && next != task.next,
        onClick = { replace(task.copy(next = next, marked = false)) }) { Text(tr("multi_job_tasks_panel.update_next_step_and_reopen",
            "Update next step and reopen")) }
    Text(tr("multi_job_tasks_panel.manual_milestones_of_marked_by_you",
        "Manual milestones · {milestonesCount} of {milestonesCount2} marked by you",
        task.milestones.count { it.done }, task.milestones.size))
    if (!task.ready) Text(tr("multi_job_tasks_panel.record_required_receipts_and_finish_required_manual",
        "Record required receipts and finish required manual steps before marking the goal done."))
    Text(tr("multi_job_tasks_panel.changing_a_requirement_reopens_the_goal_a",
        "Changing a requirement reopens the goal. A saved receipt counts even if the job later changes."))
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
        Text(tr("multi_job_tasks_panel.saved_decision_job", "Saved decision · job {index} · {stepTitle}", index + 1, step.title))
        Text(point.prompt)
        Text(tr("multi_job_tasks_panel.saved_now_no_action_queued",
            "Saved {date} · {statusLabel}. Now · {progressLabel}. No action queued.",
            Date(point.at), point.status.label, step.progress.label))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            TextButton({ outstanding = false; page = index / 10 }, modifier = place) { Text(tr("multi_job_tasks_panel.show_job_and_its_milestones",
                "Show job {index} and its milestones",
                index + 1)) }
            TextButton({ replace(task.copy(decision = null)) }, enabled = enabled, modifier = place) { Text(tr("multi_job_tasks_panel.clear_saved_decision_only",
                "Clear saved decision only")) }
        }
    }
    FilterChip(outstanding, { outstanding = !outstanding; page = 0 },
        { Text(tr("multi_job_tasks_panel.only_jobs_with_unfinished_requirements",
            "Only jobs with unfinished requirements ({remainingCount})",
            remaining.size)) })
    if (indices.isEmpty()) Text(tr("multi_job_tasks_panel.all_requirements_met_marking_the_goal_done",
        "All requirements met. Marking the goal done is still your choice."))
    if (last > 0) {
        Text(tr("multi_job_tasks_panel.page_of_jobs", "Page {shown} of {last} · {indicesCount} jobs", shown + 1, last + 1, indices.size))
        Row {
            TextButton({ page = shown - 1 }, enabled = shown > 0) { Text(tr("multi_job_tasks_panel.previous_jobs", "Previous jobs")) }
            TextButton({ page = shown + 1 }, enabled = shown < last) { Text(tr("multi_job_tasks_panel.next_jobs", "Next jobs")) }
        }
    }
    task.checkpoint?.let { point ->
        if (point.job !in pageIndices) {
            TextButton({ outstanding = false; page = point.job / 10 }) { Text(tr("multi_job_tasks_panel.return_to_saved_position",
                "Return to saved position")) }
        }
    }
    for (index in pageIndices) {
        val job = task.jobs[index]
        val row = observed[job.key]?.row
        Text("${index + 1}. ${labels[job.key.environment].orEmpty()} • " +
            (row?.displayName ?: tr("multi_job_tasks_panel.unavailable_here_reconnect_or_show_all_environments",
                "Unavailable here. Reconnect or show all environments.")))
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
                    Text(if (unlinking) tr("multi_job_tasks_panel.cancel_unlink", "Cancel unlink") else tr("multi_job_tasks_panel.unlink_job", "Unlink job {index}…", index + 1))
                }
                if (unlinking) {
                    Text("${labels[job.key.environment].orEmpty()} · ${job.key.storedIdentity()}")
                    Text(tr("multi_job_tasks_panel.forget_job_and_its_saved_receipts_milestones",
                        "Forget job {index} and its saved receipts, milestones, decision, history and position in this task? The " +
                        "transfer, files, task text and other jobs stay unchanged. The goal will reopen. This account must still be " +
                        "unlocked to see the task.",
                        index + 1))
                    OutlinedButton({ replace(task.unlink(job)) }, enabled = enabled) { Text(tr("multi_job_tasks_panel.unlink_only_from_this_task",
                        "Unlink only from this task")) }
                }
            }
        }
        FilterChip(job.requireListing, { replace(task.listingRequirement(job, !job.requireListing)) },
            { Text(tr("multi_job_tasks_panel.require_a_saved_listing_for_job", "Require a saved listing for job {index}", index + 1)) }, enabled = enabled)
        job.listedAt?.let { Text(tr("multi_job_tasks_panel.client_listed_this_job_on_its_files",
            "Client listed this job on {date}. Its files and current presence are separate checks.",
            Date(it))) }
            ?: Text(tr("multi_job_tasks_panel.no_listing_receipt_recorded", "No listing receipt recorded."))
        FilterChip(job.requireData, { replace(task.dataRequirement(job, !job.requireData)) },
            { Text(tr("multi_job_tasks_panel.require_a_saved_data_receipt_for_job",
                "Require a saved data receipt for job {index}",
                index + 1)) }, enabled = enabled)
        job.verifiedAt?.let { Text(tr("multi_job_tasks_panel.engine_reported_data_verified_on",
            "Engine reported data verified on {date}",
            Date(it))) }
            ?: Text(tr("multi_job_tasks_panel.no_data_receipt_recorded", "No data receipt recorded."))
        key(job.key, "results") { JobResults(task, job, index, enabled, replace) }
        if (row != null) {
            Text(when {
                row.hasError -> tr("multi_job_tasks_panel.job_reports_an_error", "Job reports an error")
                row.metadataPending == true -> tr("common.waiting_for_metadata", "Waiting for metadata")
                row.checkingExistingData == true -> tr("multi_job_tasks_panel.checking_data", "Checking data")
                else -> row.progressPpm?.let { tr("multi_job_tasks_panel.current_progress", "Current progress {value}%", it / 10000) } ?: tr("common.progress_unknown", "Progress unknown")
            })
            val here = task.observe(index, observed[job.key])
            ResponsiveActionGroup(maxColumns = 2) { place ->
                if (here != null) OutlinedButton(enabled = enabled && (here != task.checkpoint || next != task.next) &&
                    here.observedAt >= (task.checkpoint?.takeIf { it.job == index }?.observedAt ?: 0L) && TransferOutcome.validGoal(next),
                    onClick = { replace(task.copy(next = next, checkpoint = here, marked = false)) }, modifier = place) {
                    Text(tr("multi_job_tasks_panel.save_next_step_here_and_reopen_task", "Save next step here and reopen task"))
                }
                OutlinedButton(enabled = enabled, onClick = { open(job.key) }, modifier = place) { Text(tr("multi_job_tasks_panel.continue_in_details",
                    "Continue in Details")) }
            }
        }
    }
    val updated = remember(task.jobs, observed, actions) {
        task.jobs.map { it.refresh(observed[it.key]).record(actions[it.key].orEmpty()) }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = enabled && updated != task.jobs, onClick = { replace(task.copy(jobs = updated)) }, modifier = place) {
            Text(tr("multi_job_tasks_panel.record_new_receipts_across_all_pages", "Record new receipts across all pages"))
        }
        OutlinedButton(enabled = enabled && task.ready, onClick = { replace(task.copy(marked = !task.marked)) }, modifier = place) {
            Text(if (task.marked) tr("multi_job_tasks_panel.reopen_task", "Reopen task") else tr("multi_job_tasks_panel.mark_goal_done_myself", "Mark goal done myself"))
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
        Text((if (result.required) tr("multi_job_tasks_panel.required", "Required · ") else "") + evidence.label + " · " +
            (result.at?.let { tr("multi_job_tasks_panel.confirmed", "confirmed {date}", Date(it)) } ?: tr("multi_job_tasks_panel.not_confirmed_yet", "not confirmed yet")))
    }
    var choosing by remember { mutableStateOf(false) }
    TextButton({ choosing = !choosing }, enabled = enabled) {
        Text(if (choosing) tr("multi_job_tasks_panel.close_required_results", "Close required results") else tr("multi_job_tasks_panel.choose_required_results_for_job",
            "Choose required results for job {index}…",
            index + 1))
    }
    if (!choosing) return
    Text(tr("multi_job_tasks_panel.chunks_confirms_these_itself_from_commands_sent",
        "Chunks confirms these itself, from commands sent on this device while its command history is on. Requests and unconfirmed " +
        "results never count."))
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
        Text(if (choosing) tr("multi_job_tasks_panel.close_steps_for_all_jobs", "Close steps for all jobs") else tr("multi_job_tasks_panel.choose_steps_for_all_jobs",
            "Choose steps for all {jobsCount} jobs…",
            task.jobs.size))
    }
    if (!choosing) return
    Text(tr("multi_job_tasks_panel.every_job_must_have_the_result_before",
        "Every job must have the result before the goal can be marked done. Chunks starts nothing by itself."))
    val total = task.jobs.size
    val listed = task.jobs.all { it.requireListing }
    FilterChip(listed, { replace(task.listingForAll(!listed)) }, enabled = enabled,
        label = { Text(tr("multi_job_tasks_panel.listed_by_its_client_of",
            "Listed by its client · {jobsCount} of {total}",
            task.jobs.count { it.listedAt != null }, total)) })
    val data = task.jobs.all { it.requireData }
    FilterChip(data, { replace(task.dataForAll(!data)) }, enabled = enabled,
        label = { Text(tr("multi_job_tasks_panel.data_verified_of",
            "Data verified · {jobsCount} of {total}",
            task.jobs.count { it.verifiedAt != null }, total)) })
    TaskEvidence.entries.forEach { evidence ->
        val offered = task.jobs.filter { evidence.offeredFor(it.key) }
        if (offered.isEmpty()) return@forEach
        val required = offered.all { it.results[evidence]?.required == true }
        FilterChip(required, { replace(task.resultForAll(evidence, !required)) }, enabled = enabled, label = {
            Text(tr("multi_job_tasks_panel.of_on_this_device",
                "{evidenceLabel} · {offeredCount} of {offeredCount2}{offeredCount3, select, yes { on this device} other {}}",
                evidence.label, offered.count { it.results[evidence]?.at != null }, offered.size, offered.size < total))
        })
    }
}

@Composable
private fun JobMilestones(task: MultiJobTask, job: TaskJob, index: Int, enabled: Boolean,
                          replace: (MultiJobTask?) -> Unit) {
    task.milestones.filter { it.job == job.key }.forEach { step ->
        key(step.id) {
            Text(tr("multi_job_tasks_panel.required_2",
                "{required, select, yes {Required} other {Optional}} · {stepTitle}",
                step.required, step.title))
            Text(step.progress.label + if (step.changes.isEmpty() || step.done) "" else tr("multi_job_tasks_panel.recorded_by_you",
                " · recorded by you"))
            var choosing by remember(step) { mutableStateOf(false) }
            TextButton({ choosing = !choosing }, enabled = enabled) {
                Text(if (choosing) tr("multi_job_tasks_panel.cancel_status_change", "Cancel status change") else tr("multi_job_tasks_panel.update_milestone_status",
                    "Update milestone status…"))
            }
            if (choosing) {
                Text(tr("multi_job_tasks_panel.only_marking_a_required_step_done_counts",
                    "Only marking a required step done counts toward this goal. Not applicable is for optional steps."))
                for (state in ManualProgress.entries) {
                    if (state == ManualProgress.DONE || state == step.progress || (step.required && state == ManualProgress.NA)) continue
                    OutlinedButton({ replace(task.record(step, state, System.currentTimeMillis())) }, enabled = enabled) {
                        Text(state.label)
                    }
                }
            }
            TextButton({ replace(task.toggle(step, System.currentTimeMillis())) }, enabled = enabled) {
                Text(if (step.done) tr("multi_job_tasks_panel.reopen_milestone", "Reopen milestone") else tr("multi_job_tasks_panel.mark_milestone_done_myself",
                    "Mark milestone done myself"))
            }
            DecisionEditor(task, step, enabled, replace)
            key(task.decision?.step == step.id) { MilestoneEditor(task, step, enabled, replace) }
            var history by remember { mutableStateOf(false) }
            TextButton({ history = !history }) { Text(if (history) tr("multi_job_tasks_panel.hide_history", "Hide history") else tr("multi_job_tasks_panel.milestone_history",
                "Milestone history")) }
            if (history) {
                Text(tr("multi_job_tasks_panel.created_up_to_16_recent_changes",
                    "Created · {date}. Up to 16 recent changes.",
                    Date(step.created)))
                step.changes.asReversed().forEach { (state, at) ->
                    Text((if (state == ManualProgress.OPEN) tr("multi_job_tasks_panel.reopened_by_you", "Reopened by you") else state.label) + " · " + Date(at))
                }
            }
        }
    }
    if (task.milestones.size >= 32) return
    var adding by remember { mutableStateOf(false) }
    TextButton({ adding = !adding }) { Text(if (adding) tr("multi_job_tasks_panel.cancel_new_milestone", "Cancel new milestone") else tr("multi_job_tasks_panel.add_milestone_for_job",
        "Add milestone for job {index}",
        index + 1)) }
    if (adding) {
        var title by remember { mutableStateOf("") }
        var required by remember { mutableStateOf(true) }
        TaskField(tr("multi_job_tasks_panel.what_will_you_confirm", "What will you confirm?"), title) { title = it }
        FilterChip(required, { required = !required }, { Text(tr("multi_job_tasks_panel.required_for_this_goal", "Required for this goal")) })
        Text(tr("multi_job_tasks_panel.only_you_can_confirm_this_step_chunks",
            "Only you can confirm this step. Chunks won’t claim another app completed it."))
        OutlinedButton({
            replace(task.add(ManualMilestone(job.key, title, required)))
            adding = false
        }, enabled = enabled && TransferOutcome.validGoal(title)) {
            Text(if (required) tr("multi_job_tasks_panel.add_required_step_and_reopen_goal", "Add required step and reopen goal") else tr("multi_job_tasks_panel.add_optional_step", "Add optional step"))
        }
    }
}

@Composable
private fun TaskReceiptReview(task: MultiJobTask, store: MultiJobStore, current: () -> Boolean) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = !open }) {
        Text(if (open) tr("common.close_receipt_review", "Close receipt review") else tr("multi_job_tasks_panel.review_redacted_task_receipts",
            "Review redacted task receipts"))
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
        Text(tr("multi_job_tasks_panel.saved_tasks_changed_or_could_not_be", "Saved tasks changed or could not be checked. Reopen tasks."))
    } else if (checked != null) {
        val text = remember(task) { task.receiptSummary() }
        val clipboard = rememberInformationClipboard(checked, sensitive = true) {
            open && current() && store.current(checked)
        }
        Text(tr("multi_job_tasks_panel.includes_job_order_source_types_times_and",
            "Includes job order, source types, times and manual counts. Leaves out names, accounts, identifiers and private text."))
        SelectableInformation(clipboard) { Text(text) }
        OutlinedButton({ clipboard.copy(text) }) { Text(tr("multi_job_tasks_panel.copy_reviewed_task_receipts",
            "Copy reviewed task receipts")) }
    }
}

@Composable
private fun TaskPosition(index: Int, count: Int, enabled: Boolean, move: (Int) -> Unit) {
    var editing by remember(index, count) { mutableStateOf(false) }
    TextButton({ editing = !editing }, enabled = enabled) {
        Text(if (editing) tr("multi_job_tasks_panel.cancel_position_change", "Cancel position change") else tr("multi_job_tasks_panel.change_position_in_task", "Change position in task…"))
    }
    if (!editing) return
    var text by remember { mutableStateOf((index + 1).toString()) }
    OutlinedTextField(text, { if (it.length <= 3 && it.all(Char::isDigit)) text = it },
        label = { Text(tr("multi_job_tasks_panel.position_in_task_1", "Position in task (1–{count})", count)) }, singleLine = true, enabled = enabled)
    Text(tr("multi_job_tasks_panel.only_the_task_order_changes_saved_steps",
        "Only the task order changes. Saved steps and receipts follow this job. Transfer queues stay unchanged."))
    val position = text.toIntOrNull() ?: 0
    OutlinedButton({ editing = false; move(position - 1) },
        enabled = enabled && position in 1..count && position != index + 1) {
        Text(tr("multi_job_tasks_panel.move_within_task", "Move within task"))
    }
}

@Composable
private fun MilestoneEditor(task: MultiJobTask, step: ManualMilestone, enabled: Boolean,
                            replace: (MultiJobTask?) -> Unit) {
    var editing by remember(step) { mutableStateOf(false) }
    TextButton({ editing = !editing }) { Text(if (editing) tr("multi_job_tasks_panel.cancel_milestone_edit", "Cancel milestone edit") else tr("multi_job_tasks_panel.edit_milestone",
        "Edit milestone…")) }
    if (!editing) return
    var title by remember(step) { mutableStateOf(step.title) }
    var required by remember(step) { mutableStateOf(step.required) }
    if (task.decision?.step == step.id) Text(tr("multi_job_tasks_panel.clear_the_saved_decision_before_renaming_this",
        "Clear the saved decision before renaming this milestone."))
    else if (step.changes.isEmpty()) TaskField(tr("multi_job_tasks_panel.milestone", "Milestone"), title) { title = it }
    else Text(tr("multi_job_tasks_panel.the_name_stays_with_its_history_for",
        "The name stays with its history. For a different step, add a new milestone."))
    if (step.progress == ManualProgress.NA) Text(tr("multi_job_tasks_panel.choose_a_different_status_before_making_this",
        "Choose a different status before making this step required."))
    else FilterChip(required, { required = !required }, { Text(tr("multi_job_tasks_panel.required_for_this_goal", "Required for this goal")) })
    OutlinedButton({ replace(task.revise(step, title, required)) }, enabled = enabled &&
        TransferOutcome.validGoal(title) && (title != step.title || required != step.required)) {
        Text(tr("multi_job_tasks_panel.save_milestone_and_reopen_goal", "Save milestone and reopen goal"))
    }
    var forgetting by remember(step) { mutableStateOf(false) }
    TextButton({ forgetting = !forgetting }) { Text(if (forgetting) tr("multi_job_tasks_panel.keep_milestone", "Keep milestone") else tr("multi_job_tasks_panel.forget_milestone",
        "Forget milestone…")) }
    if (forgetting) {
        Text(tr("multi_job_tasks_panel.forget_and_any_saved_decision_and_history",
            "Forget “{stepTitle}” and any saved decision and history permanently? The goal will reopen. Jobs, data receipts and files " +
            "stay unchanged.",
            step.title))
        OutlinedButton({ replace(task.forget(step)) }, enabled = enabled) { Text(tr("multi_job_tasks_panel.forget_this_milestone_and_its_history",
            "Forget this milestone and its history")) }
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
            editing -> tr("multi_job_tasks_panel.cancel_decision_draft", "Cancel decision draft")
            here -> tr("multi_job_tasks_panel.edit_saved_decision", "Edit saved decision…")
            else -> tr("multi_job_tasks_panel.save_a_decision_for_later", "Save a decision for later…")
        })
    }
    if (!editing) return
    var prompt by remember(previous, step) { mutableStateOf(if (here) previous?.prompt.orEmpty() else "") }
    Text(tr("multi_job_tasks_panel.private_reminder_only_leave_out_credentials_saving",
        "Private reminder only. Leave out credentials. Saving this will not run an action or change milestone status."))
    if (previous != null && !here) Text(tr("multi_job_tasks_panel.this_replaces_the_decision_for_in_this",
        "This replaces the decision for “{decisionStepTitle}” in this task.",
        task.decisionStep?.title))
    TaskField(tr("multi_job_tasks_panel.what_do_you_need_to_decide", "What do you need to decide?"), prompt) { prompt = it }
    OutlinedButton({ replace(task.bookmark(step, prompt, System.currentTimeMillis())) },
        enabled = enabled && TransferOutcome.validGoal(prompt) && (!here || prompt != previous?.prompt)) {
        Text(if (previous == null) tr("multi_job_tasks_panel.save_decision", "Save decision") else tr("multi_job_tasks_panel.replace_saved_decision", "Replace saved decision"))
    }
}
