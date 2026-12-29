package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferProgressChunksTest {
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val hash = "c".repeat(40)
    private val one = UnifiedTransferKey.of(EnvironmentId("1".repeat(64)), hash)
    private val two = UnifiedTransferKey.of(EnvironmentId("2".repeat(64)), hash)
    private val file get() = File(context.noBackupFilesDir, "progress-chunks-v1.json")

    @Before fun clear() = runBlocking { TransferProgressChunks.forgetForTest(); file.delete(); Unit }
    private fun see(key: UnifiedTransferKey, value: Int, at: Long) = runBlocking { TransferProgressChunks.observe(context, mapOf(key to value), at) }

    @Test fun chunksSurviveARestartAndBelongToOneTransferOnOneClient() = runBlocking {
        see(one, 100_000, 0); see(one, 300_000, 1_000); see(one, 300_000, 2_000); see(two, 700_000, 2_000)
        assertEquals(listOf(100_000, 300_000), TransferProgressChunks.of(one))
        TransferProgressChunks.flushForTest()
        TransferProgressChunks.forgetForTest()
        assertEquals(emptyList<Int>(), TransferProgressChunks.of(one))
        see(one, 450_000, 0)
        assertEquals(listOf(100_000, 300_000, 450_000), TransferProgressChunks.of(one))
        see(two, 700_000, 0)
        assertEquals(listOf(700_000), TransferProgressChunks.of(two))
        assertFalse("no hash is written", hash in file.readText())
    }

    @Test fun aDamagedFileOnlyMeansAPlainBar() {
        file.writeText("{\"x\":[9,3],")
        see(one, 420_000, 0)
        assertEquals(listOf(420_000), TransferProgressChunks.of(one))
    }
    @Test fun rollbackCompletionAndEvictionRetainOnlyBoundedCurrentHistory() = runBlocking {
        see(one, 100_000, 0)
        see(one, 350_000, 2_000)
        see(one, 90_000, 1_000) // An obsolete sample must not roll back the newer read.
        assertEquals(listOf(100_000, 350_000), TransferProgressChunks.of(one))
        see(one, 300_000, 2_100)
        assertEquals(listOf(100_000), TransferProgressChunks.of(one))
        see(one, 980_000, 4_000)
        see(one, 1_000_000, 4_100)
        assertEquals(listOf(100_000, 1_000_000), TransferProgressChunks.of(one))

        for (batch in (1..2_250).chunked(125)) {
            val readings = batch.associate { index ->
                UnifiedTransferKey.of(one.environment, "%040x".format(index)) to 160_000
            }
            TransferProgressChunks.observe(context, readings, now = 5_000L + batch.last())
        }
        assertEquals(2_000, TransferProgressChunks.retainedForTest())
        assertTrue(TransferProgressChunks.of(one).isEmpty())
        TransferProgressChunks.flushForTest()
        TransferProgressChunks.forgetForTest()
        see(one, 1_000_000, 0)
        assertEquals(listOf(1_000_000), TransferProgressChunks.of(one))
    }

    @Test fun stationaryObservationsAndBatchedChangesAvoidFullFileRewrites() {
        val immediate = ProgressChunkStore(File(context.noBackupFilesDir, "progress-immediate.json"))
        val batched = ProgressChunkStore(File(context.noBackupFilesDir, "progress-batched.json"))
        val stable = (1..2_000).map { "%064x".format(it) }
        for (store in listOf(immediate, batched)) {
            stable.forEach { store.update(it, listOf(160_000)) }
            assertTrue(store.flush() > 0)
            stable.forEach { store.update(it, listOf(160_000)) }
            assertEquals(0, store.flush())
        }
        var immediateWrites = 0
        var immediateBytes = 0
        var batchedWrites = 0
        var batchedBytes = 0
        for (i in 1..20) {
            immediate.update(stable[i], listOf(160_000, 220_000))
            batched.update(stable[i], listOf(160_000, 220_000))
            immediateBytes += immediate.flush()
            immediateWrites++
            if (i % 4 == 0) {
                batchedBytes += batched.flush()
                batchedWrites++
            }
        }
        assertEquals(File(context.noBackupFilesDir, "progress-immediate.json").readText(),
            File(context.noBackupFilesDir, "progress-batched.json").readText())
        assertEquals(20, immediateWrites)
        assertEquals(5, batchedWrites)
        assertTrue(batchedBytes < immediateBytes / 3)
        println("CHUNKS_PROGRESS_HISTORY immediate_writes=$immediateWrites immediate_bytes=$immediateBytes " +
            "batched_writes=$batchedWrites batched_bytes=$batchedBytes")
    }

}
