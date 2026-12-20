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
        file.appendBytes(byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) { store.save(emptyList(), tasks) }
    }

    @Test fun requiresEveryOwnerAndExactLiveJob() {
        val owners = jobs.associate { it.key.environment to it.owner }
        assertTrue(task.visible(owners))
        assertFalse(task.visible(owners - second))
        assertFalse(task.visible(owners + (first to TaskJob.ownerOf("replacement"))))
        val row = UnifiedTransferObservation(jobs.first().key, "test", "test", 10L, 1000000, false, null, null, null)
        val source = EnvironmentTransferSnapshot(first, EnvironmentAvailability.LIVE, true, 123L, listOf(row))
        val current = mapOf(first to source)
        assertNull(jobs.last().live(current))
        val receipt = jobs.first().refresh(current)
        assertEquals(123L, receipt.verifiedAt)
        assertEquals(receipt, receipt.refresh(emptyMap()))
        listOf(source.copy(observedAtEpochMillis = null), source.copy(availability = EnvironmentAvailability.STALE),
            source.copy(inventoryComplete = false), source.copy(transfers = listOf(row.copy(hasError = true))),
            source.copy(transfers = listOf(row.copy(checkingExistingData = true)))).forEach {
            assertNull(jobs.first().refresh(mapOf(first to it)).verifiedAt)
        }
    }

    @Test fun savedPositionSurvivesRestartAndComparesOnlyFreshReportsWithoutStoringPaths() {
        val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
        val row = UnifiedTransferObservation(jobs.last().key, "test", "test", 10L, 100000, true, null, null, null,
            reportedSaveFolder = "/private/folder")
        val source = EnvironmentTransferSnapshot(second, EnvironmentAvailability.LIVE, true, 501L, listOf(row))
        val saved = requireNotNull(task.observe(1, mapOf(second to source)))
        val archived = task.copy(checkpoint = saved, archived = true)
        MultiJobStore(root).save(emptyList(), listOf(archived))
        assertEquals(archived, MultiJobStore(root).read().single())
        assertFalse(File(root, "multi-job-tasks").readBytes().decodeToString().contains("/private/folder"))
        assertNull(task.observe(0, mapOf(second to source)))
        assertNull(task.observe(1, mapOf(second to source.copy(inventoryComplete = false))))
        assertTrue(saved.change(saved.copy(observedAt = 500L)).contains("Refresh"))
        assertTrue(saved.change(saved.copy(progress = 300000)).contains("30%"))
        assertTrue(saved.change(saved.copy(folder = TaskJob.ownerOf("other"))).contains("folder changed"))
        assertThrows(IllegalArgumentException::class.java) { task.copy(checkpoint = saved.copy(job = 2)) }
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
}
