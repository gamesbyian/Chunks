package io.github.gamesbyian.chunks

import android.util.AtomicFile
import io.github.gamesbyian.chunks.model.*
import io.github.gamesbyian.chunks.storage.readChecksummedRecord
import io.github.gamesbyian.chunks.storage.writeChecksummedRecord
import java.io.*
import java.security.MessageDigest
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** A result Chunks itself confirmed with a fresh read. A request, an accepted command or a manual tick is never one. */
internal enum class TaskEvidence(private val labelMessage: Message, private vararg val kinds: TransferActionKind) {
    LIMIT(message("multi_job_task.limit_or_seeding_rule_applied", "Limit or seeding rule applied"), TransferActionKind.LIMIT, TransferActionKind.SMART_SEEDING),
    CHOICES(message("multi_job_task.file_choices_applied", "File choices applied"), TransferActionKind.FILE_PRIORITY),
    MOVED(message("multi_job_task.files_moved", "Files moved"), TransferActionKind.MOVE_FILES),
    COPIED(message("multi_job_task.job_copied_to_this_client", "Job copied to this client"), TransferActionKind.COPY_JOB),
    DELIVERED(message("multi_job_task.files_delivered", "Files delivered"), TransferActionKind.DELIVER),
    PUBLISHED(message("multi_job_task.files_copied_to_downloads", "Files copied to Downloads"), TransferActionKind.PUBLISH),
    EXTRACTED(message("multi_job_task.archive_files_extracted", "Archive files extracted"), TransferActionKind.EXTRACT);
    val label: String get() = labelMessage.text

    /** Any client can report the first four; the others are file work this device does for its own transfers. */
    fun offeredFor(key: UnifiedTransferKey) = ordinal <= COPIED.ordinal || key.environment == EnvironmentSnapshots.LOCAL

    companion object {
        private val byCommand = buildMap {
            for (evidence in TaskEvidence.entries) for (kind in evidence.kinds) put(kind, evidence)
        }
        fun of(kind: TransferActionKind): TaskEvidence? = byCommand[kind]
    }
}

/** Whether this goal needs the result, and when it was confirmed. */
internal data class TaskResult(val required: Boolean = false, val at: Long? = null) {
    init { require((required || at != null) && (at == null || at >= 0)) }
}

internal data class TaskLiveJob(val row: UnifiedTransferObservation, val observedAt: Long?)

/** Read complete rosters once for the jobs an open task can reference. An ambiguous key has no observation. */
internal fun observeTaskJobs(
    sources: Map<EnvironmentId, EnvironmentTransferSnapshot>, keys: Set<UnifiedTransferKey>
): Map<UnifiedTransferKey, TaskLiveJob> {
    if (keys.isEmpty()) return emptyMap()
    val ids = keys.mapTo(HashSet()) { it.environment }
    val observed = HashMap<UnifiedTransferKey, TaskLiveJob>()
    val ambiguous = HashSet<UnifiedTransferKey>()
    for (id in ids) {
        val source = sources[id]?.takeIf { it.environment == id && it.canClaimCompleteLiveInventory } ?: continue
        val time = source.observedAtEpochMillis?.takeIf { it >= 0 }
        for (row in source.transfers) {
            val key = row.privateRecordKey?.takeIf { it in keys } ?: continue
            if (key in observed) ambiguous += key else observed[key] = TaskLiveJob(row, time)
        }
    }
    observed.keys.removeAll(ambiguous)
    return observed
}

