package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.awaitAppShell
import androidx.compose.ui.test.onNodeWithTag
import io.github.gamesbyian.chunks.ChunksSemantics
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.WindowCompat
import io.github.gamesbyian.chunks.AppTheme
import io.github.gamesbyian.chunks.AppThemePreference
import io.github.gamesbyian.chunks.MainActivity
import org.junit.Before
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every fully visible, enabled text on the production local screen, its Add
 * form and Local options measures at least 4.5:1 against its own rendered
 * background, at 320dp with 200% text. Disabled controls are exempt (WCAG
 * 1.4.3) and skipped by walking each text node's ancestors.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-xxhdpi", fontScale = 2.0f)
class LocalContrastSweepTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()
    private val failures = ArrayList<String>()

    private fun sweep(tag: String) {
        val density = rule.activity.resources.displayMetrics.density
        fun height() = rule.onRoot().fetchSemanticsNode().size.height
        // Recreated and newly opened panes settle their first viewport independently of Compose idleness.
        rule.waitUntil(10_000) { rule.contrastTextNodes(height(), density).size > 3 }
        val h = height()
        val (measured, low) = rule.lowContrastText(tag, h, density)
        failures += low
        assertTrue("$tag measured $measured eligible text nodes", measured > 3)
    }

    /** The same surfaces after choosing Light where the owner would, without a restart. */
    @Test fun lightThemeAppliesAtOnceAndReadsAtAA() {
        rule.onNodeWithContentDescription("Options").performClick()
        rule.onNodeWithTag(io.github.gamesbyian.chunks.OptionsCategory.APPEARANCE.tag).performScrollTo().performClick()
        rule.onNode(hasText("Light")).performScrollTo().performClick()
        rule.waitUntil(5_000) { AppThemePreference.current == AppTheme.LIGHT }
        rule.waitForIdle()
        assertTrue(WindowCompat.getInsetsController(rule.activity.window, rule.activity.window.decorView)
            .isAppearanceLightStatusBars)
        sweep("light-appearance")
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        sweep("light-add")
        rule.activityRule.scenario.recreate()
        rule.awaitAppShell()
        rule.waitForIdle()
        assertTrue("The choice survives recreation", AppThemePreference.current == AppTheme.LIGHT)
        sweep("light-recreated")
        assertTrue("Text below 4.5:1: $failures", failures.isEmpty())
    }

    @Test fun localInventoryAddAndOptionsReadAtAA() {
        // The empty Local inventory arrives from native IO after initial composition.
        rule.waitUntil(10_000) {
            rule.onAllNodesWithTag(ChunksSemantics.WELCOME_HEADING, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodesWithText("No transfers on this device yet.", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
        }
        sweep("local")
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        sweep("add-top")
        io.github.gamesbyian.chunks.LazyComposeActions.replaceText(rule,
            androidx.compose.ui.test.hasTestTag(io.github.gamesbyian.chunks.ChunksSemantics.ADD_SOURCE_FIELD),
            "magnet:?xt=urn:btih:" + "a".repeat(40) + "&dn=Contrast")
        rule.waitForIdle()
        sweep("add-chosen")
        io.github.gamesbyian.chunks.AddFormActions.place(rule)
        rule.onNode(hasText("New subfolder (optional)")).performScrollTo()
        sweep("add-place")
        rule.onNodeWithContentDescription("Options").performClick()
        sweep("options")
        rule.onNodeWithTag(io.github.gamesbyian.chunks.OptionsCategory.SEEDING.tag).performScrollTo().performClick()
        rule.onNode(hasText("Save speed limits")).performScrollTo()
        sweep("options-speed")
        assertTrue("Text below 4.5:1: $failures", failures.isEmpty())
    }
}
