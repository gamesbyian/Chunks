package io.github.gamesbyian.chunks.visual

import io.github.gamesbyian.chunks.awaitAppShell
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.OptionsCategory
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The nested Options pages, whole, for owner visual review (build/chunks-visual/nested-*.png). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h2600dp-xhdpi")
class SecondaryScreensRenderTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()

    @Test fun nestedOptionsPages() = capture("")

    @Test @Config(qualifiers = "w320dp-h2600dp-xhdpi", fontScale = 2f)
    fun nestedOptionsPagesNarrowLargeText() = capture("-320-200pct")

    private fun capture(suffix: String) {
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
        for (category in OptionsCategory.entries - setOf(OptionsCategory.CONNECTIONS, OptionsCategory.ARTWORK)) {
            rule.onNodeWithTag(category.tag).performScrollTo().performClick()
            rule.waitForIdle()
            rule.onNodeWithText("All options").performScrollTo().assertIsDisplayed()
            rule.activity.window.decorView.invalidate()
            rule.waitForIdle()
            rule.onRoot().captureRoboImage("build/chunks-visual/nested-${category.name.lowercase()}$suffix.png")
            rule.onNodeWithText("All options").performClick()
        }
    }
}