internal data class TaskJob(val key: UnifiedTransferKey, val owner: String, val verifiedAt: Long? = null,
                            val requireData: Boolean = false, val listedAt: Long? = null,
                            val requireListing: Boolean = false,
                            val results: Map<TaskEvidence, TaskResult> = emptyMap()) {
    val fulfilled get() = (!requireData || verifiedAt != null) && (!requireListing || listedAt != null) &&
        results.values.all { !it.required || it.at != null }
    val requirement get() = requireData || requireListing || results.values.any { it.required }

    /**
     * [actions]: this exact transfer's own records, oldest first. Results from before it was last added or removed
     * belong to an earlier job, and a saved receipt keeps its first date.
     */
    fun record(actions: List<TransferAction>): TaskJob {
        val boundary = actions.indexOfLast { it.kind in RESTARTS && it.result != TransferActionResult.REFUSED }
        var first: LongArray? = null
        for (index in boundary + 1 until actions.size) {
            val action = actions[index]
            if (action.result != TransferActionResult.VERIFIED || action.at < 0) continue
            val evidence = TaskEvidence.of(action.kind) ?: continue
            if (results[evidence]?.at != null) continue
            val dates = first ?: LongArray(TaskEvidence.entries.size) { -1L }.also { first = it }
            if (dates[evidence.ordinal] < 0) dates[evidence.ordinal] = action.at
        }
        val dates = first ?: return this
        val found = buildMap {
            // Keep receipt order stable in the existing saved format.
            for (evidence in TaskEvidence.entries) {
                val at = dates[evidence.ordinal]
                if (at >= 0) put(evidence, TaskResult(required = results[evidence]?.required == true, at = at))
            }
        }
        return copy(results = results + found)
    }

    fun require(evidence: TaskEvidence, required: Boolean): TaskJob {
        val at = results[evidence]?.at
        return copy(results = if (required || at != null) results + (evidence to TaskResult(required, at)) else results - evidence)
    }

    init {
        require(listedAt == null || listedAt >= 0)
        require(owner.matches(Regex("[0-9a-f]{64}")) && (verifiedAt == null || verifiedAt >= 0))
    }

    fun refresh(observation: TaskLiveJob?): TaskJob {
        if (listedAt != null && verifiedAt != null) return this
        val live = observation?.takeIf { it.row.privateRecordKey == key } ?: return this
        val at = live.observedAt ?: return this
        val row = live.row
        val verified = verifiedAt ?: at.takeIf {
            OutcomeObservation.of(row, true, key.environment == EnvironmentSnapshots.LOCAL).verifiesData
        }
        return copy(listedAt = listedAt ?: at, verifiedAt = verified)
    }

    companion object {
        private val RESTARTS = setOf(TransferActionKind.ADD, TransferActionKind.REMOVE, TransferActionKind.REMOVE_DATA)
        fun ownerOf(scope: String): String = MessageDigest.getInstance("SHA-256")
            .digest(scope.toByteArray()).toHexString()
    }
}

internal data class TaskCheckpoint(val job: Int, val observedAt: Long, val phase: Phase,
                                   val progress: Int?, val folder: String?) {
    enum class Phase(private val labelMessage: Message) {
        ERROR(message("common.error", "Error")), METADATA(message("common.waiting_for_metadata", "Waiting for metadata")), CHECKING(message("common.checking_existing_data", "Checking existing data")),
        QUEUED(message("multi_job_task.queued", "Queued")), STARTED(message("common.started", "Started")), STOPPED(message("common.stopped_2", "Stopped")), UNKNOWN(message("common.state_unknown", "State unknown"));
        val label: String get() = labelMessage.text
    }
    init {
        require(job >= 0 && observedAt >= 0 && (progress == null || progress in 0..1_000_000))
        require(folder == null || folder.matches(Regex("[a-f0-9]{64}")))
    }
    fun summary() = phase.label + (progress?.let { " · ${it / 10000}%" } ?: tr("multi_job_task.progress_unavailable",
        " · progress unavailable"))
    fun change(now: TaskCheckpoint?): String = when {
        now == null || now.job != job || now.observedAt < observedAt -> tr("multi_job_task.refresh_this_account_to_compare",
            "Refresh this account to compare.")
        folder != null && now.folder == null -> tr("multi_job_task.the_client_no_longer_reports_the_folder",
            "The client no longer reports the folder. Review Details.")
        folder != null && folder != now.folder -> tr("multi_job_task.the_reported_folder_changed_review_details",
            "The reported folder changed. Review Details.")
        phase != now.phase || progress != now.progress -> "Now · ${now.summary()}"
        else -> tr("multi_job_task.no_reported_state_or_progress_change", "No reported state or progress change.")
    }
}

