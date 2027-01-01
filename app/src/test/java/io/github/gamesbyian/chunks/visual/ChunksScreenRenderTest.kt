package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.awaitAppShell
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import io.github.gamesbyian.chunks.ChunksSemantics
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.MainActivity
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * JVM renders of the real installed screens for visual review against
 * docs/design/reference-images. Written to app/build/chunks-visual; they are
 * Robolectric pixels, not device acceptance.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ChunksScreenRenderTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()

    private fun waitForWelcome() = rule.waitUntil(20_000) {
        rule.onAllNodesWithTag(ChunksSemantics.WELCOME_HEADING).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun connectScreen() {
        waitForWelcome()
        rule.onNodeWithContentDescription("Connections").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/connect.png")
    }

    @Test fun localScreen() {
        waitForWelcome()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/local.png")
    }

    @Test fun offlineScreens() {
        waitForWelcome()
        // Offline tools live in Options, not in remote Connections.
        rule.onNodeWithContentDescription("Options").performClick()
        rule.onNodeWithTag(io.github.gamesbyian.chunks.OptionsCategory.DOWNLOADS.tag).performScrollTo().performClick()
        rule.onNodeWithText("Review ZIP archives…").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/zip-review.png")
    }

    @Test fun privacyScreen() {
        waitForWelcome()
        rule.waitForIdle()
        // Privacy & authentication lives in Local options, reached from the footer.
        rule.onNodeWithContentDescription("Options").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(io.github.gamesbyian.chunks.OptionsCategory.PRIVACY.tag).performScrollTo().performClick()
        rule.onNodeWithText("Privacy & authentication").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Privacy for transfers on this device is off", substring = true).assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/privacy.png")
    }

    @Test fun createScreen() {
        waitForWelcome()
        rule.onNodeWithContentDescription("Options").performClick()
        rule.onNodeWithTag(io.github.gamesbyian.chunks.OptionsCategory.ABOUT.tag).performScrollTo().performClick()
        rule.onNodeWithText("Create a torrent…").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/create.png")
    }
}
