package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp")
// The panel has no scroll of its own (Options scrolls it), so a short default window would clip its lower controls.
class LocalDataBudgetOptionsTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val prefs get() = context.getSharedPreferences(LocalDataBudgetStore.PREFS, 0)

    @Before fun clean() { prefs.edit().clear().commit() }
    @Test fun rollingWarningExpiresUtcDaysAndRetainsItsOwnBaselineAcrossReopen() {
        val day = LocalRollingBudget.DAY
        val start = Instant.parse("2026-12-31T23:59:00Z").toEpochMilli()
        fun row(n: Long) = io.github.gamesbyian.chunks.engine.LocalTransferStatus("abc", "n",
            io.github.gamesbyian.chunks.engine.LocalTransferState.DOWNLOADING, false, 0, 100,
            0, n, n, 0, "/x", null, nativeReviewToken = "generation")
        val settings = LocalRollingBudget.Settings(enabled = true, metered = false)
        LocalRollingBudget.save(context, settings.copy(enabled = false))
        LocalRollingBudget.save(context, settings)
        LocalRollingBudget.tick(context, start, { LocalDataBudgetPolicy.PayloadObservation.read(listOf(row(90))) })
        LocalRollingBudget.tick(context, start + 30_000, { LocalDataBudgetPolicy.PayloadObservation.read(listOf(row(100))) })
        LocalRollingBudget.tick(context, start + 60_000, { LocalDataBudgetPolicy.PayloadObservation.read(listOf(row(120))) })
        val history = requireNotNull(LocalRollingBudget.read(context).second)
        assertEquals(60L, history.total(start + 6 * day, 7))
        assertEquals(40L, history.total(start + 7 * day, 7))
        assertNull(history.total(start + 8 * day, 7))
        assertNull(history.total(start, 7))
        assertEquals(60L, history.total(start + 8 * day, 14))
        LocalRollingBudget.save(context, settings.copy(metered = true))
        assertNull(LocalRollingBudget.read(context).second)
        assertFalse(LocalDataBudgetStore(context).read().settings.enabled)
        LocalRollingBudget.save(context, settings.copy(enabled = false))
    }


    private fun enabledLimitSwitch() = (hasTestTag("chunks.options.data_budget") and isEnabled()).also { ready ->
        rule.waitUntil(5_000) { rule.onAllNodes(ready).fetchSemanticsNodes().size == 1 }
    }

    @Test fun rollingWarningReadsSettingsIndependentlyAndRejectsAStaleReviewedEdit() {
        val prefs = context.getSharedPreferences("local_rolling_warning", 0)
        assertTrue(prefs.edit().clear().commit())
        val original = LocalRollingBudget.Settings(enabled = true, metered = false)
        assertTrue(LocalRollingBudget.save(context, original))
        LocalRollingBudget.tick(context, 1_000, { LocalDataBudgetPolicy.PayloadObservation.read(emptyList()) })
        val first = requireNotNull(LocalRollingBudget.read(context).second)
        assertTrue(first === LocalRollingBudget.read(context).second)
        val second = first.copy(lastGap = 0)
        assertTrue(prefs.edit().putString("history", second.encode()).commit())
        assertEquals(second, LocalRollingBudget.read(context).second)
        assertTrue(LocalRollingBudget.update(context) { it.copy(days = 14) })
        assertFalse(LocalRollingBudget.saveReviewed(context, original, original.copy(enabled = false)))
        assertTrue(prefs.edit().putString("history", "{broken").commit())
        val reviewed = LocalRollingBudget.readSettings(context)
        assertEquals(14, reviewed.days)
        assertTrue(LocalRollingBudget.saveReviewed(context, reviewed, reviewed.copy(enabled = false)))
        assertNull(LocalRollingBudget.read(context).second)
    }

    @Test fun exactUsageReportKeepsTimesAndBytesWithoutTheJournalKeys() {
        val zone = ZoneId.of("America/New_York")
        val begin = Instant.parse("2026-12-08T12:12:00.050Z").toEpochMilli()
        val sample = Instant.parse("2026-12-08T12:34:56.789Z").toEpochMilli()
        val start = LocalDataBudgetPolicy.periodStart(sample, 1, zone)
        val usage = LocalDataBudgetPolicy.Usage(start, 1234567L, mapOf("a".repeat(40) to 1234567L), sample, begin)
        val state = LocalDataBudgetStore.State(LocalDataBudgetPolicy.Settings(enabled = true), usage,
            mapOf("a".repeat(40) to LocalDataBudgetPolicy.Mark.HELD))
        assertEquals("Local monthly data usage\nRecorded payload · 1234567 bytes\nMonthly limit · 5368709120 bytes\n" +
            "Scope · Android metered and unknown-metering readings\nCounting began · 2026-12-08T12:12:00.050Z\n" +
            "Last reading · 2026-12-08T12:34:56.789Z\nNext reset · 2027-01-01T00:00-05:00 (America/New_York)",
            LocalDataBudgetText.exactUsage(state, zone))
        assertNull(LocalDataBudgetText.exactUsage(state.copy(settings = state.settings.copy(enabled = false)), zone))
    }

    @Test fun earlyWarningUsesOnlySamplesFromTheCurrentAccountingPeriod() {
        val zone = ZoneId.of("America/New_York")
        val now = Instant.parse("2026-12-08T12:35:00Z").toEpochMilli()
        val start = LocalDataBudgetPolicy.periodStart(now, 1, zone)
        val limit = LocalDataBudgetPolicy.GIB
        val threshold = limit - limit / 5
        val usage = LocalDataBudgetPolicy.Usage(start, threshold, emptyMap(), now - 1, start)
        val settings = LocalDataBudgetPolicy.Settings(enabled = true, limitBytes = limit)
        fun shows(sample: LocalDataBudgetPolicy.Usage? = usage, saved: LocalDataBudgetPolicy.Settings = settings) =
            LocalDataBudgetText.approachingLimit(LocalDataBudgetStore.State(saved, sample, emptyMap()), now, zone)
        assertTrue(shows())
        assertFalse(shows(usage.copy(usedBytes = threshold - 1)))
        assertFalse(shows(usage.copy(usedBytes = limit)))
        assertFalse(shows(usage.copy(periodStartMillis = start - 1)))
        assertFalse(shows(usage.copy(lastObservedMillis = null)))
        assertFalse(shows(usage.copy(lastObservedMillis = now + 1)))
        assertFalse(shows(saved = settings.copy(enabled = false)))
        assertFalse(shows(saved = settings.copy(resetDay = 5)))
        assertFalse(shows(null))
    }

    @Test fun offByDefaultEnablingStartsAFreshCountAndUnreadableMeansOff() {
        val store = LocalDataBudgetStore(context)
        assertFalse("no limit without consent", store.read().settings.enabled)
        assertTrue(store.updateSettings { it.copy(enabled = true) })
        val usage = LocalDataBudgetPolicy.Usage(1, 42, mapOf("a".repeat(40) to 7L), 2, 1)
        assertTrue(store.writeIfCurrent(store.read(), usage, mapOf("a".repeat(40) to LocalDataBudgetPolicy.Mark.HELD)))
        val back = LocalDataBudgetStore(context).read()
        assertEquals(usage, back.usage)
        assertEquals(1, back.held)
        val opened = store.read()
        val reopened = store.read()
        assertSame(opened.usage, reopened.usage)
        assertTrue(prefs.edit().putString("usage", "{not json").commit())
        assertFalse(store.read().settings.enabled)
        assertTrue(store.updateSettings { it.copy(enabled = false) })
        assertTrue(store.updateSettings { it.copy(enabled = true) })
        assertTrue(store.writeIfCurrent(store.read(), usage, back.marks))
        // Off then on again: bytes from the gap are unknown, so the count restarts.
        val written = store.read()
        val otherWriter = LocalDataBudgetStore(context)
        assertTrue(otherWriter.updateSettings { it.copy(enabled = false) })
        assertTrue(otherWriter.updateSettings { it.copy(enabled = true) })
        assertEquals(back.settings, otherWriter.read().settings)
        assertFalse("an in-flight settlement cannot restore usage after reset",
            store.writeIfCurrent(written, usage.copy(usedBytes = 84), back.marks))
        assertNull(otherWriter.read().usage)
        assertTrue(otherWriter.updateSettings { it.copy(resetDay = 2) })
        assertFalse(store.updateSettings { proposed -> written.settings.takeIf { proposed == written.settings } })
        assertEquals(2, store.read().settings.resetDay)
        prefs.edit().putString("marks", "{not json").commit()
        assertFalse("an unreadable journal never starts new holds", LocalDataBudgetStore(context).read().settings.enabled)
    }

    @Test fun switchLimitCountingAndResetDayAreAccessibleAndSaved() {
        rule.setContent { LocalDataBudgetOptions() }
        rule.onNode(enabledLimitSwitch()).assertIsOff().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { LocalDataBudgetStore(context).read().settings.enabled }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.options.data_budget.limit").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("chunks.options.data_budget").assertIsOn()
        rule.onNodeWithText("10.0 GiB").performClick()
        rule.waitUntil(5_000) { LocalDataBudgetStore(context).read().settings.limitBytes == 10 * LocalDataBudgetPolicy.GIB }
        rule.onNodeWithTag("chunks.options.data_budget.all").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { !LocalDataBudgetStore(context).read().settings.meteredOnly }
        rule.onNodeWithContentDescription("Earlier reset day").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Later reset day").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { LocalDataBudgetStore(context).read().settings.resetDay == 2 }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Resets on day 2 of each month", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("chunks.options.data_budget.reset_day", useUnmergedTree = true).assertTextEquals("Resets on day 2 of each month")
        rule.onNodeWithText("Counting starts with the next status check", substring = true).assertExists()
    }

    @Test fun aTapChangesTheStoredSettingsNeverAStaleCopyOfThem() {
        rule.setContent { LocalDataBudgetOptions() }
        rule.onNode(enabledLimitSwitch()).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.options.data_budget.all").fetchSemanticsNodes().isNotEmpty() }
        // Another writer changes the limit; the panel has not reread it yet when the next tap lands.
        val store = LocalDataBudgetStore(context)
        assertTrue(store.updateSettings { it.copy(limitBytes = 10 * LocalDataBudgetPolicy.GIB) })
        rule.onNodeWithTag("chunks.options.data_budget.all").performClick()
        rule.waitUntil(5_000) { !LocalDataBudgetStore(context).read().settings.meteredOnly }
        val saved = LocalDataBudgetStore(context).read().settings
        assertEquals("the other writer's limit survives the tap", 10 * LocalDataBudgetPolicy.GIB, saved.limitBytes)
        assertTrue(saved.enabled)
    }

    @Test fun heldTransfersAreReportedWithoutPromisingAResume() {
        val store = LocalDataBudgetStore(context)
        store.updateSettings { it.copy(enabled = true, limitBytes = LocalDataBudgetPolicy.GIB) }
        store.writeIfCurrent(store.read(), LocalDataBudgetPolicy.Usage(0, 2 * LocalDataBudgetPolicy.GIB, emptyMap(), 1, 0),
            mapOf("a".repeat(40) to LocalDataBudgetPolicy.Mark.HELD, "b".repeat(40) to LocalDataBudgetPolicy.Mark.ATTEMPT))
        rule.setContent { LocalDataBudgetOptions() }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.options.data_budget.status").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("1 transfer is paused for the data limit", substring = true).assertExists()
        rule.onNodeWithText("1 data-limit pause request is unconfirmed", substring = true).assertExists()
        rule.onNodeWithText("Chunks will not resume them by itself", substring = true).assertExists()
        rule.onNodeWithText("Used 2.0 GiB of 1.0 GiB", substring = true).assertExists()
    }
}
