package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Before fun clear() = runBlocking { file.delete(); TransferProgressChunks.forgetForTest() }
    private fun see(key: UnifiedTransferKey, value: Int, at: Long) = runBlocking { TransferProgressChunks.observe(context, mapOf(key to value), at) }

    @Test fun chunksSurviveARestartAndBelongToOneTransferOnOneClient() = runBlocking {
        see(one, 100_000, 0); see(one, 300_000, 1_000); see(one, 300_000, 2_000); see(two, 700_000, 2_000)
        assertEquals(listOf(100_000, 300_000), TransferProgressChunks.of(one))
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
}
