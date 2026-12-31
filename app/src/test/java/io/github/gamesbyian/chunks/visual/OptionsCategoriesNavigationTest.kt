package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.awaitAppShell
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.LazyComposeActions
import io.github.gamesbyian.chunks.OptionsCategory
import org.junit.Before
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Actual app routing and rendering; no provider, engine or preference writes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi", fontScale = 1.0f)
class OptionsCategoriesNavigationTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()

    private fun openOptions() {
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS),
            scrollToTarget = false, allowTransientMissingRoot = true)
    }

    @Test fun indexShowsEveryCategoryAndEveryLocalDestinationReturns() {
        openOptions()
        for (category in OptionsCategory.entries) {
            rule.onNodeWithTag(category.tag).performScrollTo().assertIsDisplayed()
            if (category !in setOf(OptionsCategory.CONNECTIONS, OptionsCategory.ARTWORK)) {
                rule.onNodeWithTag(category.tag).performClick()
                rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).assertIsSelected()
                rule.onNodeWithText("All options").performScrollTo().performClick()
            }
        }
        // The redundant visible "Options" heading is gone (root-header design, 2026-11-15);
        // the index top is its search field, and the root keeps its "Options" pane title.
        rule.onNode(hasSetTextAction() and hasText("Search options")).performScrollTo()
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Options")).assertExists()
        rule.activity.window.decorView.invalidate()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/options-filled-index.png")
        rule.onNodeWithTag(OptionsCategory.ABOUT.tag).performScrollTo()
        rule.activity.window.decorView.invalidate()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/options-filled-index-bottom.png")
    }

    @Test fun settingSearchReturnsToItsQueryAfterVisitingTheCanonicalControl() {
        openOptions()
        rule.onNode(hasSetTextAction() and hasText("Search options")).performTextInput("speed")
        rule.onNodeWithText("Download and upload limits for this device · in Options")
            .performScrollTo().performClick()
        rule.onNodeWithText("Normal limits: unlimited download and upload (default).").assertIsDisplayed()
        rule.onNodeWithText("All options").performScrollTo().performClick()
        rule.onNode(hasSetTextAction() and hasText("speed")).assertExists()
        rule.onNodeWithText("Download and upload limits for this device · in Options").assertExists()
    }

    private fun back() {
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }
    private fun index() = rule.onNode(hasSetTextAction() and hasText("Search options")).assertExists()

    @Test fun systemBackReturnsToTheOptionsIndexFromEverySection() {
        openOptions()
        for (category in OptionsCategory.entries) {
            rule.onNodeWithTag(category.tag).performScrollTo().performClick()
            rule.onNodeWithTag(category.tag).assertDoesNotExist()
            back()
            assertFalse("$category keeps the app open", rule.activity.isFinishing)
            rule.onNodeWithTag(category.tag).assertExists()
            index()
        }
    }

    @Test fun connectionsReturnsWhereItWasOpenedAndIsAFirstScreenFromTheFooter() {
        openOptions()
        rule.onNodeWithTag(OptionsCategory.APPEARANCE.tag).performScrollTo().performClick()
        rule.onNodeWithTag("colours.clients").performScrollTo().performClick()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).assertIsDisplayed().performClick()
        // The form for a new client closes first, then Connections itself.
        back()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).assertIsDisplayed()
        back()
        rule.onNodeWithTag("colours.clients").assertIsDisplayed()
        back()
        index()
        assertFalse("Options is a first screen", rule.activity.onBackPressedDispatcher.hasEnabledCallbacks())

        rule.onNodeWithTag(ChunksSemantics.FOOTER_CONNECTIONS).performClick()
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_ADD).assertIsDisplayed()
        assertFalse("so is Connections from the footer", rule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
    }
}
