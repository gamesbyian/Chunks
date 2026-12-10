package io.github.gamesbyian.chunks

import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Installed local-first app driven as a keyboard user: a real Tab key event
 * takes the window out of touch mode, as a hardware keyboard does. Opening a
 * Local options tool and coming Back returns keyboard focus to the button
 * that opened it. Navigation only; nothing is created, saved or added.
 */
@RunWith(AndroidJUnit4::class)
class LocalToolFocusReturnInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    // A fresh install opens on the evidence-gated Welcome, not the device pane. The
    // capability under test (keyboard focus returns after leaving an Options tool) only
    // needs the persistent footer's Options root, found by its stable id.
    private fun waitForLocal() = rule.waitUntil(20_000) {
        rule.onAllNodesWithTag(ChunksSemantics.FOOTER_OPTIONS).fetchSemanticsNodes().isNotEmpty()
    }

    private fun keyboardReturn(button: String, paneTitle: String) {
        waitForLocal()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
        val category = when (button) {
            "Seeding rules…" -> io.github.gamesbyian.chunks.OptionsCategory.SEEDING
            "Review ZIP archives…" -> io.github.gamesbyian.chunks.OptionsCategory.DOWNLOADS
            else -> io.github.gamesbyian.chunks.OptionsCategory.ABOUT
        }
        rule.onNodeWithTag(category.tag).performScrollTo().performClick()
        val entry = hasText(button) and hasClickAction()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val scenario = rule.activityRule.scenario
        var recovered = false
        fun awaitWindowFocus() = rule.waitUntil(15_000) {
            var focused = false
            scenario.onActivity { focused = it.hasWindowFocus() }
            if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
            focused
        }
        try {
            awaitWindowFocus()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            rule.waitUntil(5_000) {
                var keyboardMode = false
                scenario.onActivity { keyboardMode = it.hasWindowFocus() && !it.window.decorView.isInTouchMode }
                keyboardMode
            }
            rule.onNode(entry).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            rule.waitUntil(10_000) {
                rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, paneTitle))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNode(hasText("Back") and hasClickAction()).performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            rule.waitUntil(10_000) {
                rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Options"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            awaitWindowFocus()
            rule.waitUntil(10_000) {
                rule.onAllNodes(entry and SemanticsMatcher.expectValue(SemanticsProperties.Focused, true))
                    .fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            val activity = rule.activity
            val tool = if (paneTitle == "ZIP review") "zip" else "seeding"
            val entryComposed = runCatching {
                rule.onAllNodes(entry).fetchSemanticsNodes().isNotEmpty()
            }.getOrNull()
            android.util.Log.i("ChunksFocusWitness",
                "CHUNKS_SAFE_DIAG tool-focus tool=$tool windowFocused=${activity.hasWindowFocus()} " +
                    "touchMode=${activity.window.decorView.isInTouchMode} " +
                    "entryComposed=${entryComposed ?: "unavailable"}")
            runCatching {
                ForegroundFocusWitness.record(
                    if (tool == "zip") ForegroundFocusWitness.Stage.ZIP_KEYBOARD_RETURN
                    else ForegroundFocusWitness.Stage.SEEDING_KEYBOARD_RETURN,
                    device, activity.packageName) { activity.hasWindowFocus() }
            }
            throw timeout
        }
        rule.onNode(entry).assertIsFocused()
    }

    @Test fun keyboardFocusReturnsToSeedingRules() = keyboardReturn("Seeding rules…", "Seeding rules")

    @Test fun keyboardFocusReturnsToZipReview() = keyboardReturn("Review ZIP archives…", "ZIP review")
}
