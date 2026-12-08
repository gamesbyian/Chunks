package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalBudgetWarningTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun readsTheExactThresholdAndClearsThePreviousPeriodWarning() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val store = LocalDataBudgetStore(context)
        assertTrue(!store.read().settings.enabled)
        val limit = LocalDataBudgetPolicy.GIB
        val threshold = limit - limit / 5
        val settings = LocalDataBudgetPolicy.Settings(enabled = true, limitBytes = limit)
        assertTrue(store.setSettings(settings))
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val start = LocalDataBudgetPolicy.periodStart(now, settings.resetDay, zone)
        val priorStart = Instant.ofEpochMilli(start).atZone(zone).minusMonths(1).toInstant().toEpochMilli()
        val warning = hasText("Recorded usage for this period is at least 80% of the data limit.")
        val sample = LocalDataBudgetPolicy.Usage(start, threshold - 1, emptyMap(), now, start)
        fun record(value: LocalDataBudgetPolicy.Usage) = assertTrue(store.writeIfCurrent(store.read(), value, emptyMap()))
        fun count() = rule.onAllNodes(warning).fetchSemanticsNodes().size
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        try {
            record(sample)
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LocalDataBudgetOptions() }
                }
            }
            rule.waitUntil(15_000) {
                rule.onAllNodes(hasText("Review exact data usage")).fetchSemanticsNodes().size == 1
            }
            assertEquals(0, count())
            record(sample.copy(usedBytes = threshold))
            rule.waitUntil(15_000) { count() == 1 }
            press("Review exact data usage")
            val shown = rule.onNode(hasText("Local monthly data usage", substring = true))
                .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertTrue("Recorded payload · $threshold bytes" in shown.lines())
            assertTrue("Recorded usage was at least 80% of the data limit." in shown.lines())
            rule.waitUntil(15_000) {
                if (!rule.activity.hasWindowFocus() && listOf(
                        "Pixel Launcher isn't responding", "Messages isn't responding"
                    ).any { device.findObject(By.text(it)) != null }) {
                    device.findObject(By.text("Wait"))?.click()
                }
                rule.activity.hasWindowFocus()
            }
            press("Copy recorded data usage")
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == shown }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertEquals(0, store.read().held)
            assertEquals(0, store.read().unconfirmed)
            record(sample.copy(periodStartMillis = priorStart, usedBytes = threshold,
                lastObservedMillis = start - 1, countingSinceMillis = priorStart))
            rule.waitUntil(15_000) { count() == 0 }
            rule.waitUntil(15_000) {
                rule.onAllNodes(hasText("Copy recorded data usage")).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(shown, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals(settings, store.read().settings)
        } finally {
            store.setSettings(settings.copy(enabled = false))
        }
    }
}