internal enum class ManualProgress(private val labelMessage: Message) {
    OPEN(message("multi_job_task.not_started", "Not started")), ACTIVE(message("common.in_progress", "In progress")), WAITING(message("multi_job_task.waiting_for_input", "Waiting for input")), INTERRUPTED(message("multi_job_task.interrupted",
        "Interrupted")),
    UNCERTAIN(message("multi_job_task.uncertain", "Uncertain")), FAILED(message("common.failed", "Failed")), NA(message("multi_job_task.not_applicable", "Not applicable")), DONE(message("common.marked_done_by_you", "Marked done by you"));
    val label: String get() = labelMessage.text

    companion object {
        fun legacy(done: Boolean) = if (done) DONE else OPEN
    }
}

/** Explicit declarations only. List order preserves transitions even if the clock changes. */
internal data class ManualMilestone(
    val job: UnifiedTransferKey, val title: String, val required: Boolean,
    val id: UUID = UUID.randomUUID(), val created: Long = System.currentTimeMillis(),
    val changes: List<Pair<ManualProgress, Long>> = emptyList()
) {
    val progress get() = changes.lastOrNull()?.first ?: ManualProgress.OPEN
    val done get() = progress == ManualProgress.DONE
    init {
        require(!required || progress != ManualProgress.NA)
        require(TransferOutcome.validGoal(title) && created >= 0 && changes.size <= 16)
        require(changes.all { it.second >= 0 } && changes.zipWithNext().all { it.first.first != it.second.first })
    }
}

/** A private prompt at one exact milestone. Never interpreted as an operation or a result. */
internal data class TaskDecision(val step: UUID, val prompt: String, val at: Long, val status: ManualProgress) {
    init { require(TransferOutcome.validGoal(prompt) && at >= 0) }
    override fun toString() = "Private milestone prompt"
}

