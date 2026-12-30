package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class LocalSpeedCalendarStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val calendar = LocalSpeedCalendar(true, "Evening café", ZoneId.of("Europe/Paris"),
        setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), LocalTime.of(22, 0), LocalTime.of(5, 30),
        LocalRateLimits(64 * 1024, 32 * 1024))

    @Test fun calendarAndExpiryRoundTripTogetherAndMalformedFileIsPreserved() {
        val store = LocalSpeedCalendarStore.shared(context)
        assertEquals(LocalSpeedCalendarState(), store.read())
        val active = Instant.parse("2026-12-06T01:00:00Z")
        val expected = LocalSpeedCalendarState(calendar, requireNotNull(calendar.windowAt(active)))
        assertTrue(store.save(expected))
        assertEquals(expected, LocalSpeedCalendarStore.shared(context).read())
        val file = File(context.filesDir, "local-speed-calendar.json")
        file.writeText("{invalid")
        assertNull(store.read())
        assertFalse(LocalEngineHolder.saveSpeedCalendar(context, expected, LocalSpeedCalendarState()))
        assertEquals("{invalid", file.readText())
        assertTrue(LocalEngineHolder.saveSpeedCalendar(context, null, LocalSpeedCalendarState()))
        assertEquals(LocalSpeedCalendarState(), store.read())
    }

    @Test fun exactReadsReuseTheCalendarButStillReopenChangedOrRestoredBytes() {
        val store = LocalSpeedCalendarStore.shared(context)
        assertTrue(store.save(LocalSpeedCalendarState(calendar)))
        val first = requireNotNull(store.read())
        assertSame(first, LocalSpeedCalendarStore.shared(context).read())

        val path = File(context.filesDir, "local-speed-calendar.json")
        val original = path.readText()
        val changed = original.replace("Evening café", "Earlier café")
        assertEquals(original.toByteArray().size, changed.toByteArray().size)
        path.writeText(changed)
        assertEquals("Earlier café", store.read()?.calendar?.name)
        path.writeText(changed.dropLast(1))
        assertNull(store.read())
        path.writeText(original)
        assertEquals(first, store.read())
    }

    @Test fun savingFutureCalendarKeepsNormalLimitsAndDoesNotStartTheEngine() {
        val normal = LocalRateLimits(192 * 1024, 16 * 1024)
        assertNull(LocalEngineHolder.current())
        assertTrue(LocalEngineHolder.setRateLimitsPreferred(context, normal))
        val empty = LocalSpeedCalendarState()
        val saved = LocalSpeedCalendarState(calendar)
        assertTrue(LocalEngineHolder.saveSpeedCalendar(context, empty, saved))
        assertFalse(LocalEngineHolder.saveSpeedCalendar(context, empty, LocalSpeedCalendarState()))
        assertEquals(saved, LocalEngineHolder.readSpeedStatus(context).calendar)
        assertEquals(normal, LocalEngineHolder.rateLimitsPreferred(context))
        assertNull(LocalEngineHolder.current())
    }
}
