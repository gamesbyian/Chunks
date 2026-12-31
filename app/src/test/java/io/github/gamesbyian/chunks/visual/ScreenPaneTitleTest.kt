package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.awaitAppShell
import androidx.compose.ui.test.onNodeWithTag
import io.github.gamesbyian.chunks.ChunksSemantics
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.ScreenPaneTitles
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Route changes carry a spoken pane title naming the screen, not its contents. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class ScreenPaneTitleTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()

    private fun pane(title: String) =
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title))

    @Test fun titlesNameTheScreenAndEnvironmentOnly() {
        assertEquals("Transfers on this device", ScreenPaneTitles.of("LOCAL", "Transfers on this device", null))
        assertEquals("Transfers on Remote · alice @ seed.example",
            ScreenPaneTitles.of("TRANSFERS", "Transfers", "Remote · alice @ seed.example"))
        assertEquals("Connect to a remote client", ScreenPaneTitles.of("TRANSFERS", "Transfers", null))
        assertEquals("Seeding rules", ScreenPaneTitles.of("SEEDING", "Seeding rules", null))
    }

    @Test fun screenTitlesFollowFourCanonicalRootDestinations() {
        rule.waitForIdle()
        pane("All clients").assertExists()
        rule.onNodeWithContentDescription("Options").performClick()
        rule.waitForIdle()
        pane("Options").assertExists()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).performClick()
        rule.waitForIdle()
        pane("All clients").assertExists()
        rule.onNodeWithContentDescription("Connections").performClick()
        rule.waitForIdle()
        pane("Connections").assertExists()
    }
}