internal data class MultiJobTask(
    val title: String, val next: String, val jobs: List<TaskJob>,
    val id: UUID = UUID.randomUUID(), val marked: Boolean = false,
    val checkpoint: TaskCheckpoint? = null, val archived: Boolean = false,
    val createdAt: Long? = System.currentTimeMillis(), val updatedAt: Long? = createdAt,
    val milestones: List<ManualMilestone> = emptyList(),
    val priorOwners: Map<EnvironmentId, String> = emptyMap(),
    val paused: Boolean = false, val decision: TaskDecision? = null
) {
    init {
        require(TransferOutcome.validGoal(title) && TransferOutcome.validGoal(next))
        require(priorOwners.values.all { it.matches(Regex("[a-f0-9]{64}")) })
        require((priorOwners.keys + jobs.map { it.key.environment }).size <= 500)
        require(milestones.size <= 32 && milestones.distinctBy { it.id }.size == milestones.size)
        require(milestones.all { step -> jobs.any { it.key == step.job } })
        require(decision == null || milestones.any { it.id == decision.step })
        require(!marked || ready)
        require(checkpoint == null || checkpoint.job in jobs.indices)
        require((createdAt == null || createdAt >= 0) && (updatedAt == null || updatedAt >= 0))
        require(jobs.size in 1..500 && jobs.distinctBy { it.key }.size == jobs.size)
    }

    val ready get() = milestones.all { !it.required || it.done } && jobs.all { it.fulfilled }

    /** New links never replace an existing job or inherit its evidence, even with the same hash. */
    fun attach(selected: List<TaskJob>, owners: Map<EnvironmentId, String>): MultiJobTask? {
        if (paused || archived || !visible(owners) || selected.any { owners[it.key.environment] != it.owner || it.requirement } ||
            selected.distinctBy { it.key }.size != selected.size) return null
        val keys = jobs.map { it.key }.toSet()
        val additions = selected.filterNot { it.key in keys }
        if (additions.isEmpty() || jobs.size + additions.size > 500 ||
            (priorOwners.keys + (jobs + additions).map { it.key.environment }).size > 500) return null
        return copy(jobs = jobs + additions, marked = false)
    }

    fun unlink(job: TaskJob): MultiJobTask {
        require(!paused && !archived && job in jobs && jobs.size > 1)
        val index = jobs.indexOf(job)
        val position = checkpoint?.let {
            when {
                it.job == index -> null
                it.job > index -> it.copy(job = it.job - 1)
                else -> it
            }
        }
        return copy(jobs = jobs - job, marked = false, checkpoint = position,
            priorOwners = priorOwners + (job.key.environment to job.owner),
            decision = decision.takeUnless { decisionStep?.job == job.key },
            milestones = milestones.filterNot { it.job == job.key })
    }

    /** Order changes never move a checkpoint to a different job or alter the transfer queue. */
    fun position(job: TaskJob, index: Int): MultiJobTask {
        require(!paused && !archived && job in jobs && index in jobs.indices)
        val ordered = jobs.toMutableList()
        ordered.remove(job)
        ordered.add(index, job)
        val point = checkpoint?.let { it.copy(job = ordered.indexOf(jobs[it.job])) }
        return copy(jobs = ordered, checkpoint = point)
    }

    val decisionStep get() = decision?.let { point -> milestones.single { it.id == point.step } }
    val decisionIndex get() = decisionStep?.let { step -> jobs.indexOfFirst { it.key == step.job } }

    fun bookmark(step: ManualMilestone, prompt: String, time: Long): MultiJobTask {
        require(!paused && !archived && step in milestones)
        return copy(decision = TaskDecision(step.id, prompt, time, step.progress))
    }

    fun remainingIndices(): List<Int> {
        val pending = milestones.filter { it.required && !it.done }.map { it.job }.toSet()
        return jobs.indices.filter { index ->
            val job = jobs[index]
            job.key in pending || !job.fulfilled
        }
    }

    fun dataRequirement(job: TaskJob, requireData: Boolean): MultiJobTask {
        require(!paused && !archived && job in jobs)
        return copy(jobs = jobs.map { if (job == it) it.copy(requireData = requireData) else it }, marked = false)
    }

    fun listingRequirement(job: TaskJob, required: Boolean): MultiJobTask {
        require(!paused && !archived && job in jobs)
        return copy(jobs = jobs.map { if (job == it) it.copy(requireListing = required) else it }, marked = false)
    }

    fun resultRequirement(job: TaskJob, evidence: TaskEvidence, required: Boolean): MultiJobTask {
        require(!paused && !archived && job in jobs)
        return copy(jobs = jobs.map { if (job == it) it.require(evidence, required) else it }, marked = false)
    }

    /** One required result across every job. File work this device does itself applies only to its own transfers. */
    fun resultForAll(evidence: TaskEvidence, required: Boolean): MultiJobTask {
        require(!paused && !archived)
        return copy(jobs = jobs.map { if (evidence.offeredFor(it.key)) it.require(evidence, required) else it }, marked = false)
    }

    fun listingForAll(required: Boolean): MultiJobTask {
        require(!paused && !archived)
        return copy(jobs = jobs.map { it.copy(requireListing = required) }, marked = false)
    }

    fun dataForAll(required: Boolean): MultiJobTask {
        require(!paused && !archived)
        return copy(jobs = jobs.map { it.copy(requireData = required) }, marked = false)
    }

    fun receiptSummary(): String = buildString {
        appendLine(tr("multi_job_task.saved_task_receipts_historical_observations_only",
            "Saved task receipts · historical observations only"))
        appendLine(if (marked) tr("multi_job_task.goal_marked_done_by_you", "Goal marked done by you") else tr("multi_job_task.goal_open", "Goal open"))
        appendLine(tr("multi_job_task.manual_steps_marked_by_you_of",
            "Manual steps marked by you · {milestonesCount} of {milestonesCount2}",
            milestones.count { it.done }, milestones.size))
        appendLine(tr("multi_job_task.data_checks_do_not_confirm_delivery_import",
            "Data checks do not confirm delivery, import or the current state."))
        jobs.forEachIndexed { index, job ->
            val source = if (job.key.environment == EnvironmentSnapshots.LOCAL) tr("common.local_engine", "Local engine") else tr("multi_job_task.authenticated_client",
                "Authenticated client")
            val requirement = if (job.requireData) "required" else "optional"
            val evidence = job.verifiedAt?.let { tr("multi_job_task.verified_at",
                "verified at {ofEpochMilli}",
                java.time.Instant.ofEpochMilli(it)) } ?: tr("multi_job_task.no_receipt",
                "no receipt")
            appendLine("Job ${index + 1} · $source · $requirement · $evidence")
            val listing = job.listedAt?.let { tr("multi_job_task.listed_at", "listed at {ofEpochMilli}", java.time.Instant.ofEpochMilli(it)) } ?: tr("multi_job_task.no_receipt",
                "no receipt")
            appendLine(tr("multi_job_task.job_inventory_required",
                "Job {index} · inventory · {requireListing, select, yes {required} other {optional}} · {listing}",
                index + 1, job.requireListing, listing))
            job.results.toSortedMap().forEach { (evidence, result) ->
                val confirmed = result.at?.let { tr("multi_job_task.confirmed_at",
                    "confirmed at {ofEpochMilli}",
                    java.time.Instant.ofEpochMilli(it)) } ?: tr("multi_job_task.no_receipt",
                    "no receipt")
                appendLine(tr("multi_job_task.job_required",
                    "Job {index} · {evidenceLabel} · {required, select, yes {required} other {optional}} · {confirmed}",
                    index + 1, evidence.label, result.required, confirmed))
            }
        }
    }.trimEnd()

    fun add(step: ManualMilestone): MultiJobTask {
        require(!paused && !archived && step.changes.isEmpty())
        return copy(milestones = milestones + step, marked = marked && !step.required)
    }

    fun revise(expected: ManualMilestone, title: String, required: Boolean): MultiJobTask {
        require(!paused && !archived && expected in milestones)
        require(title == expected.title || (expected.changes.isEmpty() && decision?.step != expected.id))
        val updated = expected.copy(title = title, required = required)
        require(updated != expected)
        return copy(marked = false, milestones = milestones.map { if (it == expected) updated else it })
    }

    fun forget(expected: ManualMilestone): MultiJobTask {
        require(!paused && !archived && expected in milestones)
        return copy(marked = false, milestones = milestones - expected, decision = decision?.takeUnless { it.step == expected.id })
    }

    fun toggle(expected: ManualMilestone, time: Long): MultiJobTask =
        record(expected, ManualProgress.legacy(!expected.done), time)

    fun record(expected: ManualMilestone, progress: ManualProgress, time: Long): MultiJobTask {
        require(!paused && !archived && expected in milestones && progress != expected.progress)
        val change = expected.copy(changes = (expected.changes + (progress to time)).takeLast(16))
        return copy(milestones = milestones.map { if (it.id == change.id) change else it },
            marked = marked && (!change.required || change.done))
    }

    fun observe(index: Int, observation: TaskLiveJob?): TaskCheckpoint? {
        if (paused) return null
        val job = jobs.getOrNull(index) ?: return null
        val live = observation?.takeIf { it.row.privateRecordKey == job.key } ?: return null
        val time = live.observedAt ?: return null
        val row = live.row
        val phase = when {
            row.hasError -> TaskCheckpoint.Phase.ERROR
            row.metadataPending == true -> TaskCheckpoint.Phase.METADATA
            row.checkingExistingData == true -> TaskCheckpoint.Phase.CHECKING
            row.waitingToDownload -> TaskCheckpoint.Phase.QUEUED
            row.started == true -> TaskCheckpoint.Phase.STARTED
            row.started == false -> TaskCheckpoint.Phase.STOPPED
            else -> TaskCheckpoint.Phase.UNKNOWN
        }
        return TaskCheckpoint(index, time, phase, row.progressPpm,
            row.reportedSaveFolder?.takeIf { it.isNotBlank() }?.let { TaskJob.ownerOf("$id:$it") })
    }

    fun visible(owners: Map<EnvironmentId, String>) =
        jobs.all { owners[it.key.environment] == it.owner } && priorOwners.all { (id, owner) -> owners[id] == owner }
}

