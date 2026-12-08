package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalRateLimits
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSpeedCalendarTest {
    private val caps = LocalRateLimits(80 * 1024, 25 * 1024)
    private val normal = LocalRateLimits(200 * 1024, 50 * 1024)

    private fun calendar(day: DayOfWeek, start: String, end: String, zone: String = "UTC") =
        LocalSpeedCalendar(true, "Low traffic", ZoneId.of(zone), setOf(day),
            LocalTime.parse(start), LocalTime.parse(end), caps)

    @Test fun overnightUsesTheStartingWeekdayAndExactExclusiveEnd() {
        val state = LocalSpeedCalendarState(calendar(DayOfWeek.MONDAY, "23:00", "01:00"))
        assertEquals(normal, state.effective(normal, Instant.parse("2026-12-07T22:59:59Z")))
        assertEquals(caps, state.effective(normal, Instant.parse("2026-12-07T23:00:00Z")))
        assertEquals(caps, state.effective(normal, Instant.parse("2026-12-08T00:59:59Z")))
        assertEquals(normal, state.effective(normal, Instant.parse("2026-12-08T01:00:00Z")))
        assertEquals(normal, state.effective(normal, Instant.parse("2026-12-08T23:30:00Z")))
    }

    @Test fun springGapMovesByItsLengthAndFallOverlapSpansBothOccurrences() {
        val spring = calendar(DayOfWeek.SUNDAY, "02:15", "02:45", "America/New_York")
        assertNull(spring.windowAt(Instant.parse("2026-03-08T07:14:59Z")))
        assertEquals(LocalCalendarWindow(Instant.parse("2026-03-08T07:15:00Z"), Instant.parse("2026-03-08T07:45:00Z")),
            spring.windowAt(Instant.parse("2026-03-08T07:30:00Z")))
        val collapsed = spring.copy(end = LocalTime.parse("03:00"))
        assertNull(collapsed.windowAt(Instant.parse("2026-03-08T07:16:00Z")))
        val fall = calendar(DayOfWeek.SUNDAY, "01:15", "01:45", "America/New_York")
        val both = LocalCalendarWindow(Instant.parse("2026-11-01T05:15:00Z"), Instant.parse("2026-11-01T06:45:00Z"))
        assertEquals(both, fall.windowAt(Instant.parse("2026-11-01T05:30:00Z")))
        assertEquals(both, fall.windowAt(Instant.parse("2026-11-01T06:30:00Z")))
    }

    @Test fun persistedOverrideAffectsOnlyTheReviewedWindow() {
        val schedule = calendar(DayOfWeek.MONDAY, "18:00", "23:00")
        val now = Instant.parse("2026-12-07T20:00:00Z")
        val state = LocalSpeedCalendarState(schedule, requireNotNull(schedule.windowAt(now)))
        assertEquals(normal, state.effective(normal, now))
        assertEquals(normal, state.effective(normal, Instant.parse("2026-12-07T23:00:00Z")))
        assertEquals(caps, state.effective(normal, Instant.parse("2026-12-14T20:00:00Z")))
        assertEquals(normal, LocalSpeedCalendarState().effective(normal, now))
    }

    @Test fun unconfirmedScheduledWriteIsOnlyReadBackBeforeExplicitRetry() {
        val enforcement = LocalSpeedCalendarEnforcement()
        var observed = normal
        var sends = 0
        fun read() = observed
        fun refuse(@Suppress("UNUSED_PARAMETER") requested: LocalRateLimits): LocalRateLimits { sends++; return observed }
        assertFalse(enforcement.reconcile(caps, read = ::read, apply = ::refuse))
        assertFalse(enforcement.reconcile(caps, read = ::read, apply = ::refuse))
        assertEquals(1, sends)
        observed = caps
        assertTrue(enforcement.reconcile(caps, read = ::read, apply = ::refuse))
        assertEquals(1, sends)
        assertFalse(enforcement.reconcile(normal, read = ::read, apply = ::refuse))
        assertTrue(enforcement.reconcile(normal, explicit = true, read = ::read) { ++sends; it })
        assertEquals(3, sends)
    }
}
