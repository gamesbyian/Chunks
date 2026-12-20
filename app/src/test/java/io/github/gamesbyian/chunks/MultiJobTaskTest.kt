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
}