// Only human context and past observations. No commands, credentials, URLs or executable continuations.
internal class MultiJobStore(root: File) {
    private val file = AtomicFile(File(root, "multi-job-tasks"))
    private companion object {
        val lock = Any()
        @Volatile var revision = Any()
    }

    fun review(task: MultiJobTask): Any? = synchronized(lock) { revision.takeIf { task in read() } }
    fun current(token: Any) = token === revision

    fun read(): List<MultiJobTask> = synchronized(lock) {
        try {
            file.readChecksummedRecord(::readTasks).first
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            emptyList()
        }
    }

    private fun readTasks(input: DataInputStream): List<MultiJobTask> {
        val version = input.readInt().also { require(it in 1..10) }
        return List(input.readInt().also { require(it in 0..100) }) {
            val id = UUID.fromString(input.readUTF())
            val title = input.readUTF()
            val next = input.readUTF()
            val marked = input.readBoolean()
            val jobs = List(input.readInt().also { require(it in 1..500) }) {
                val key = UnifiedTransferKey.restore(EnvironmentId(input.readUTF()), input.readUTF())
                TaskJob(key, input.readUTF(), input.readLong().takeUnless { it == -1L }, version >= 4 && input.readBoolean(),
                    if (version >= 9) input.readLong().takeUnless { it == -1L } else null,
                    version >= 9 && input.readBoolean(),
                    if (version < 10) emptyMap() else buildMap {
                        repeat(input.readUnsignedByte()) {
                            require(put(TaskEvidence.valueOf(input.readUTF()),
                                TaskResult(input.readBoolean(), input.readLong().takeUnless { it == -1L })) == null)
                        }
                    })
            }
            if (version == 1) MultiJobTask(title, next, jobs, id, marked, createdAt = null)
            else {
                val archived = input.readBoolean()
                val created = input.readLong().takeUnless { it == -1L }
                val updated = input.readLong().takeUnless { it == -1L }
                val checkpoint = if (!input.readBoolean()) null else TaskCheckpoint(
                    input.readInt(), input.readLong(), TaskCheckpoint.Phase.valueOf(input.readUTF()),
                    input.readInt().takeUnless { it == -1 }, input.readUTF().ifEmpty { null })
                val steps = if (version < 3) emptyList() else List(input.readInt().also { require(it in 0..32) }) {
                    val owner = jobs[input.readInt().also { require(it in jobs.indices) }]
                    ManualMilestone(owner.key, input.readUTF(), input.readBoolean(), UUID.fromString(input.readUTF()),
                        input.readLong(), List(input.readInt().also { require(it in 0..16) }) {
                            val state = if (version >= 6) ManualProgress.valueOf(input.readUTF())
                                else ManualProgress.legacy(input.readBoolean())
                            state to input.readLong()
                        })
                }
                val prior: Map<EnvironmentId, String> = if (version < 5) emptyMap() else buildMap {
                    repeat(input.readInt().also { require(it in 0..500) }) {
                        require(put(EnvironmentId(input.readUTF()), input.readUTF()) == null)
                    }
                }
                MultiJobTask(title, next, jobs, id, marked, checkpoint, archived, created, updated, steps, prior,
                    paused = version >= 7 && input.readUnsignedByte().also { require(it in 0..1) } == 1,
                    decision = if (version < 8) null else when (input.readUnsignedByte()) {
                        0 -> null
                        1 -> TaskDecision(UUID.fromString(input.readUTF()), input.readUTF(),
                            input.readLong(), ManualProgress.valueOf(input.readUTF()))
                        else -> error(tr("multi_job_task.invalid_decision_flag", "Invalid decision flag"))
                    })
            }
        }.also { tasks ->
            require(tasks.distinctBy { it.id }.size == tasks.size)
        }
    }

