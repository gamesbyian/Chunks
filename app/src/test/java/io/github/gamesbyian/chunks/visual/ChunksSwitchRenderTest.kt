package io.github.gamesbyian.chunks.visual

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.AppTheme
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksSwitch
import io.github.gamesbyian.chunks.ChunksTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The approved rocker: off left and neutral, on right and accented, with the ordinary switch semantics. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h400dp-xxhdpi")
class ChunksSwitchRenderTest {
    @get:Rule val rule = createComposeRule()

    /** The colour at a point of the 116 by 65 reference drawing. */
    private fun PixelMap.at(x: Float, y: Float) = this[(x / 116 * width).toInt(), (y / 65 * height).toInt()]

    @Test fun theBlockShowsTheStateByPositionAndColour() {
        var on by mutableStateOf(false)
        rule.setContent {
            ChunksTheme(AppTheme.DARK) { ChunksSwitch(on, { on = it }, Modifier.testTag("switch")) }
        }
        val node = rule.onNodeWithTag("switch")
        node.assertIsOff().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertTouchHeightIsEqualTo(48.dp)
        node.captureToImage().toPixelMap().let {
            assertEquals(ChunksColors.TextSecondary, it.at(25f, 30f))
            assertEquals(ChunksColors.Trough, it.at(88f, 30f))
        }
        node.performClick()
        rule.waitForIdle()
        node.assertIsOn()
        node.captureToImage().toPixelMap().let { assertEquals(ChunksColors.PurpleLight, it.at(88f, 30f)) }
    }

    @Test fun itIsDrawnOnDarkLightAndColouredSurfaces() {
        var theme by mutableStateOf(AppTheme.DARK)
        rule.setContent {
            ChunksTheme(theme) {
                Column(Modifier.background(ChunksColors.Background).padding(8.dp)) {
                    for (ground in listOf(ChunksColors.SurfaceRaised, ChunksColors.Purple, ChunksColors.Green, ChunksColors.Yellow)) {
                        Row(Modifier.background(ground).padding(8.dp), Arrangement.spacedBy(8.dp)) {
                            ChunksSwitch(false, null)
                            ChunksSwitch(true, null)
                            ChunksSwitch(true, null, enabled = false)
                        }
                    }
                    ChunksSwitch(true, {}, Modifier.testTag("off limits"), enabled = false, accent = Color.Red)
                }
            }
        }
        rule.onNodeWithTag("off limits").assertIsOn().assertIsNotEnabled()
        rule.onRoot().captureRoboImage("build/chunks-visual/switch-dark.png")
        theme = AppTheme.LIGHT
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/switch-light.png")
    }
}
