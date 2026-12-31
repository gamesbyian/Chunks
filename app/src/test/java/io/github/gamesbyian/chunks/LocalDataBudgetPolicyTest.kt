package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalDataBudgetPolicy.PayloadObservation
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalDataBudgetPolicyTest {
    private val zone = ZoneId.of("Europe/London")
    private fun at(y: Int, m: Int, d: Int, h: Int = 12) = LocalDate.of(y, m, d).atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
    private fun t(hash: String, down: Long, up: Long = 0, added: Long? = null, stopped: Boolean = false,
        state: LocalTransferState = LocalTransferState.DOWNLOADING) =
        LocalTransferStatus(hash, "n", state, stopped, 0, 100, 0, down, up, 0, "/x", null, addedAtEpochMillis = added, nativeReviewToken = "generation-$hash")
    private val on = LocalDataBudgetPolicy.Settings(enabled = true, limitBytes = 1_000, meteredOnly = false)

    @Test fun reviewedPauseTargetsRetainOrderAndRejectDuplicateNativeLocators() {
        val first = t("a", 0)
        val second = t("b", 0)
        val unboundSameLocator = second.copy(identityUnresolved = true, nativeReviewToken = "another generation")
        val unbound = t("c", 0).copy(nativeReviewToken = "")
        val ordered = listOf(second.pauseJournalKey(), first.pauseJournalKey(), second.pauseJournalKey())
        assertEquals(listOf(second, first), reviewedPauseTargets(listOf(first, second), ordered))
        assertEquals(listOf(first), reviewedPauseTargets(listOf(first, second, unboundSameLocator), ordered))
        assertTrue(reviewedPauseTargets(listOf(first, first, unbound),
            listOf(first.pauseJournalKey(), unbound.pauseJournalKey())).isEmpty())
    }

    @Test fun oneDirectionCanResetWhileTheOtherContinues() {
        val now = at(2026, 12, 4)
        val start = LocalDataBudgetPolicy.account(on, null, PayloadObservation.read(listOf(t("a", 500, 800))), now, true, zone)
        val reset = LocalDataBudgetPolicy.account(on, start, PayloadObservation.read(listOf(t("a", 10, 810))), now + 1, true, zone)
        assertEquals(20L, reset.usedBytes)
        val second = LocalDataBudgetPolicy.account(on, reset, PayloadObservation.read(listOf(t("a", 1000, 5))), now + 2, true, zone)
        assertEquals(1015L, second.usedBytes)
    }

    @Test fun unknownOrOverflowingReadNeverTurnsHistoryIntoNewTraffic() {
        val now = at(2026, 12, 4)
        val badReadings = listOf(listOf(t("a", -1, 500)), listOf(t("a", 500, -1)),
            listOf(t("a", Long.MAX_VALUE, 1)), listOf(t("a", 100), t("a", 200), t("a", 300)))
        for (reading in badReadings) {
            val gap = LocalDataBudgetPolicy.account(on, null, PayloadObservation.read(reading), now, true, zone)
            val base = LocalDataBudgetPolicy.account(on, gap, PayloadObservation.read(listOf(t("a", 9000, 2000))), now + 1, true, zone)
            assertTrue(base.incomplete)
            assertEquals(0L, base.usedBytes)
            val next = LocalDataBudgetPolicy.account(on, base, PayloadObservation.read(listOf(t("a", 9001, 2001))), now + 2, true, zone)
            assertEquals(2L, next.usedBytes)
        }
    }

    @Test fun periodsStartAtLocalMidnightOnTheResetDay() {
        assertEquals(LocalDate.of(2026, 11, 15).atStartOfDay(zone).toInstant().toEpochMilli(),
            LocalDataBudgetPolicy.periodStart(at(2026, 12, 14), 15, zone))
        assertEquals(LocalDate.of(2026, 12, 15).atStartOfDay(zone).toInstant().toEpochMilli(),
            LocalDataBudgetPolicy.periodStart(at(2026, 12, 15, 0), 15, zone))
        assertEquals(LocalDate.of(2027, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli(),
            LocalDataBudgetPolicy.nextReset(LocalDataBudgetPolicy.periodStart(at(2026, 12, 31), 1, zone), zone))
    }

    @Test fun deltasAreCountedHistoryIsNotAndANewPeriodStartsAtZero() {
        val now = at(2026, 12, 4)
        val first = LocalDataBudgetPolicy.account(on, null, PayloadObservation.read(listOf(t("a", 5_000, 2_000))), now, null, zone)
        assertEquals("history before counting is the baseline", 0L, first.usedBytes)
        val second = LocalDataBudgetPolicy.account(on, first, PayloadObservation.read(listOf(t("a", 5_300, 2_100),
            t("b", 400, added = now + 500), t("c", 9_000, added = now - 60_000))), now + 1_000, null, zone)
        assertEquals("a's delta plus b added since; c was older", 400L + 400L, second.usedBytes)
        val readded = LocalDataBudgetPolicy.account(on, second, PayloadObservation.read(listOf(t("a", 50))), now + 2_000, null, zone)
        assertEquals("a lower counter is a re-added transfer and counts its new value", 850L, readded.usedBytes)
        val next = LocalDataBudgetPolicy.account(on, readded, PayloadObservation.read(listOf(t("a", 80))), at(2027, 1, 2), null, zone)
        assertEquals(30L, next.usedBytes)
        assertEquals(next.periodStartMillis, next.countingSinceMillis)
        assertTrue(first.countingSinceMillis > first.periodStartMillis)
    }

    @Test fun meteredOnlyCountsMeteredAndUnknownAndHoldsOnlyOnMetered() {
        val metered = on.copy(meteredOnly = true)
        val now = at(2026, 12, 4)
        val base = LocalDataBudgetPolicy.account(metered, null, PayloadObservation.read(listOf(t("a", 0))), now, true, zone)
        val wifi = LocalDataBudgetPolicy.account(metered, base, PayloadObservation.read(listOf(t("a", 600))), now + 1, false, zone)
        assertEquals(0L, wifi.usedBytes)
        val unknown = LocalDataBudgetPolicy.account(metered, wifi, PayloadObservation.read(listOf(t("a", 1_200))), now + 2, null, zone)
        assertEquals("unknown is counted", 600L, unknown.usedBytes)
        val over = unknown.copy(usedBytes = 2_000)
        assertTrue(LocalDataBudgetPolicy.plan(metered, over, emptyMap(), listOf(t("a", 0)), false).hold.isEmpty())
        assertEquals(listOf("a"), LocalDataBudgetPolicy.plan(metered, over, emptyMap(), listOf(t("a", 0)), true).hold)
        assertEquals("all networks holds on any network", listOf("a"),
            LocalDataBudgetPolicy.plan(on, over, emptyMap(), listOf(t("a", 0)), false).hold)
    }

    @Test fun holdsOnlyRunningPayloadTransfersAndKeepsOverrides() {
        val over = LocalDataBudgetPolicy.Usage(0, 5_000, emptyMap(), null, 0)
        val observed = listOf(t("run", 0), t("seed", 0, state = LocalTransferState.SEEDING), t("stopped", 0, stopped = true),
            t("check", 0, state = LocalTransferState.CHECKING), t("over", 0), t("held", 0, stopped = true))
        val plan = LocalDataBudgetPolicy.plan(on, over,
            mapOf("over" to LocalDataBudgetPolicy.Mark.OVERRIDE, "held" to LocalDataBudgetPolicy.Mark.ATTEMPT, "gone" to LocalDataBudgetPolicy.Mark.HELD),
            observed, null)
        assertEquals(listOf("run", "seed"), plan.hold)
        assertEquals(mapOf("over" to LocalDataBudgetPolicy.Mark.OVERRIDE, "held" to LocalDataBudgetPolicy.Mark.HELD), plan.marks)
        assertTrue("off holds nothing", LocalDataBudgetPolicy.plan(on.copy(enabled = false), over, emptyMap(), observed, null).hold.isEmpty())
        assertTrue("under the limit holds nothing",
            LocalDataBudgetPolicy.plan(on, over.copy(usedBytes = 999), emptyMap(), observed, null).hold.isEmpty())
    }

    private class Journal(val settings: LocalDataBudgetPolicy.Settings, val failWrites: Boolean) : LocalDataBudgetJournal {
        var usage: LocalDataBudgetPolicy.Usage? = LocalDataBudgetPolicy.Usage(0, 0, emptyMap(), null, 0)
        var marks: Map<String, LocalDataBudgetPolicy.Mark> = emptyMap()
        override fun read() = LocalDataBudgetStore.State(settings, usage, marks)
        override fun writeIfCurrent(expected: LocalDataBudgetStore.State, usage: LocalDataBudgetPolicy.Usage?,
            marks: Map<String, LocalDataBudgetPolicy.Mark>): Boolean {
            if (failWrites || read() != expected) return false
            this.usage = usage; this.marks = marks; return true
        }
    }

    @Test fun fastNetworkChangesPreserveObservedMeteredBytesAndExcludeObservedUnmeteredBytes() {
        val now = at(2026, 12, 4)
        val period = LocalDataBudgetPolicy.periodStart(now, 1, zone)
        val initial = LocalDataBudgetPolicy.Usage(period, 0, mapOf("a" to 100L), now, period)
        val metered = Journal(on.copy(meteredOnly = true), failWrites = false).also { it.usage = initial }
        val allNetworks = Journal(on, failWrites = false).also { it.usage = initial }
        val samples = listOf(500L to false, 550L to true, 1000L to false, 1300L to false, 1315L to true)
        val cannotPause = LocalDataBudget.Port { error("This reading is below the limit or confirmed unmetered") }
        samples.forEachIndexed { index, (counter, network) ->
            LocalDataBudget.tick(metered, cannotPause, listOf(t("a", counter)), now + index + 1, { network }, zone)
        }
        assertEquals(65L, metered.usage?.usedBytes)
        assertEquals(1315L, metered.usage?.counters?.get("a"))
        assertTrue(metered.marks.isEmpty())
        val recent = LocalDataBudget.tick(allNetworks, cannotPause, listOf(t("a", 550L)), now + 1,
            { error("The all-networks budget does not need metering") }, zone)
        assertEquals(450L, recent.usage?.usedBytes)
        assertEquals(initial, allNetworks.usage)
    }

    @Test fun freshMeteringAndTheCurrentBillingPeriodGateThePendingPause() {
        val now = at(2026, 12, 4)
        val period = LocalDataBudgetPolicy.periodStart(now, 1, zone)
        val journal = Journal(on.copy(meteredOnly = true), failWrites = false)
        journal.usage = LocalDataBudgetPolicy.Usage(period, 5000, emptyMap(), now, period)
        val transfer = t("a", 5000)
        assertFalse(LocalDataBudget.mayPause(journal, transfer, now, true, zone))
        journal.marks = mapOf(transfer.infoHash to LocalDataBudgetPolicy.Mark.ATTEMPT)
        assertTrue(LocalDataBudget.mayPause(journal, transfer, now, true, zone))
        assertFalse(LocalDataBudget.mayPause(journal, transfer, now, false, zone))
        assertFalse(LocalDataBudget.mayPause(journal, transfer, now, null, zone))
        assertFalse(LocalDataBudget.mayPause(journal, transfer, at(2027, 1, 1), true, zone))
    }

    @Test fun aPauseIsSentOnlyAfterItsMarkIsDurableAndAnUncertainOneIsNeverResent() {
        val now = at(2026, 12, 4)
        val sent = ArrayList<String>()
        val uncertain = object : LocalDataBudget.Port {
            override fun pause(reviewed: LocalTransferStatus): io.github.gamesbyian.chunks.engine.LocalCommandOutcome {
                assertEquals("generation-a", reviewed.nativeReviewToken)
                sent += reviewed.infoHash
                return io.github.gamesbyian.chunks.engine.LocalCommandOutcome.UNCERTAIN
            }
        }
        val period = LocalDataBudgetPolicy.periodStart(now, 1, zone)
        val seeded = { j: Journal -> j.usage = LocalDataBudgetPolicy.Usage(period, 0, mapOf("a" to 0L), now - 1, period); j }
        val broken = seeded(Journal(on, failWrites = true))
        LocalDataBudget.tick(broken, uncertain, listOf(t("a", 5_000)), now, { null }, zone)
        assertTrue("an unsavable mark sends nothing", sent.isEmpty())
        val ok = seeded(Journal(on, failWrites = false))
        LocalDataBudget.tick(ok, uncertain, listOf(t("a", 5_000)), now, { null }, zone)
        assertEquals(listOf("a"), sent)
        assertEquals(LocalDataBudgetPolicy.Mark.ATTEMPT, ok.marks["a"])
        repeat(3) { LocalDataBudget.tick(ok, uncertain, listOf(t("a", 6_000, stopped = true)), now + 1_000, { null }, zone) }
        assertEquals("uncertain is never resent", 1, sent.size)
        assertEquals(LocalDataBudgetPolicy.Mark.HELD, ok.marks["a"])
    }
}
