package io.github.gamesbyian.chunks

import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
class ExploreChunksTest {
    @get:Rule val rule = createComposeRule()

    @Test fun demoAddsAnExampleAndReturnsToTheOriginalApp() {
        rule.setContent {
            ChunksTheme {
                ExploreChunksHost(incomingAdd = false) {
                    androidx.compose.foundation.layout.Column {
                        Text("Real workspace")
                        ExploreChunksEntry()
                    }
                }
            }
        }
        rule.onNodeWithText("Explore Chunks").performClick()
        rule.onNodeWithText("Real workspace").assertDoesNotExist()
        rule.onNodeWithText("Aurora Panorama.jpg").assertIsDisplayed()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithText("Lighthouse.jpg").assertIsDisplayed()
        rule.onNodeWithText("Add transfer", ignoreCase = true).performScrollTo().performClick()
        rule.onNodeWithText("Lighthouse.jpg").assertIsDisplayed()
        rule.onNodeWithText("Return to Chunks").performClick()
        rule.onNodeWithText("Real workspace").assertIsDisplayed()
        rule.onNodeWithText("Lighthouse.jpg").assertDoesNotExist()
    }
}
