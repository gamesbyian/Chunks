package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.SpeedSample
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.TransferSpeedHistories
import io.github.gamesbyian.chunks.model.TransferSpeedHistory
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.10: bounded speed samples from current reads only, with labelled gaps and no invented zeros. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class TransferSpeedHistoryTest {
    @get:Rule val rule = createComposeRule()
    @After fun clear() = TransferSpeedHistories.clearForTest()

    private fun s(at: Long, down: Long?, up: Long? = 0) = SpeedSample(at, down, up)

    @Test fun copyTextPreservesExactRatesUnknownValuesAndGaps() {
        val first = SpeedSample(1_000L, 1025, null)
        val second = SpeedSample(17_000L, 0, 123_456, startsAfterGap = true)
        assertEquals("1970-01-01T00:00:01Z · Download: 1025 B/s · Upload: Unreported\n" +
            "1970-01-01T00:00:17Z · Download: 0 B/s · Upload: 123456 B/s · Gap before this sample",
            exactSpeedSampleText(listOf(first, second)))
    }

    @Test fun onePollIsOneSampleAndTheHistoryIsBounded() {
        val history = TransferSpeedHistory(maxSamples = 3, windowMillis = 60_000)
        assertTrue(history.record(s(1_000, 10)))
        assertFalse("a repeated observation time is not a new sample", history.record(s(1_000, 99)))
        assertFalse("an older observation is refused", history.record(s(500, 5)))
        history.record(s(2_000, 20)); history.record(s(3_000, 30)); history.record(s(4_000, 40))
        assertEquals(listOf(2_000L, 3_000L, 4_000L), history.snapshot().map { it.atEpochMillis })
        history.record(s(70_000, 1))
        assertEquals("older than the window are dropped", listOf(70_000L), history.snapshot().map { it.atEpochMillis })
    }

    @Test fun widerSpacingIsAGapAndUnreportedRatesAreNotZero() {
        val samples = listOf(s(0, 100), s(2_000, null), s(4_000, 300), s(6_000, 500), s(60_000, 700))
        val projection = TransferSpeedHistory.project(samples)
        val summary = projection.summary
        assertEquals(2_000L, summary.typicalIntervalMillis)
        assertEquals(setOf(4), projection.gapStarts)
        assertEquals(1, summary.gaps)
        assertEquals("the unreported sample is excluded, not averaged as zero", 400L, summary.downloadAverage)
        assertEquals(700L, summary.downloadPeak)
        assertEquals(1, summary.unreportedDownload)
        val lines = speedHistoryLines(summary)
        assertEquals("5 samples over 1 min, about every 2s.", lines[0])
        assertTrue(lines.contains("1 gap without a current read. Nothing is drawn there, and it is not counted as zero."))
        assertTrue(lines.contains("1 samples had a rate the client did not report; they are left out."))
        assertNull(TransferSpeedHistory.project(listOf(s(0, null, null))).summary.downloadAverage)
    }

    private val key = UnifiedTransferKey.of(EnvironmentId("speed-history-test"), "ab".repeat(20))
    private fun detail(observedAt: Long, down: Long?, availability: EnvironmentAvailability = EnvironmentAvailability.LIVE) =
        UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment, availability, true,
            observedAt, listOf(UnifiedTransferObservation(key, "Film", "Film", 100L, 500_000, true, down, 2_048L, null)))),
            null, observedAt + 10)

    @Test fun onlyCurrentReadsBecomeSamples() {
        assertTrue(TransferSpeedHistories.record(detail(1_000, 5), null))
        assertFalse("the same read again adds nothing", TransferSpeedHistories.record(detail(1_000, 5), null))
        val stale = detail(2_000, 9, EnvironmentAvailability.STALE)
        assertEquals(TransferDetailReadState.STALE, stale.readState)
        assertFalse(TransferSpeedHistories.record(stale, null))
        assertEquals(1, TransferSpeedHistories.of(key, null).snapshot().size)
    }

    @Test fun repeatedTopicAtADifferentAccountGetsItsOwnSamples() {
        assertTrue(TransferSpeedHistories.record(detail(1_000, 7), "previous"))
        assertTrue(TransferSpeedHistories.record(detail(1_000, 9), "current"))
        assertEquals(7L, TransferSpeedHistories.of(key, "previous").snapshot().single().downloadBytesPerSecond)
        assertEquals(9L, TransferSpeedHistories.of(key, "current").snapshot().single().downloadBytesPerSecond)
    }

    @Test fun fullWidthCounterRatesRetainTheirExactAverage() {
        val summary = TransferSpeedHistory.project(
            listOf(s(0, Long.MAX_VALUE, 0), s(1, Long.MAX_VALUE - 3, null), s(2, null, 1))
        ).summary
        assertEquals(Long.MAX_VALUE - 2, summary.downloadAverage)
        assertEquals(Long.MAX_VALUE, summary.downloadPeak)
        assertEquals(0L, summary.uploadAverage)
        assertEquals(1L, summary.uploadPeak)
    }

    @Test fun detailsShowsTheChartOnlyFromRealSamplesAndSaysWhatItIs() {
        val current = mutableStateOf(detail(10_000, 1_024))
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(current.value, "Test client", onBack = {}) } } }
        DetailsActions.section(rule, DetailsSection.SPEED)
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Collecting samples: 1 so far.").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodesWithTag("transfer-speed-history-chart").fetchSemanticsNodes().isEmpty())
        current.value = detail(12_000, 3_072)
        rule.waitUntil(5_000) { rule.onAllNodesWithText("2 samples over 2s, about every 2s.").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Download: average 2.0 KiB/s, peak 3.0 KiB/s.", substring = true).assertExists()
        rule.onNodeWithTag("transfer-speed-history-chart").assertExists()
        rule.onNodeWithText("Solid line: download. Dashed line: upload. Shaded: gap.").assertExists()
    }
}

private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTag(tag: String) =
    onAllNodes(androidx.compose.ui.test.hasTestTag(tag))