    fun save(before: List<MultiJobTask>, after: List<MultiJobTask>) = synchronized(lock) {
        check(read() == before)
        require(after.size <= 100 && after.distinctBy { it.id }.size == after.size)
        val existing = before.associateBy { it.id }
        for (next in after) {
            val prior = existing[next.id] ?: continue
            if (prior.paused || next.paused) {
                require(prior.copy(updatedAt = next.updatedAt, paused = next.paused, archived = next.archived) == next)
            }
        }
        file.writeChecksummedRecord(beforeCommit = { revision = Any() }) { output ->
            val results = after.any { task -> task.jobs.any { it.results.isNotEmpty() } }
            val listings = results || after.any { task -> task.jobs.any { it.listedAt != null || it.requireListing } }
            val decisions = listings || after.any { it.decision != null }
            val pausable = decisions || after.any { it.paused }
            val extended = pausable || after.any { task -> task.milestones.any { step ->
                step.changes.any { it.first != ManualProgress.OPEN && it.first != ManualProgress.DONE }
            } }
            val retained = extended || after.any { it.priorOwners.isNotEmpty() }
            val requirements = retained || after.any { task -> task.jobs.any { it.requireData } }
            output.writeInt(if (results) 10 else if (listings) 9 else if (decisions) 8 else if (pausable) 7 else if (extended) 6 else if (retained) 5 else if (requirements) 4 else 3)
            output.writeInt(after.size)
            after.forEach { task ->
                output.writeUTF(task.id.toString())
                output.writeUTF(task.title)
                output.writeUTF(task.next)
                output.writeBoolean(task.marked)
                output.writeInt(task.jobs.size)
                task.jobs.forEach { job ->
                    output.writeUTF(job.key.environment.value)
                    output.writeUTF(job.key.storedIdentity())
                    output.writeUTF(job.owner)
                    output.writeLong(job.verifiedAt ?: -1L)
                    if (requirements) output.writeBoolean(job.requireData)
                    if (listings) {
                        output.writeLong(job.listedAt ?: -1L)
                        output.writeBoolean(job.requireListing)
                    }
                    if (results) {
                        output.writeByte(job.results.size)
                        job.results.forEach { (evidence, result) ->
                            output.writeUTF(evidence.name)
                            output.writeBoolean(result.required)
                            output.writeLong(result.at ?: -1L)
                        }
                    }
                }
                output.writeBoolean(task.archived)
                output.writeLong(task.createdAt ?: -1L)
                output.writeLong(task.updatedAt ?: -1L)
                output.writeBoolean(task.checkpoint != null)
                task.checkpoint?.let {
                    output.writeInt(it.job)
                    output.writeLong(it.observedAt)
                    output.writeUTF(it.phase.name)
                    output.writeInt(it.progress ?: -1)
                    output.writeUTF(it.folder.orEmpty())
                }
                output.writeInt(task.milestones.size)
                task.milestones.forEach { step ->
                    output.writeInt(task.jobs.indexOfFirst { it.key == step.job })
                    output.writeUTF(step.title)
                    output.writeBoolean(step.required)
                    output.writeUTF(step.id.toString())
                    output.writeLong(step.created)
                    output.writeInt(step.changes.size)
                    step.changes.forEach { (progress, time) ->
                        if (extended) output.writeUTF(progress.name) else output.writeBoolean(progress == ManualProgress.DONE)
                        output.writeLong(time)
                    }
                }
                if (retained) {
                    output.writeInt(task.priorOwners.size)
                    task.priorOwners.forEach { (id, owner) ->
                        output.writeUTF(id.value)
                        output.writeUTF(owner)
                    }
                }
                if (pausable) output.writeBoolean(task.paused)
                if (decisions) {
                    output.writeBoolean(task.decision != null)
                    task.decision?.let {
                        output.writeUTF(it.step.toString())
                        output.writeUTF(it.prompt)
                        output.writeLong(it.at)
                        output.writeUTF(it.status.name)
                    }
                }
            }
        }
        check(read() == after)
    }
}
