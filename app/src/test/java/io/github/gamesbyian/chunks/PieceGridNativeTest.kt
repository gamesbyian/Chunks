package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.rpc.RTorrentPieceStates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h780dp-xhdpi", fontScale = 2f)
class PieceGridNativeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun completeAndMixedMapsKeepTheSameGeometry() {
        val total = 2075
        val complete = requireNotNull(RTorrentPieceStates.map(total, total, "ff".repeat(total / 8) + "e0"))
        val partialCount = total / 8
        val partial = requireNotNull(RTorrentPieceStates.map(total, partialCount + 1, "80".repeat(total / 8 + 1)))
        val violet = Color(0xff8552dc)
        val gray = Color(0xff525252)
        var observation by mutableStateOf(complete)
        rule.setContent {
            ChunksTheme {
                Surface {
                    Column {
                        val cells = observation.ranges.map {
                            PieceCell(it.start, it.size, listOf(violet to it.downloaded))
                        }
                        PieceGrid("full-fixture", cells, gray)
                    }
                }
            }
        }
        val tag = rule.onNodeWithTag("whole-transfer-piece-grid")
        val full = tag.captureToImage().toPixelMap()
        tag.captureRoboImage("build/chunks-visual/pieces-2075-full.png")
        assertEquals(total, complete.ranges.sumOf { it.size })
        assertEquals(512, complete.ranges.size)
        assertEquals(complete.ranges.map { it.start to it.size }, partial.ranges.map { it.start to it.size })
        assertTrue(full.width > full.height)
        assertTrue(pixels(full, violet) > full.width * full.height / 2)
        assertEquals(0, pixels(full, gray))
        rule.runOnIdle { observation = partial }
        val mixed = tag.captureToImage().toPixelMap()
        tag.captureRoboImage("build/chunks-visual/pieces-2075-mixed.png")
        assertEquals(full.width to full.height, mixed.width to mixed.height)
        assertTrue(pixels(mixed, gray) > pixels(mixed, violet))
        assertTrue(pixels(mixed, violet) > 0)
    }

    @Test fun mixedRemoteCellDrawsItsBandsInReportOrder() {
        val verified = Color(0xff8552dc)
        val requested = Color(0xff179753)
        val available = Color(0xff175897)
        val missing = Color(0xff525252)
        val colors = listOf(verified, requested, available)
        rule.setContent {
            ChunksTheme {
                Surface {
                    PieceGrid("mixed-fixture", listOf(PieceCell(0, 4, colors.map { it to 1 })), missing)
                }
            }
        }

        val image = rule.onNodeWithTag("whole-transfer-piece-grid").captureToImage().toPixelMap()
        val ordered = (0 until image.width).map { x -> image[x, image.height / 2] }
            .filter { it in colors || it == missing }.distinct()
        assertEquals(colors + missing, ordered)
    }

    private fun pixels(map: androidx.compose.ui.graphics.PixelMap, color: Color): Int {
        var count = 0
        for (y in 0 until map.height) for (x in 0 until map.width) if (map[x, y] == color) count++
        return count
    }
}
