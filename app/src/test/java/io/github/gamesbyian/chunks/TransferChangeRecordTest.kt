package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.ObservedTransferState
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import io.github.gamesbyian.chunks.model.TransferChangeRecords
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.13: an observation-only change record; unreported facts never make a change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class TransferChangeRecordTest {
    @get:Rule val rule = createComposeRule()
    @After fun clear() = TransferChangeRecords.clearForTest()

    private fun state(started: Boolean? = true, complete: Boolean? = false, error: Boolean = false,
        metadata: Boolean? = false, checking: Boolean? = false) =
        ObservedTransferState(started, complete, error, metadata, checking)

    @Test fun onlyReportedDifferencesAreChanges() {
        val record = TransferChangeRecord()
        assertTrue(record.record(1_000, state()))
        assertFalse("the same read again is not considered twice", record.record(1_000, state(started = false)))
        assertFalse("an older read is refused", record.record(500, state(started = false)))
        record.record(2_000, state(started = null, complete = null, metadata = null, checking = null))
        assertTrue("an unreported read makes no change", record.snapshot().changes.isEmpty())
        record.record(3_000, state(started = false))
        record.record(4_000, state(started = true, complete = true, error = true))
        assertEquals(listOf("Stopped", "Started", "Completed", "Client reported an error"),
            record.snapshot().changes.map { it.text })
        assertEquals(listOf(3_000L, 4_000L, 4_000L, 4_000L), record.snapshot().changes.map { it.atEpochMillis })
    }

    @Test fun anUnreportedReadCannotHideALaterChange() {
        val record = TransferChangeRecord()
        record.record(1_000, state(started = true))
        record.record(2_000, state(started = null))
        record.record(3_000, state(started = false))
        assertEquals("compared with the last REPORTED value", listOf("Stopped"), record.snapshot().changes.map { it.text })
    }

    @Test fun theRecordIsBoundedAndSaysSo() {
        val record = TransferChangeRecord(maxChanges = 2)
        record.record(0, state(started = true))
        (1..5L).forEach { record.record(it * 1_000, state(started = it % 2 == 0L)) }
        val snapshot = record.snapshot()
        assertEquals(2, snapshot.changes.size)
        assertEquals(3, snapshot.dropped)
        val lines = changeRecordLines(snapshot) { "t$it" }
        assertEquals(listOf("t5000: Stopped.", "t4000: Started.", "3 older changes are no longer kept.", "Watching since t0."), lines)
        assertEquals(listOf("No change seen since t7."),
            changeRecordLines(TransferChangeRecord().also { it.record(7, state()) }.snapshot()) { "t$it" })
    }

    private val key = UnifiedTransferKey.of(EnvironmentId("change-record-test"), "12".repeat(20))
    private fun detail(at: Long, started: Boolean, ppm: Int = 500_000, availability: EnvironmentAvailability = EnvironmentAvailability.LIVE) =
        UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment, availability, true, at,
            listOf(UnifiedTransferObservation(key, "Film", "Film", 100L, ppm, started, 0L, 0L, null)))), null, at + 10)

    @Test fun onlyCurrentReadsAreConsideredAndDetailsShowsTheRecord() {
        assertTrue(TransferChangeRecords.record(detail(1_000, true)))
        assertFalse("a stale read is not considered", TransferChangeRecords.record(detail(2_000, false, availability = EnvironmentAvailability.STALE)))
        assertTrue(TransferChangeRecords.of(key).snapshot().changes.isEmpty())
        TransferChangeRecords.clearForTest()

        val current = mutableStateOf(detail(1_000, true))
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(current.value, "Test client", onBack = {}) } } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("No change seen since", substring = true).fetchSemanticsNodes().isNotEmpty() }
        current.value = detail(2_000, false)
        rule.waitUntil(5_000) { rule.onAllNodesWithText(": Stopped.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        current.value = detail(3_000, false, ppm = 1_000_000)
        rule.waitUntil(5_000) { rule.onAllNodesWithText(": Completed.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Not proof of who or what made a change", substring = true).assertExists()
    }
}
