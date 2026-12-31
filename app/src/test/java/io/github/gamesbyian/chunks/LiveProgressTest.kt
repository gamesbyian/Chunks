package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveProgressTest {
    @get:Rule val rule = createComposeRule()
    private val client = EnvironmentId("a".repeat(64))
    private val hash = "b".repeat(40)

    private fun row(ppm: Int = 100_000, started: Boolean? = true) = UnifiedTransferObservation(
        UnifiedTransferKey.of(client, hash), "Name", "Name", 1_000L, ppm, started, 5L, 0L, 3,
        completedPayloadBytes = ppm / 1_000L, remainingWantedBytes = 1_000L - ppm / 1_000L)
    private fun source(row: UnifiedTransferObservation = row(), at: Long = 1L, availability: EnvironmentAvailability = EnvironmentAvailability.LIVE) =
        EnvironmentTransferSnapshot(client, availability, true, at, listOf(row))
    private fun numbers(done: Long, downloading: Boolean = true) = LiveNumbers(hash, done, 50L, 7L, downloading)

    /** Runs [seconds] of screen time and returns every distinct progress that was drawn. */
    private fun watch(seconds: Int, source: EnvironmentTransferSnapshot = source(), mode: RemoteInventoryRefresh = RemoteInventoryRefresh.ADAPTIVE,
                      reread: () -> Unit = {}, read: LiveProgressRead): List<Int?> {
        val drawn = mutableListOf<Int?>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val shown = rememberLiveProgress(listOf(source), mapOf(client to LiveProgressReader("owner") { read }), mode) { reread() }
            shown.single().transfers.single().progressPpm.let { if (drawn.lastOrNull() != it) drawn += it }
        }
        repeat(seconds * 10) {
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            Thread.sleep(4) // Lets the read on its own thread answer.
        }
        return drawn
    }

    @Test fun aDownloadingTransferIsDrawnAboutOnceASecondWithoutAFullRead() {
        val reads = AtomicInteger()
        var full = 0
        val drawn = watch(10, reread = { full++ }) { asked ->
            assertEquals(listOf(hash), asked)
            listOf(numbers(100L + reads.incrementAndGet()))
        }
        assertTrue("${reads.get()} reads", reads.get() in 8..14)
        assertTrue("$drawn", drawn.size >= 8 && drawn == drawn.sortedBy { it })
        assertEquals(0, full)
    }

    @Test fun manualRefreshAnOutOfDateListAndIdleTransfersAskNothing() {
        val reads = AtomicInteger()
        val read = LiveProgressRead { reads.incrementAndGet(); emptyList() }
        watch(4, source(row(1_000_000)), read = read)
        assertEquals(0, reads.get())
        assertEquals(emptyList<Any>(), LiveProgressCadence.wanted(source(availability = EnvironmentAvailability.STALE)))
        assertEquals(emptyList<Any>(), LiveProgressCadence.wanted(source(row(started = false))))
        assertEquals(1, LiveProgressCadence.wanted(source()).size)
    }

    @Test fun aNewDownloadingRowStartsWithoutWaitingForAnIdlePoll() {
        val reads = AtomicInteger()
        val observed = mutableStateOf(source(row(started = false)))
        val reader = LiveProgressReader("owner") {
            LiveProgressRead { reads.incrementAndGet(); listOf(numbers(200)) }
        }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            rememberLiveProgress(listOf(observed.value), mapOf(client to reader), RemoteInventoryRefresh.ADAPTIVE) {}
        }
        rule.mainClock.advanceTimeBy(100)
        rule.runOnIdle {
            assertEquals(0, reads.get())
            observed.value = source()
        }
        // Pump Compose and the IO reply as the other cadence cases do, while staying below the idle interval.
        repeat(6) {
            rule.mainClock.advanceTimeBy(100)
            rule.waitForIdle()
            Thread.sleep(4)
        }
        assertEquals(1, reads.get())
    }

    @Test fun aChosenSlowerRefreshIsRespected() {
        val reads = AtomicInteger()
        watch(4, mode = RemoteInventoryRefresh.THIRTY_SECONDS) { reads.incrementAndGet(); emptyList() }
        assertEquals(0, reads.get())
    }

    @Test fun failuresBackOffAndHandOverToTheOrdinaryRead() {
        val reads = AtomicInteger()
        var full = 0
        val drawn = watch(12, reread = { full++ }) { reads.incrementAndGet(); throw IOException("gone") }
        assertTrue("${reads.get()} reads", reads.get() in 2..3)
        assertEquals(1, full)
        assertEquals("the last known value stays, nothing is invented", listOf<Int?>(100_000), drawn)
    }

    @Test fun aFinishedTransferAsksForTheOrdinaryReadOnce() {
        val reads = AtomicInteger()
        var full = 0
        val drawn = watch(20, reread = { full++ }) { reads.incrementAndGet(); listOf(numbers(1_000L, downloading = false)) }
        assertEquals(1, full)
        assertEquals(listOf<Int?>(100_000, 1_000_000), drawn)
    }

    @Test fun olderOrImpossibleNumbersNeverReplaceTheList() {
        val base = source(at = 100L)
        assertSame(base, LiveProgressFrame("o", 99L, mapOf(hash to numbers(900L))).over(base))
        val over = LiveProgressFrame("o", 101L, mapOf(hash to numbers(250L))).over(base).transfers.single()
        assertEquals(250_000, over.progressPpm)
        assertEquals(750L, over.remainingWantedBytes)
        assertEquals(50L, over.downloadBytesPerSecond)
        assertEquals("the list's own time is not moved", 100L, LiveProgressFrame("o", 101L, emptyMap()).over(base).observedAtEpochMillis)
        assertEquals("more than the whole is not believed", 100_000, numbers(5_000L).over(row()).progressPpm)
    }

    @Test fun aSlowClientIsBusyForAtMostAThirdOfTheTime() {
        assertEquals(1_000L, LiveProgressCadence.rest(0, true))
        assertEquals(700L, LiveProgressCadence.rest(300, true))
        assertEquals(4_000L, LiveProgressCadence.rest(2_000, true))
        assertEquals(5_000L, LiveProgressCadence.rest(0, false))
    }
}
