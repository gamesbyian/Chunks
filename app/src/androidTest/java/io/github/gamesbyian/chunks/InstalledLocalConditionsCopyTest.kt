package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalConditionsCopyTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun optionsCopiesOnlySavedConditionsAndReviewsBothWindowTimes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Runs only in the disposable Local conditions copy campaign",
            InstrumentationRegistry.getArguments().getString("chunksLocalConditionsCopy") == "authorized" &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        val store = LocalTransferConditionStore(context)
        val original = store.read()
        val zone = ZoneId.of("America/New_York")
        val next = LocalDate.now(zone).plusDays(2)
        val originalTime = LocalTime.of(22, 15)
        val draftTime = LocalTime.of(21, 45)
        val window = LocalActivityWindow(zone, setOf(next.dayOfWeek), originalTime, LocalTime.of(6, 0))
        val reviewed = LocalTransferConditions(true, true, true, 25, window)
        val display = DateTimeFormatter.ofPattern("EEE, MMM d, uuuu HH:mm XXX")
        fun boundary(time: LocalTime) = "opens ${next.atTime(time).atZone(zone).format(display)} (${zone.id})."
        val expected = listOf("Wi-Fi required", "Unmetered connection required", "Charging required",
            "Minimum battery · 25%", "Activity window · 22:15–06:00 (${zone.id})",
            next.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())).joinToString("\n")
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun waitFor(label: String) = rule.waitUntil(20_000) {
            rule.mainClock.advanceTimeBy(1_200)
            rule.onAllNodes(hasText(label, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            assertTrue(store.save(original, reviewed))
            assertNull(LocalEngineHolder.current())
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.replaceText(rule, hasSetTextAction() and hasText("Search options"), "transfer conditions",
                    useUnmergedTree = true)
                action("Local transfer pause rules · in Downloads & storage")
                waitFor("Saved schedule ${boundary(originalTime)}")
                val device = UiDevice.getInstance(instrumentation)
                var recovered = false
                rule.waitUntil(15_000) {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
                fun copyAndCheck() {
                    scenario.onActivity {
                        val clipboard = it.getSystemService(ClipboardManager::class.java)
                        clipboard.setPrimaryClip(InformationClipboard.plainTextClip("Unrelated clipboard fixture", true))
                        assertEquals("Unrelated clipboard fixture", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                    }
                    action("Copy saved transfer conditions")
                    rule.waitUntil(10_000) {
                        var copied = false
                        scenario.onActivity {
                            val clipboard = it.getSystemService(ClipboardManager::class.java)
                            copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected &&
                                clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
                        }
                        copied
                    }
                }
                copyAndCheck()
                LazyComposeActions.replaceText(rule, hasSetTextAction() and hasText("Activity starts (HH:mm)"), draftTime.toString(),
                    useUnmergedTree = true)
                action("Review transfer conditions")
                waitFor("If applied, the schedule ${boundary(draftTime)}")
                copyAndCheck()
                action("Cancel")
                assertEquals(reviewed, store.read())
                assertNull(LocalEngineHolder.current())
            }
        } finally {
            store.save(store.read(), original)
        }
    }
}
