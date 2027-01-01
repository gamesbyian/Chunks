package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.awaitAppShell
import androidx.compose.ui.test.onNodeWithTag
import io.github.gamesbyian.chunks.ChunksSemantics
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.MainActivity
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Tools opened from app Options return to Options, not to the
 * server-connection entry. Navigation only; nothing is created or saved.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class LocalToolReturnTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()

    private fun onLocal() = rule.onNode(
        SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Transfers on this device")).assertExists()

    private fun openAndReturn(button: String, paneTitle: String) {
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
        val category = when (button) {
            "Seeding rules…" -> io.github.gamesbyian.chunks.OptionsCategory.SEEDING
            "Review ZIP archives…" -> io.github.gamesbyian.chunks.OptionsCategory.DOWNLOADS
            else -> io.github.gamesbyian.chunks.OptionsCategory.ABOUT
        }
        rule.onNodeWithTag(category.tag).performScrollTo().performClick()
        rule.onNodeWithText(button).performScrollTo().performClick()
        // A tool reads the device before it shows itself; a busy machine takes longer than one idle pass.
        val opened = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, paneTitle)
        rule.waitUntil(30_000) { rule.onAllNodes(opened).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(opened).assertExists()
        rule.onNode(hasText("Back") and hasClickAction()).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Options")).assertExists()
    }

    @Test fun seedingRulesReturnsToTheLocal() = openAndReturn("Seeding rules…", "Seeding rules")

    @Test fun createReturnsToTheLocal() = openAndReturn("Create a torrent…", "Create")

    @Test fun zipReviewReturnsToTheLocal() = openAndReturn("Review ZIP archives…", "ZIP review")
}
