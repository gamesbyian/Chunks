package io.github.gamesbyian.chunks.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.media.ui.ArtworkEditReveal
import io.github.gamesbyian.chunks.media.ui.ArtworkRevealArea
import io.github.gamesbyian.chunks.media.ui.LocalArtworkRevealArea
import io.github.gamesbyian.chunks.media.ui.dismissesArtworkReveal
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ArtworkEditRevealTest {
    @get:Rule val rule = createComposeRule()
    private var edits = 0

    private fun show() = rule.setContent {
        val area = ArtworkRevealArea()
        ChunksTheme { CompositionLocalProvider(LocalArtworkRevealArea provides area) {
            Column(Modifier.dismissesArtworkReveal(area)) {
                ArtworkEditReveal("poster", { edits++ }, labelled = false, modifier = Modifier.testTag("picture")) {
                    Box(Modifier.size(120.dp, 180.dp))
                }
                Box(Modifier.size(120.dp).testTag("elsewhere"))
            }
        } }
    }

    /** Below the button, then the clock may run. */
    private fun tapPicture() {
        rule.onNodeWithTag("picture").performTouchInput { click(bottomCenter.copy(y = height - 5f)) }
        rule.waitForIdle()
    }

    private fun button() = rule.onNodeWithTag("artwork-edit-reveal")

    @Test fun aTapOffersTheEditorForThreeSecondsAndAnotherTapRenewsThem() {
        rule.mainClock.autoAdvance = false
        show()
        rule.mainClock.advanceTimeByFrame()
        button().assertDoesNotExist()
        tapPicture()
        rule.mainClock.advanceTimeBy(2_500)
        button().assertExists()
        tapPicture()
        rule.mainClock.advanceTimeBy(2_500)
        button().assertExists()
        rule.mainClock.advanceTimeBy(1_500)
        button().assertDoesNotExist()
        assertEquals(0, edits)
    }

    @Test fun theButtonOpensTheEditorAndATouchElsewhereHidesIt() {
        show()
        rule.mainClock.autoAdvance = false
        tapPicture()
        rule.mainClock.advanceTimeBy(100)
        button().performClick()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        assertEquals(1, edits)
        button().assertDoesNotExist()
        tapPicture()
        rule.mainClock.advanceTimeBy(100)
        button().assertExists()
        rule.onNodeWithTag("elsewhere").performTouchInput { click() }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        button().assertDoesNotExist()
        assertEquals(1, edits)
    }
}
