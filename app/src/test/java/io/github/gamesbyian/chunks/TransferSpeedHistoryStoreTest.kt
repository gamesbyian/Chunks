package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.SpeedSample
import io.github.gamesbyian.chunks.model.TransferSpeedHistory
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferSpeedHistoryStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val owner = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    private val hash = "af".repeat(20)

    @Test fun retainedSamplesAreExactOptInBoundedAndGapAwareAcrossSessions() {
        var now = 100_000L
        val firstInterval = UUID.randomUUID()
        val store = TransferSpeedHistoryStore(context) { now }
        assertNull(store.observe(owner, hash, SpeedSample(now, 99L, null), firstInterval) { true })
        val policy = requireNotNull(store.edit(owner, hash, null, TransferSpeedHistoryStore.Edit.ENABLE) { true })
        assertTrue(store.observe(owner, hash, SpeedSample(now, 99L, null), firstInterval) { true }!!.samples.isEmpty())
        now += 15_000L
        val first = SpeedSample(now, Long.MAX_VALUE, null)
        assertEquals(listOf(first), store.observe(owner, hash, first, firstInterval) { true }!!.samples)
        now += 1_000L
        assertEquals(listOf(first), store.observe(owner, hash, SpeedSample(now, 12L, 0L), firstInterval) { true }!!.samples)
        val restarted = TransferSpeedHistoryStore(context) { now }
        assertNull(restarted.observe("https://other.invalid/rpc\u0000user", hash, null, firstInterval) { true })
        assertNull(restarted.observe(owner, hash, SpeedSample(now, 5L, 5L), firstInterval) { false })
        now += 60_000L
        val secondInterval = UUID.randomUUID()
        val second = SpeedSample(now, Long.MAX_VALUE, 0L)
        val saved = requireNotNull(restarted.observe(owner, hash, second, secondInterval) { true })
        assertEquals(listOf(first, second.copy(startsAfterGap = true)), saved.samples)
        val summary = TransferSpeedHistory.project(saved.samples).summary
        assertNull(summary.typicalIntervalMillis)
        assertEquals(1, summary.gaps)
        assertEquals(Long.MAX_VALUE, summary.downloadAverage)
        assertEquals(0L, summary.uploadAverage)
        assertEquals(1, summary.unreportedUpload)

        val cleared = requireNotNull(restarted.edit(owner, hash, policy.generation, TransferSpeedHistoryStore.Edit.CLEAR) { true })
        assertTrue(cleared.samples.isEmpty())
        assertThrows(IllegalStateException::class.java) {
            restarted.edit(owner, hash, policy.generation, TransferSpeedHistoryStore.Edit.DISABLE) { true }
        }
        assertEquals(cleared, restarted.observe(owner, hash, second, secondInterval) { true })
        now += TransferSpeedHistoryStore.WINDOW_MILLIS + 1
        restarted.pruneExpired()
        assertNull(store.observe(owner, hash, null, secondInterval) { true })
    }

    @Test fun retentionWritesAtMostOnePerIntervalAndKeepsTheNewestBoundedRoster() {
        var now = 500_000L
        val store = TransferSpeedHistoryStore(context) { now }
        val interval = UUID.randomUUID()
        val enabled = requireNotNull(store.edit(owner, hash, null, TransferSpeedHistoryStore.Edit.ENABLE) { true })
        repeat(TransferSpeedHistoryStore.MAX_SAMPLES + 3) { index ->
            now += TransferSpeedHistoryStore.MIN_INTERVAL_MILLIS
            val accepted = SpeedSample(now, index.toLong(), null)
            assertEquals(accepted, store.observe(owner, hash, accepted, interval) { true }!!.samples.last())
        }
        val saved = store.observe(owner, hash, null, interval) { true }!!.samples
        assertEquals(TransferSpeedHistoryStore.MAX_SAMPLES, saved.size)
        assertEquals(3L, saved.first().downloadBytesPerSecond)
        assertFalse(saved.any { it.startsAfterGap })
        assertNull(store.edit(owner, hash, enabled.generation, TransferSpeedHistoryStore.Edit.DISABLE) { true })
        assertNull(store.observe(owner, hash, SpeedSample(now, 2L, 3L), interval) { true })
    }
}
