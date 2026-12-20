package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.*
import java.time.DayOfWeek
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class WeeklyTransferReviewTest {
    private val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    private val local = EnvironmentSnapshots.LOCAL
    private val rule = WeeklyTransferReview(UUID.randomUUID(), setOf(DayOfWeek.MONDAY), UnifiedTransferFilter.STOPPED, 1)
    private val now = 4 * WeeklyTransferReview.DAY + 1000L
    private val stopped = UnifiedTransferObservation(UnifiedTransferKey.of(local, "a".repeat(40)),
        "Example", "Example", 5, 0, false, null, null, null)
    private val snapshot = EnvironmentTransferSnapshot(local, EnvironmentAvailability.LIVE, true, now, listOf(stopped))

    @Test fun sameDayFreshLocalOnlyAndNoMissedWeekReplay() {
        assertEquals(1, rule.matches(snapshot, now))
        assertNull(rule.copy(minimum = 2).matches(snapshot, now))
        assertNull(rule.copy(filter = UnifiedTransferFilter.ATTENTION).matches(snapshot, now))
        assertEquals(1, rule.copy(filter = UnifiedTransferFilter.ATTENTION).matches(snapshot.copy(transfers = listOf(stopped.copy(hasError = true))), now))
        assertNull(rule.matches(snapshot.copy(transfers = listOf(stopped.copy(started = null))), now))
        assertNull(rule.matches(snapshot.copy(inventoryComplete = false), now))
        assertNull(rule.matches(snapshot.copy(availability = EnvironmentAvailability.STALE), now))
        assertNull(rule.matches(snapshot.copy(observedAtEpochMillis = now - 2000), now))
        assertNull(rule.matches(snapshot, now + 16000))
        val tomorrow = now + WeeklyTransferReview.DAY
        assertNull(rule.matches(snapshot.copy(observedAtEpochMillis = tomorrow), tomorrow))
    }

    @Test fun requiresAnObservationAtOrAfterTheSelectedMinuteAndUsesTheTransfersFilter() {
        val start = 4 * WeeklyTransferReview.DAY + 13 * 3600000L
        val due = rule.copy(startMinute = 780, filter = UnifiedTransferFilter.TRANSFERRING)
        assertTrue(WeeklyTransferReview.change(context, null, due) { true })
        val restored = requireNotNull(WeeklyTransferReview.read(context))
        assertEquals("13:00", restored.time)
        fun sample(at: Long) = snapshot.copy(observedAtEpochMillis = at,
            transfers = listOf(stopped.copy(started = true, uploadBytesPerSecond = 1)))
        assertNull(restored.matches(sample(start - 1), start))
        assertEquals(1, restored.matches(sample(start), start))
        assertEquals(1, restored.copy(filter = UnifiedTransferFilter.STARTED).matches(sample(start), start))
        val complete = restored.copy(filter = UnifiedTransferFilter.COMPLETE)
        assertNull(complete.matches(sample(start), start))
        assertEquals(1, complete.matches(sample(start).copy(transfers = listOf(stopped.copy(progressPpm = 1_000_000))), start))
    }

    @Test fun windowClosesEvenForFreshSamplesAndDecisionsSurviveEditsWithoutRelabelling() {
        val due = rule.copy(lastMinute = 0)
        val end = 4 * WeeklyTransferReview.DAY + 60_000
        val fresh = snapshot.copy(observedAtEpochMillis = end - 1)
        assertEquals(1, due.matches(fresh, end - 1))
        assertNull(due.matches(fresh, end))
        val old = (0L..15L).fold(due) { current, week -> current.decide(4 + 7 * week, week % 2 == 0L) }
        val edited = old.copy(filter = UnifiedTransferFilter.COMPLETE)
        assertTrue(WeeklyTransferReview.change(context, null, edited) { true })
        val restored = requireNotNull(WeeklyTransferReview.read(context))
        assertEquals(edited, restored)
        assertEquals("00:00", restored.until)
        assertEquals(14, restored.history.size)
        assertFalse(restored.history.first().requested)
        assertTrue(restored.history.last().requested)
        assertTrue(restored.history.all { it.filter == UnifiedTransferFilter.STOPPED })
        assertTrue(runCatching { restored.decide(restored.handled, true) }.isFailure)
    }

    @Test fun migrateSingleDayAndEditPausedReviewWithoutLosingTodaysDismissal() {
        val store = WeeklyTransferReview
        val file = java.io.File(context.noBackupFilesDir, "weekly-transfer-review")
        java.io.DataOutputStream(file.outputStream()).use {
            it.writeInt(1)
            it.writeBoolean(true)
            it.writeLong(rule.id.mostSignificantBits)
            it.writeLong(rule.id.leastSignificantBits)
            it.writeInt(1)
            it.writeBoolean(false)
            it.writeInt(1)
            it.writeLong(4)
        }
        val legacy = rule.copy(handled = 4)
        assertEquals(legacy, store.read(context))
        val paused = legacy.copy(paused = true)
        assertTrue(store.change(context, legacy, paused) { true })
        val edited = paused.copy(days = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.SUNDAY))
        assertTrue(store.change(context, paused, edited) { true })
        assertFalse(store.change(context, paused, legacy) { true })
        val tomorrow = now + store.DAY
        val fresh = snapshot.copy(observedAtEpochMillis = tomorrow)
        val restored = requireNotNull(store.read(context))
        assertEquals(edited, restored)
        assertNull(restored.matches(fresh, tomorrow))
        val resumed = restored.copy(paused = false)
        assertTrue(store.change(context, restored, resumed) { true })
        assertNull(resumed.matches(snapshot, now))
        assertEquals(1, resumed.matches(fresh, tomorrow))
    }

    @Test fun persistedDismissalDoesNotClaimAnotherWeekOrOverwriteRevocation() {
        val store = WeeklyTransferReview
        assertTrue(store.change(context, null, rule) { true })
        assertEquals(rule, store.read(context))
        val handled = rule.copy(handled = 4)
        assertFalse(store.change(context, rule, handled) { false })
        assertTrue(store.change(context, rule, handled) { true })
        val restored = requireNotNull(store.read(context))
        assertNull(restored.matches(snapshot, now))
        val next = now + 7 * WeeklyTransferReview.DAY
        assertEquals(1, restored.matches(snapshot.copy(observedAtEpochMillis = next), next))
        assertTrue(store.change(context, handled, null) { true })
        assertFalse(store.change(context, handled, handled.copy(handled = 11)) { true })
        assertNull(store.read(context))
    }
}
