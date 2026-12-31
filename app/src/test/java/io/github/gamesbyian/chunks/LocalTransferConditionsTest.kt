package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

class LocalTransferConditionsTest {
    @Test fun conditionsUseCurrentAndroidFactsAndTheExactBatteryThreshold() {
        val selected = LocalTransferConditions(true, true, true, 25)
        assertTrue(selected.unmet(DeviceTransferConditions(true, true, true, 25)).isEmpty())
        assertTrue(selected.permits(DeviceTransferConditions(true, true, true, 25)))
        assertFalse(selected.permits(DeviceTransferConditions(true, false, true, 24)))
        assertFalse(selected.permits(DeviceTransferConditions(null, null, null, null)))
        assertEquals(listOf("an unmetered connection", "battery at 25% or higher"),
            selected.unmet(DeviceTransferConditions(true, false, true, 24)))
        assertEquals(listOf("Wi-Fi", "an unmetered connection", "charging", "battery at 25% or higher"),
            selected.unmet(DeviceTransferConditions(null, null, null, null)))
        assertTrue(LocalTransferConditions().unmet(DeviceTransferConditions(null, null, null, null)).isEmpty())
        assertTrue(LocalTransferConditions().permits(DeviceTransferConditions(null, null, null, null)))
    }

    @Test fun detailsDistinguishesAnUnmetConditionFromAnUnavailableAndroidFact() {
        val now = Instant.parse("2026-12-08T09:00:00Z")
        val saved = LocalTransferConditions(requireWifi = true, requireCharging = true, minimumBatteryPercent = 50)
        val observed = DeviceTransferConditions(wifi = null, unmetered = false, charging = false, batteryPercent = 50)
        assertEquals(listOf("Wi-Fi", "charging"), saved.unmet(observed, now))
        assertEquals(listOf(null, false, true), saved.checks(observed, now).map { it.meets })
        val lines = localStartConditionReport(saved, observed, now).lines()
        assertTrue("Wi-Fi · Android report unavailable" in lines)
        assertTrue("Charging · Unmet" in lines)
        assertTrue("Battery at 50% or higher · Met · 50%" in lines)
        assertEquals("Local start conditions are off.", localStartConditionReport(LocalTransferConditions(), observed, now))
    }

    @Test fun detailsReportsTheNextExactOpeningOrClosingWithItsOffset() {
        val window = LocalActivityWindow(ZoneId.of("America/New_York"), setOf(DayOfWeek.MONDAY),
            LocalTime.of(18, 30), LocalTime.of(19, 15))
        val saved = LocalTransferConditions(activityWindow = window)
        val observed = DeviceTransferConditions(null, null, null, null)
        val waiting = localStartConditionReport(saved, observed, Instant.parse("2026-12-07T23:00:00Z"))
        assertTrue(waiting.contains("Local activity window opens 2026-12-07T18:30-05:00 (America/New_York)."))
        val allowed = localStartConditionReport(saved, observed, Instant.parse("2026-12-07T23:45:00Z"))
        assertTrue(allowed.contains("Local activity window closes 2026-12-07T19:15-05:00 (America/New_York)."))
    }

    @Test fun uncertainPauseIsSentOnceUntilConditionsRecover() {
        val active = job("active", "generation-1")
        val held = active.copy(stopped = true)
        val owner = LocalConditionPauses()
        var sends = 0
        val pause: (LocalTransferStatus) -> LocalCommandOutcome = {
            sends++
            LocalCommandOutcome.UNCERTAIN
        }
        assertEquals(LocalConditionPauses.Receipt(0, 0), owner.observe(listOf(active), { false }, { active }) {
            LocalCommandOutcome.REFUSED
        })
        assertEquals(LocalConditionPauses.Receipt(0, 1), owner.observe(listOf(active), { false }, { active }, pause))
        owner.observe(listOf(active), { false }, { active }, pause)
        owner.observe(listOf(held), { false }, { held }, pause)
        owner.observe(listOf(active), { false }, { active }, pause)
        assertEquals(1, sends)
        owner.observe(listOf(active), { true }, { active }, pause)
        owner.observe(listOf(active), { false }, { active }, pause)
        assertEquals(2, sends)
    }

    @Test fun freshExactGenerationAndUnmetConditionAreRequiredBeforePause() {
        val active = job("active", "generation-1")
        val owner = LocalConditionPauses()
        val pause: (LocalTransferStatus) -> LocalCommandOutcome = {
            throw AssertionError("Pause must be refused before dispatch")
        }
        owner.observe(listOf(active), { false }, { active.copy(nativeReviewToken = "replacement") }, pause)
        owner.observe(listOf(active), { false }, { active.copy(stopped = true) }, pause)
        owner.observe(listOf(active.copy(stopsAfterCheck = true)), { false }, { active }, pause)
        var evaluation = 0
        owner.observe(listOf(active), { evaluation++ > 0 }, { active }, pause)
        owner.observe(listOf(active), { null }, { active }, pause)
    }

