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

    private fun change(before: WeeklyTransferReview?, after: WeeklyTransferReview?, current: () -> Boolean): Boolean =
        WeeklyTransferReview.replace(context, listOfNotNull(before), listOfNotNull(after), current)

    @Test fun firstDueOfferUsesOneCountForRulesWithTheSameFilter() {
        var reads = 0
        val observed = snapshot.copy(transfers = object : AbstractList<UnifiedTransferObservation>() {
            override val size = 1
            override fun get(index: Int): UnifiedTransferObservation {
                require(index == 0)
                reads++
                return stopped
            }
        })
        reads = 0 // Exclude the snapshot constructor's validation.
        val rules = listOf(rule.copy(minimum = 2), rule, rule.copy(filter = UnifiedTransferFilter.TRACKER_ERROR))
        val offer = requireNotNull(WeeklyTransferReview.firstOffer(rules, observed, now))
        assertEquals(rule, offer.rule)
        assertEquals(1, offer.index)
        assertEquals(1, offer.count)
        assertEquals(now + 15_001, offer.expiresAt)
        assertEquals(1, reads)
    }

    @Test fun aRetiredRosterCannotFinishCountingAnOffer() {
        val rows = (1..128).map { number ->
            stopped.copy(key = UnifiedTransferKey.of(local, number.toString(16).padStart(40, '0')))
        }
        var visited = 0
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            WeeklyTransferReview.firstOffer(listOf(rule), snapshot.copy(transfers = rows), now) {
                if (++visited == 4) throw kotlinx.coroutines.CancellationException()
            }
        }
        assertEquals(4, visited)
    }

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
        assertTrue(change(null, due) { true })
        val restored = requireNotNull(WeeklyTransferReview.readAll(context).singleOrNull())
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
        assertTrue(change(null, edited) { true })
        val restored = requireNotNull(WeeklyTransferReview.readAll(context).singleOrNull())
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
        assertEquals(legacy, store.readAll(context).singleOrNull())
        val paused = legacy.copy(paused = true)
        assertTrue(change(legacy, paused) { true })
        val edited = paused.copy(days = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.SUNDAY))
        assertTrue(change(paused, edited) { true })
        assertFalse(change(paused, legacy) { true })
        val tomorrow = now + store.DAY
        val fresh = snapshot.copy(observedAtEpochMillis = tomorrow)
        val restored = requireNotNull(store.readAll(context).singleOrNull())
        assertEquals(edited, restored)
        assertNull(restored.matches(fresh, tomorrow))
        val resumed = restored.copy(paused = false)
        assertTrue(change(restored, resumed) { true })
        assertNull(resumed.matches(snapshot, now))
        assertEquals(1, resumed.matches(fresh, tomorrow))
    }

    @Test fun persistedDismissalDoesNotClaimAnotherWeekOrOverwriteRevocation() {
        val store = WeeklyTransferReview
        assertTrue(change(null, rule) { true })
        assertEquals(rule, store.readAll(context).singleOrNull())
        val handled = rule.copy(handled = 4)
        assertFalse(change(rule, handled) { false })
        assertTrue(change(rule, handled) { true })
        val restored = requireNotNull(store.readAll(context).singleOrNull())
        assertNull(restored.matches(snapshot, now))
        val next = now + 7 * WeeklyTransferReview.DAY
        assertEquals(1, restored.matches(snapshot.copy(observedAtEpochMillis = next), next))
        assertTrue(change(handled, null) { true })
        assertFalse(change(handled, handled.copy(handled = 11)) { true })
        assertNull(store.readAll(context).singleOrNull())
    }

    @Test fun revocationAfterEncodingLeavesThePreviousRecordByteForByte() {
        val store = WeeklyTransferReview
        val file = java.io.File(context.noBackupFilesDir, "weekly-transfer-review")
        assertTrue(change(null, rule) { true })
        val stored = file.readBytes()
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            change(rule, rule.copy(paused = true)) { ++checks == 1 }
        }
        assertEquals(2, checks)
        assertArrayEquals(stored, file.readBytes())
        assertEquals(rule, store.readAll(context).singleOrNull())
    }

    @Test fun simultaneousReviewsKeepSeparateClaimsAndRejectStaleWholeListEdits() {
        val store = WeeklyTransferReview
        val initial = List(8) { rule.copy(id = UUID.randomUUID()) }
        assertTrue(store.replace(context, emptyList(), initial) { true })
        assertFalse(store.replace(context, initial, initial + rule) { true })
        assertFalse(store.replace(context, initial, listOf(rule, rule)) { true })
        val updated = listOf(initial.first().decide(4, false), initial[1].copy(paused = true)) + initial.drop(2)
        assertTrue(store.replace(context, initial, updated) { true })
        assertFalse(store.replace(context, initial, initial.drop(1)) { true })
        val restored = store.readAll(context)
        assertEquals(updated, restored)
        assertEquals(initial.drop(2), restored.filter { it.matches(snapshot, now) != null })
        assertTrue(store.replace(context, restored, restored.drop(1)) { true })
        assertEquals(updated.drop(1), store.readAll(context))
    }

    @Test fun singleScheduleVersionsUpgradeWithoutLosingState() {
        for (v in 1..4) {
            java.io.DataOutputStream(java.io.File(context.noBackupFilesDir, "weekly-transfer-review").outputStream()).use {
                it.writeInt(v)
                it.writeBoolean(true)
                it.writeLong(rule.id.mostSignificantBits)
                it.writeLong(rule.id.leastSignificantBits)
                it.writeInt(1)
                if (v >= 3) it.writeUTF(rule.filter.name) else it.writeBoolean(false)
                it.writeInt(1)
                it.writeLong(4)
                if (v >= 2) it.writeBoolean(true)
                if (v >= 3) it.writeInt(30)
                if (v >= 4) {
                    it.writeInt(100)
                    it.writeByte(1)
                    it.writeLong(4)
                    it.writeUTF(rule.filter.name)
                    it.writeBoolean(true)
                }
            }
            val old = rule.copy(handled = 4, paused = v >= 2, startMinute = if (v >= 3) 30 else 0,
                lastMinute = if (v >= 4) 100 else 1439, history = if (v >= 4) rule.decide(4, true).history else emptyList())
            val both = listOf(old, rule.copy(id = UUID.randomUUID()))
            assertTrue(WeeklyTransferReview.replace(context, listOf(old), both) { true })
            assertEquals(both, WeeklyTransferReview.readAll(context))
        }
    }
}
