package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class MultiJobTaskTest {
    private val first = EnvironmentId("first")
    private val second = EnvironmentId("second")
    private val jobs = listOf(first, second).map {
        TaskJob(UnifiedTransferKey.of(it, "b".repeat(40)), TaskJob.ownerOf(it.value))
    }
    private val task = MultiJobTask("Check both copies", "Inspect files", jobs)

    @Test fun pauseFreezesTrackingAcrossReopenAndArchiveUntilSeparateResume() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val store = MultiJobStore(root)
        val step = ManualMilestone(jobs.first().key, "Inspect", true)
        val original = task.add(step).record(step, ManualProgress.ACTIVE, 30)
        store.save(emptyList(), listOf(original))
        val paused = original.copy(paused = true)
        store.save(listOf(original), listOf(paused))
        assertEquals(paused, MultiJobStore(root).read().single())
        assertThrows(IllegalArgumentException::class.java) { paused.unlink(paused.jobs.first()) }
        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(paused), listOf(original.copy(next = "Skip review")))
        }
        val archived = paused.copy(archived = true)
        store.save(listOf(paused), listOf(archived))
        assertTrue(store.read().single().paused)
        store.save(listOf(archived), listOf(paused))
        store.save(listOf(paused), listOf(original))
        assertEquals(original, MultiJobStore(root).read().single())
    }

    @Test fun orderingRetainsExactReceiptsAndReturnsToTheSameJobAcrossAccounts() {
        val point = TaskCheckpoint(0, 1000, TaskCheckpoint.Phase.STOPPED, 100, null)
        val firstJob = jobs.first().copy(verifiedAt = 5, requireData = true)
        val secondJob = jobs.last().copy(requireData = true)
        val step = ManualMilestone(firstJob.key, "Inspect", true)
        val initial = task.copy(jobs = listOf(firstJob, secondJob), checkpoint = point).add(step)
        val changed = initial.position(secondJob, 0)
        assertEquals(listOf(0, 1), changed.remainingIndices())
        assertEquals(point.copy(job = 1), changed.checkpoint)
        assertEquals(initial, changed.position(firstJob, 0))
        val finished = changed.toggle(step, step.created + 1)
        assertEquals(listOf(0), finished.remainingIndices())
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        MultiJobStore(root).save(emptyList(), listOf(finished))
        assertEquals(finished, MultiJobStore(root).read().single())
        assertThrows(IllegalArgumentException::class.java) { changed.position(jobs.first(), 1) }
        assertThrows(IllegalArgumentException::class.java) { changed.position(firstJob, 2) }
        assertThrows(IllegalArgumentException::class.java) { changed.copy(archived = true).position(firstJob, 0) }
    }

    @Test fun extendAndUnlinkWithoutTransferringEvidenceAcrossAccounts() {
        val owners = jobs.associate { it.key.environment to it.owner }
        val original = task.copy(jobs = listOf(jobs.first().copy(verifiedAt = 10)), marked = true)
        val both = requireNotNull(original.attach(jobs, owners))
        assertFalse(both.marked)
        assertEquals(10L, both.jobs.first().verifiedAt)
        assertNull(both.jobs.last().verifiedAt)
        assertNull(both.attach(jobs, owners))
        assertNull(original.attach(jobs, owners - second))
        assertNull(original.attach(jobs, owners + (first to jobs.last().owner)))
        assertNull(original.copy(archived = true).attach(jobs, owners))
        val point = TaskCheckpoint(1, 1000, TaskCheckpoint.Phase.STOPPED, 100, null)
        val reviewed = both.copy(checkpoint = point)
            .add(ManualMilestone(jobs.first().key, "Check first", true))
            .add(ManualMilestone(jobs.last().key, "Check second", true))
        val remaining = reviewed.unlink(reviewed.jobs.first())
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        MultiJobStore(root).save(emptyList(), listOf(remaining))
        val restored = MultiJobStore(root).read().single()
        assertEquals(remaining, restored)
        assertFalse(restored.visible(owners - first))
        assertTrue(restored.visible(owners))
        assertEquals(point.copy(job = 0), remaining.checkpoint)
        assertEquals(jobs.last().key, remaining.milestones.single().job)
        assertNull(reviewed.unlink(reviewed.jobs.last()).checkpoint)
        assertThrows(IllegalArgumentException::class.java) { remaining.unlink(remaining.jobs.single()) }
    }

    @Test fun historicalEvidenceIsRequiredOnlyForChosenJobAndClipboardReviewExpires() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val store = MultiJobStore(root)
        val prior = task.copy(marked = true)
        store.save(emptyList(), listOf(prior))
        val token = requireNotNull(store.review(prior))
        val waiting = prior.dataRequirement(jobs.last(), true)
        assertFalse(waiting.marked)
        assertFalse(waiting.ready)
        assertThrows(IllegalArgumentException::class.java) { waiting.copy(marked = true) }
        store.save(listOf(prior), listOf(waiting))
        assertFalse(store.current(token))
        assertNull(store.review(prior))
        assertEquals(waiting, MultiJobStore(root).read().single())
        val wrong = waiting.copy(jobs = listOf(jobs.first().copy(verifiedAt = 10), waiting.jobs.last()))
        assertFalse(wrong.ready)
        val done = waiting.copy(jobs = listOf(jobs.first(), waiting.jobs.last().copy(verifiedAt = 1000)), marked = true)
        val summary = done.receiptSummary()
        assertTrue(summary.contains("Job 2 · Authenticated client · required · verified at 1970-01-01T00:00:01Z"))
        for (sensitive in listOf(task.title, task.next, task.id.toString(), jobs.last().owner, jobs.last().key.infoHash))
            assertFalse(summary.contains(sensitive))
    }

    @Test fun roundTripAndRefuseStaleOrDamagedData() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val store = MultiJobStore(root)
        val tasks = listOf(task, MultiJobTask("Separate goal", "Check copy", jobs.take(1)))
        store.save(emptyList(), tasks)
        assertEquals(tasks, MultiJobStore(root).read())
        val edited = listOf(task.copy(next = "Notify team", marked = true))
        store.save(tasks, edited)
        assertThrows(IllegalStateException::class.java) { store.save(tasks, emptyList()) }
        assertEquals(edited, store.read())
        val file = File(root, "multi-job-tasks")
        val record = file.readBytes()
        file.appendBytes(byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) { store.save(emptyList(), tasks) }
        file.writeBytes(record.copyOf(record.size - 1))
        assertThrows(java.io.EOFException::class.java) { store.read() }
        record[record.lastIndex] = (record.last().toInt() xor 1).toByte()
        file.writeBytes(record)
        assertThrows(IllegalArgumentException::class.java) { store.read() }
    }

    @Test fun requiresEveryOwnerAndExactLiveJob() {
        val owners = jobs.associate { it.key.environment to it.owner }
        assertTrue(task.visible(owners))
        assertFalse(task.visible(owners - second))
        assertFalse(task.visible(owners + (first to TaskJob.ownerOf("replacement"))))
        val row = UnifiedTransferObservation(jobs.first().key, "test", "test", 10L, 1000000, false, null, null, null)
        val source = EnvironmentTransferSnapshot(first, EnvironmentAvailability.LIVE, true, 123L, listOf(row))
        val current = mapOf(first to source)
        val observed = observeTaskJobs(current, jobs.mapTo(HashSet()) { it.key })
        assertNull(observed[jobs.last().key])
        val receipt = jobs.first().refresh(observed[jobs.first().key])
        assertEquals(123L, receipt.verifiedAt)
        assertEquals(receipt, receipt.refresh(null))
        listOf(source.copy(observedAtEpochMillis = null), source.copy(availability = EnvironmentAvailability.STALE),
            source.copy(inventoryComplete = false), source.copy(transfers = listOf(row.copy(hasError = true))),
            source.copy(transfers = listOf(row.copy(checkingExistingData = true)))).forEach {
            assertNull(jobs.first().refresh(observeTaskJobs(mapOf(first to it), setOf(jobs.first().key))[jobs.first().key]).verifiedAt)
        }
    }

    @Test fun savedPositionSurvivesRestartAndComparesOnlyFreshReportsWithoutStoringPaths() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val row = UnifiedTransferObservation(jobs.last().key, "test", "test", 10L, 100000, true, null, null, null,
            reportedSaveFolder = "/private/folder")
        val source = EnvironmentTransferSnapshot(second, EnvironmentAvailability.LIVE, true, 501L, listOf(row))
        val observed = observeTaskJobs(mapOf(second to source), jobs.mapTo(HashSet()) { it.key })
        val saved = requireNotNull(task.observe(1, observed[jobs[1].key]))
        val archived = task.copy(checkpoint = saved, archived = true)
        MultiJobStore(root).save(emptyList(), listOf(archived))
        assertEquals(archived, MultiJobStore(root).read().single())
        assertFalse(File(root, "multi-job-tasks").readBytes().decodeToString().contains("/private/folder"))
        assertNull(task.observe(0, observed[jobs[0].key]))
        assertNull(task.observe(1, observeTaskJobs(mapOf(second to source.copy(inventoryComplete = false)),
            setOf(jobs[1].key))[jobs[1].key]))
        assertTrue(saved.change(saved.copy(observedAt = 500L)).contains("Refresh"))
        assertTrue(saved.change(saved.copy(progress = 300000)).contains("30%"))
        assertTrue(saved.change(saved.copy(folder = TaskJob.ownerOf("other"))).contains("folder changed"))
        assertThrows(IllegalArgumentException::class.java) { task.copy(checkpoint = saved.copy(job = 2)) }
    }

    @Test fun manualStepsPreserveExactJobAndHistoryWithoutInventingDeliveryOrVerification() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val required = ManualMilestone(jobs[1].key, "Confirm recipient", true)
        val optional = ManualMilestone(jobs[0].key, "Check artwork", false)
        val started = task.copy(marked = true).add(required).add(optional)
        assertFalse(started.marked)
        assertFalse(started.ready)
        assertThrows(IllegalArgumentException::class.java) { started.copy(marked = true) }
        val done = started.toggle(required, 123)
        assertTrue(done.ready)
        assertFalse(done.marked)
        assertThrows(IllegalArgumentException::class.java) { done.toggle(required, 124) }
        val marked = done.copy(marked = true)
        MultiJobStore(root).save(emptyList(), listOf(marked))
        val restored = MultiJobStore(root).read().single()
        assertEquals(marked, restored)
        val corrected = restored.revise(optional, "Check cover", true)
        assertFalse(corrected.marked)
        assertFalse(corrected.ready)
        assertEquals(optional.id, corrected.milestones.last().id)
        assertThrows(IllegalArgumentException::class.java) { corrected.forget(optional) }
        val confirmed = restored.milestones.first()
        assertThrows(IllegalArgumentException::class.java) { restored.revise(confirmed, "Other work", true) }
        assertThrows(IllegalArgumentException::class.java) { restored.copy(archived = true).forget(confirmed) }
        val waived = restored.revise(confirmed, confirmed.title, false)
        assertEquals(confirmed.changes, waived.milestones.first().changes)
        val remaining = restored.forget(confirmed)
        assertEquals(listOf(optional), remaining.milestones)
        assertEquals(restored.jobs, remaining.jobs)
        assertFalse(remaining.marked)
        MultiJobStore(root).save(listOf(restored), listOf(corrected))
        assertEquals(corrected, MultiJobStore(root).read().single())
        val reopened = restored.toggle(restored.milestones.first(), 122)
        assertFalse(reopened.marked)
        assertEquals(listOf(ManualProgress.DONE to 123L, ManualProgress.OPEN to 122L), reopened.milestones.first().changes)
        assertTrue(reopened.jobs.all { it.verifiedAt == null })
        assertThrows(IllegalArgumentException::class.java) { reopened.copy(jobs = jobs.take(1)) }
        assertThrows(IllegalArgumentException::class.java) { reopened.copy(archived = true).toggle(optional, 123) }
    }

    @Test fun manualProgressRestoresWithoutConvertingFailuresOrUncertaintyToReceipts() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val store = MultiJobStore(root)
        val step = ManualMilestone(jobs.first().key, "Check recipient", true)
        val extra = ManualMilestone(jobs.last().key, "Check artwork", false)
        val legacy = task.add(step).add(extra).toggle(step, 1).copy(marked = true)
        store.save(emptyList(), listOf(legacy))
        var saved = store.read().single()
        assertEquals(legacy, saved)
        val stale = saved.milestones.first()
        for (state in listOf(ManualProgress.UNCERTAIN, ManualProgress.INTERRUPTED, ManualProgress.ACTIVE,
            ManualProgress.WAITING, ManualProgress.FAILED)) {
            val next = saved.record(saved.milestones.first(), state, 2)
            store.save(listOf(saved), listOf(next))
            saved = MultiJobStore(root).read().single()
            assertEquals(next, saved)
            assertFalse(saved.ready)
            assertFalse(saved.marked)
            assertEquals(listOf(0), saved.remainingIndices())
        }
        assertThrows(IllegalArgumentException::class.java) { saved.record(stale, ManualProgress.OPEN, 4) }
        assertThrows(IllegalArgumentException::class.java) { saved.record(saved.milestones.first(), ManualProgress.NA, 4) }
        val skipped = saved.record(extra, ManualProgress.NA, 5)
        assertThrows(IllegalArgumentException::class.java) { skipped.revise(skipped.milestones.last(), extra.title, true) }
        val complete = skipped.toggle(skipped.milestones.first(), 6)
        assertTrue(complete.ready)
        assertFalse(complete.marked)
        assertTrue(complete.jobs.all { it.verifiedAt == null })
    }

    @Test fun versionTwoUpgradePreservesOriginalJobOrderAndTimestamps() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val original = task.copy(archived = true, updatedAt = 2222L)
        val store = MultiJobStore(root)
        store.save(emptyList(), listOf(original))
        val file = File(root, "multi-job-tasks")
        val v3 = file.readBytes()
        // Version two ends before the empty milestone count and checksum.
        val old = v3.copyOf(v3.size - 36)
        java.nio.ByteBuffer.wrap(old).putInt(2)
        file.writeBytes(old + java.security.MessageDigest.getInstance("SHA-256").digest(old))
        val prior = store.read()
        assertEquals(original, prior.single())
        val updated = task.add(ManualMilestone(jobs[1].key, "Ask recipient", true))
        store.save(prior, listOf(updated))
        assertEquals(updated, MultiJobStore(root).read().single())
    }

    @Test fun firstFormatOpensWithoutInventingAProgressSampleOrCreationTime() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            out.writeInt(1)
            out.writeInt(1)
            out.writeUTF(task.id.toString())
            out.writeUTF(task.title)
            out.writeUTF(task.next)
            out.writeBoolean(false)
            out.writeInt(jobs.size)
            jobs.forEach {
                out.writeUTF(it.key.environment.value)
                out.writeUTF(it.key.storedIdentity())
                out.writeUTF(it.owner)
                out.writeLong(-1)
            }
        }
        val data = bytes.toByteArray()
        File(root, "multi-job-tasks").writeBytes(data + java.security.MessageDigest.getInstance("SHA-256").digest(data))
        val before = MultiJobStore(root).read()
        assertEquals(task.copy(createdAt = null, updatedAt = null), before.single())
        MultiJobStore(root).save(before, listOf(task))
        assertEquals(task, MultiJobStore(root).read().single())
    }

    @Test fun privateDecisionFollowsOneMilestoneWithoutExecutingOrClaimingIt() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val store = MultiJobStore(root)
        val step = ManualMilestone(jobs.last().key, "Review delivery", true)
        val initial = task.add(step)
        val saved = initial.bookmark(step, "Private question", 123)
        assertFalse(saved.ready)
        assertFalse(saved.receiptSummary().contains("Private question"))
        assertEquals(1, saved.decisionIndex)
        val moved = saved.position(jobs.last(), 0).record(step, ManualProgress.WAITING, 129)
        assertEquals(0, moved.decisionIndex)
        assertEquals(ManualProgress.OPEN, moved.decision?.status)
        assertEquals(ManualProgress.WAITING, moved.decisionStep?.progress)
        assertNull(moved.unlink(jobs.last()).decision)
        assertEquals(moved.decision, moved.unlink(jobs.first()).decision)
        assertNull(saved.forget(step).decision)
        assertThrows(IllegalArgumentException::class.java) { saved.revise(step, "Other", true) }
        assertThrows(IllegalArgumentException::class.java) { saved.copy(paused = true).bookmark(step, "Paused", 1) }
        val both = listOf(moved, initial.copy(id = java.util.UUID.randomUUID()))
        store.save(emptyList(), both)
        assertEquals(both, MultiJobStore(root).read())
        store.save(both, listOf(initial))
        assertEquals(initial, MultiJobStore(root).read().single())
    }

    @Test fun listingIsHistoricalAndIndependentOfDataVerificationAndManualCompletion() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val store = MultiJobStore(root)
        val job = jobs.first()
        val row = UnifiedTransferObservation(job.key, "test", "test", 10L, 10000, true, null, null, null)
        val source = EnvironmentTransferSnapshot(first, EnvironmentAvailability.LIVE, true, 123L, listOf(row))
        store.save(emptyList(), listOf(task))
        val old = store.read().single()
        assertNull(old.jobs.first().listedAt)
        val required = old.listingRequirement(job, true)
        assertFalse(required.ready)
        assertEquals(listOf(0), required.remainingIndices())
        for (refused in listOf(source.copy(observedAtEpochMillis = null), source.copy(inventoryComplete = false),
            source.copy(availability = EnvironmentAvailability.STALE), source.copy(transfers = emptyList()),
            source.copy(transfers = listOf(row.copy(localIdentityUnresolved = true))))) {
            assertNull(job.refresh(observeTaskJobs(mapOf(first to refused), setOf(job.key))[job.key]).listedAt)
        }
        val observed = observeTaskJobs(mapOf(first to source), required.jobs.mapTo(HashSet()) { it.key })
        val linked = required.copy(jobs = required.jobs.map { it.refresh(observed[it.key]) })
        assertTrue(linked.ready)
        assertFalse(linked.marked)
        assertNull(linked.jobs.first().verifiedAt)
        assertNull(linked.jobs.last().listedAt)
        assertFalse(linked.dataRequirement(linked.jobs.first(), true).ready)
        store.save(listOf(old), listOf(linked))
        val restored = MultiJobStore(root).read().single()
        assertEquals(linked, restored)
        assertEquals(123L, restored.jobs.first().refresh(null).listedAt)
        assertTrue(restored.receiptSummary().contains("inventory · required · listed at"))
    }

    private fun action(id: Long, kind: TransferActionKind, result: TransferActionResult = TransferActionResult.VERIFIED) =
        TransferAction(id, id * 10, "transfer", "client", kind, TransferActionOrigin.PERSON, result)

    @Test fun onlyAConfirmedResultOfTheSameJobSatisfiesARequirement() {
        val open = task.resultRequirement(task.jobs[0], TaskEvidence.DELIVERED, true)
        assertFalse(open.ready)
        assertEquals(listOf(0), open.remainingIndices())
        assertThrows(IllegalArgumentException::class.java) { open.copy(marked = true) }
        val job = open.jobs[0]
        for (unproven in TransferActionResult.entries - TransferActionResult.VERIFIED)
            assertEquals(job, job.record(listOf(action(1, TransferActionKind.DELIVER, unproven))))
        assertFalse(job.record(listOf(action(1, TransferActionKind.PUBLISH))).fulfilled)
        // Delivered, then added again: that result belonged to the earlier job. A refused Add changed nothing.
        assertEquals(job, job.record(listOf(action(1, TransferActionKind.DELIVER), action(2, TransferActionKind.ADD))))
        val done = job.record(listOf(action(1, TransferActionKind.DELIVER),
            action(2, TransferActionKind.ADD, TransferActionResult.REFUSED), action(3, TransferActionKind.DELIVER)))
        assertTrue(done.fulfilled)
        assertEquals(TaskResult(true, 10), done.results[TaskEvidence.DELIVERED])
        // The first confirmed date stays, also when the goal stops needing it.
        assertEquals(done, done.record(listOf(action(9, TransferActionKind.DELIVER))))
        assertEquals(TaskResult(false, 10), done.require(TaskEvidence.DELIVERED, false).results[TaskEvidence.DELIVERED])
        assertTrue(job.require(TaskEvidence.DELIVERED, false).results.isEmpty())
        assertNull(task.copy(jobs = task.jobs.take(1)).attach(listOf(task.jobs[1].require(TaskEvidence.MOVED, true)),
            task.jobs.associate { it.key.environment to it.owner }))
    }

    @Test fun oneStepCanSpanEveryJobAndFileWorkOnlyThisDevicesOwn() {
        val local = TaskJob(UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, "1".repeat(40)), TaskJob.ownerOf("local"))
        val remote = TaskJob(UnifiedTransferKey.of(EnvironmentId("server"), "2".repeat(40)), TaskJob.ownerOf("server"))
        val both = MultiJobTask("Season", "Move them all", listOf(local, remote))
        val moved = both.resultForAll(TaskEvidence.MOVED, true)
        assertTrue(moved.jobs.all { it.results[TaskEvidence.MOVED]?.required == true })
        assertEquals(listOf(0, 1), moved.remainingIndices())
        val delivered = both.resultForAll(TaskEvidence.DELIVERED, true)
        assertEquals(listOf(true, false), delivered.jobs.map { it.requirement })
        assertEquals(both, delivered.resultForAll(TaskEvidence.DELIVERED, false))
        assertTrue(both.ready)
        assertEquals(listOf(0, 1), both.listingForAll(true).remainingIndices())
        assertEquals(both, both.dataForAll(true).dataForAll(false))
    }

    @Test fun confirmedResultsSurviveReopeningAndStayPrivateInTheReview() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val saved = task.copy(jobs = listOf(
            task.jobs[0].require(TaskEvidence.PUBLISHED, true).record(listOf(action(4, TransferActionKind.PUBLISH),
                action(5, TransferActionKind.EXTRACT))),
            task.jobs[1].require(TaskEvidence.LIMIT, true)))
        MultiJobStore(root).save(emptyList(), listOf(saved))
        assertEquals(saved, MultiJobStore(root).read().single())
        val text = saved.receiptSummary()
        assertTrue("Job 1 · Files copied to Downloads · required · confirmed at 1970-01-01T00:00:00.040Z" in text)
        assertTrue("Job 1 · Archive files extracted · optional" in text)
        assertTrue("Job 2 · Limit or seeding rule applied · required · no receipt" in text)
        assertFalse(task.jobs[0].key.storedIdentity() in text)
        // A task without results still writes the version older installs read.
        MultiJobStore(root).save(listOf(saved), listOf(task))
        assertEquals(3, java.nio.ByteBuffer.wrap(File(root, "multi-job-tasks").readBytes()).int)
    }
}