    @Test fun weeklyWindowUsesItsSavedZoneAndStartingWeekday() {
        val window = LocalActivityWindow(ZoneId.of("America/New_York"), setOf(DayOfWeek.MONDAY),
            LocalTime.of(22, 0), LocalTime.of(6, 0))
        val policy = LocalTransferConditions(activityWindow = window)
        val unknown = DeviceTransferConditions(null, null, null, null)
        assertTrue(policy.enabled)
        assertTrue(policy.unmet(unknown, Instant.parse("2026-12-08T03:00:00Z")).isEmpty())
        assertTrue(policy.unmet(unknown, Instant.parse("2026-12-08T10:59:59Z")).isEmpty())
        assertEquals(listOf("the Local activity window"), policy.unmet(unknown, Instant.parse("2026-12-08T11:00:00Z")))
        assertTrue(policy.permits(unknown, Instant.parse("2026-12-08T10:59:59Z")))
        assertFalse(policy.permits(unknown, Instant.parse("2026-12-08T11:00:00Z")))
        assertFalse(window.allows(Instant.parse("2026-12-09T03:00:00Z")))
    }

    @Test fun activityWindowsKeepSharedGapAndOverlapSemantics() {
        val timeZone = ZoneId.of("America/New_York")
        val day = setOf(DayOfWeek.SUNDAY)
        val gap = LocalActivityWindow(timeZone, day, LocalTime.of(2, 15), LocalTime.of(2, 45))
        assertFalse(gap.allows(Instant.parse("2026-03-08T07:14:59Z")))
        assertTrue(gap.allows(Instant.parse("2026-03-08T07:15:00Z")))
        assertFalse(gap.allows(Instant.parse("2026-03-08T07:45:00Z")))
        val overlap = gap.copy(start = LocalTime.of(1, 15), end = LocalTime.of(1, 45))
        assertTrue(overlap.allows(Instant.parse("2026-11-01T05:30:00Z")))
        assertTrue(overlap.allows(Instant.parse("2026-11-01T06:30:00Z")))
        assertFalse(overlap.allows(Instant.parse("2026-11-01T06:45:00Z")))
    }

    @Test fun nextWindowBoundaryUsesTheActualGapAndBothOccurrencesOfTheOverlap() {
        val zone = ZoneId.of("America/New_York")
        val window = LocalActivityWindow(zone, setOf(DayOfWeek.SUNDAY), LocalTime.of(2, 15), LocalTime.of(2, 45))
        fun assertBoundary(policy: LocalActivityWindow, current: String, next: String, opens: Boolean) {
            val now = Instant.parse(current)
            val boundary = requireNotNull(policy.nextBoundary(now))
            assertEquals(LocalActivityWindow.Boundary(Instant.parse(next), opens), boundary)
            assertEquals(!opens, policy.allows(boundary.at.minusNanos(1)))
            assertEquals(opens, policy.allows(boundary.at))
        }
        assertBoundary(window, "2026-03-08T06:00:00Z", "2026-03-08T07:15:00Z", opens = true)
        assertBoundary(window, "2026-03-08T07:15:00Z", "2026-03-08T07:45:00Z", opens = false)
        val squeezed = window.copy(start = LocalTime.of(2, 45), end = LocalTime.of(3, 15))
        assertBoundary(squeezed, "2026-03-08T06:00:00Z", "2026-03-15T06:45:00Z", opens = true)
        val daily = window.copy(days = DayOfWeek.entries.toSet(), start = LocalTime.of(1, 45), end = LocalTime.of(1, 30))
        assertBoundary(daily, "2026-11-01T05:00:00Z", "2026-11-02T06:30:00Z", opens = false)
        assertBoundary(daily, "2026-11-02T06:30:00Z", "2026-11-02T06:45:00Z", opens = true)
    }

    private fun job(hash: String, generation: String) = LocalTransferStatus(
        infoHash = hash, name = "Fixture", state = LocalTransferState.DOWNLOADING, stopped = false,
        progressPpm = 123, wantedBytes = 10_000, doneBytes = 50, payloadDownloadedBytes = 50,
        payloadUploadedBytes = 0, peers = 1, savePath = "/fixture", error = null, nativeReviewToken = generation
    )
}
