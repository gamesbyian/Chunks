package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Installed witness for the compact wordmark used by ordinary navigation. */
@RunWith(AndroidJUnit4::class)
class ChunksBrandHeaderInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun largeAccessibilityTypeStillExposesTheWholeHeader() {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                ChunksTheme { ChunksBrandHeader() }
            }
        }
        rule.onNodeWithText("Chunks")
            .assertIsDisplayed()
    }

    @Test fun compactBrandIsOneAccessibleHeading() {
        rule.setContent {
            ChunksTheme { ChunksBrandHeader() }
        }
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        rule.onNode(hasText("Chunks") and heading).assertIsDisplayed()
        rule.onNodeWithText(".", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Your downloads have places to be.").assertDoesNotExist()
    }
}
