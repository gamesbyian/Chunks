package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalSpeedCalendar
import io.github.gamesbyian.chunks.LocalSpeedCalendarEnforcement
import io.github.gamesbyian.chunks.LocalSpeedCalendarState
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSpeedCalendarEngineTest {
    @Test fun realLibtorrentReadsBackWindowOverrideAndRestoredNormalLimits() {
        DesktopLibtorrent.ensureLoaded()
        val normal = LocalRateLimits(256 * 1024, 128 * 1024)
        val scheduled = LocalRateLimits(48 * 1024, 24 * 1024)
        val calendar = LocalSpeedCalendar(true, "Low traffic", ZoneOffset.UTC, setOf(DayOfWeek.MONDAY),
            LocalTime.of(20, 0), LocalTime.of(22, 0), scheduled)
        val state = LocalSpeedCalendarState(calendar)
        val active = Instant.parse("2026-12-07T20:30:00Z")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { live ->
            live.start()
            val owner = LocalSpeedCalendarEnforcement()
            fun apply(plan: LocalSpeedCalendarState, whenAt: Instant, expected: LocalRateLimits) {
                assertTrue(owner.reconcile(plan.effective(normal, whenAt), read = live::rateLimits, apply = live::setRateLimits))
                assertEquals(expected, live.rateLimits())
                assertTrue(live.list().isEmpty())
            }
            apply(state, active.minusSeconds(3600), normal)
            apply(state, active, scheduled)
            apply(state.copy(overrideWindow = calendar.windowAt(active)), active, normal)
            apply(state, active, scheduled)
            apply(state, Instant.parse("2026-12-07T22:00:00Z"), normal)
            println("CHUNKS_LOCAL_SPEED_CALENDAR: normal, scheduled and override limits independently read back")
        }
    }
}
