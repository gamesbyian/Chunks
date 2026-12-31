package io.github.gamesbyian.chunks.visual

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertRangeInfoEquals
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.PieceCell
import io.github.gamesbyian.chunks.PieceGrid
import io.github.gamesbyian.chunks.AppTheme
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksSlider
import io.github.gamesbyian.chunks.ChunksSwitch
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.MouldedShapes
import io.github.gamesbyian.chunks.ROCKER_ON
import io.github.gamesbyian.chunks.ROCKER_TRACK_TOP
import io.github.gamesbyian.chunks.ROCKER_WIDTH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
            ChunksTheme(AppTheme.DARK) { ChunksSwitch("a", on, { on = it }, Modifier.testTag("switch")) }
        }
        val node = rule.onNodeWithTag("switch")
        node.assertIsOff().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertTouchHeightIsEqualTo(48.dp)
        node.captureToImage().toPixelMap().let {
            assertEquals(ChunksColors.TextSecondary, it.at(25f, 30f))
            assertEquals(ChunksColors.Muted, it.at(88f, 30f))
        }
        node.performClick()
        rule.waitForIdle()
        node.assertIsOn()
        node.captureToImage().toPixelMap().let { 
            assertEquals(ChunksColors.PurpleLight, it.at(88f, 30f))
            assertEquals("the track keeps its neutral colour", ChunksColors.Muted, it.at(25f, 30f))
        }
    }

    @Test fun itIsDrawnOnDarkLightAndColouredSurfaces() {
        var theme by mutableStateOf(AppTheme.DARK)
        rule.setContent {
            ChunksTheme(theme) {
                Column(Modifier.background(ChunksColors.Background).padding(8.dp)) {
                    for (ground in listOf(ChunksColors.SurfaceRaised, ChunksColors.Purple, ChunksColors.Green, ChunksColors.Yellow)) {
                        Row(Modifier.background(ground).padding(8.dp), Arrangement.spacedBy(8.dp)) {
                            ChunksSwitch("a", false, null)
                            ChunksSwitch("b", true, null)
                            ChunksSwitch("c", true, null, enabled = false)
                        }
                    }
                    ChunksSwitch("d", true, {}, Modifier.testTag("off limits"), enabled = false, accent = Color.Red)
                }
            }
        }
        rule.onNodeWithTag("off limits").assertIsOn().assertIsNotEnabled()
        rule.onRoot().captureRoboImage("build/chunks-visual/switch-dark.png")
        theme = AppTheme.LIGHT
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/switch-light.png")
    }

    @Test fun aBlockAtEitherEndHidesThatEndOfItsTrackInEveryVariant() {
        for (seed in 0 until 400) for (on in listOf(false, true)) {
            val at = Offset(if (on) ROCKER_ON else 0f, MouldedShapes.levelTop(seed, ROCKER_TRACK_TOP))
            val block = Path.combine(PathOperation.Union, MouldedShapes.block(seed).apply { translate(at) },
                MouldedShapes.block(seed).apply { translate(at + Offset(0f, MouldedShapes.LIP)) })
            val middle = if (on) ROCKER_ON + 25f else 25f
            // The outline reaches a little beyond the track on every side.
            for (edge in listOf(Offset(-1f, 0f), Offset(1f, 0f), Offset(0f, -1f), Offset(0f, 1f))) {
                val track = MouldedShapes.track(seed, ROCKER_WIDTH - MouldedShapes.TRACK_INSET).apply { translate(edge + Offset(0f, ROCKER_TRACK_TOP)) }
                val outer = Path().apply { addRect(if (on) Rect(middle, 0f, 200f, 100f) else Rect(-100f, 0f, middle, 100f)) }
                val end = Path.combine(PathOperation.Intersect, track, outer)
                val seen = Path.combine(PathOperation.Difference, end, block).getBounds()
                assertTrue("$seed $on $seen", seen.isEmpty || seen.width < 0.05f || seen.height < 0.05f)
            }
        }
    }

    @Test fun everyBlockIsLevelWithItsTrackAndStaysInsideTheControl() {
        for (seed in 0 until 400) {
            val top = MouldedShapes.levelTop(seed, ROCKER_TRACK_TOP)
            val block = MouldedShapes.block(seed).getBounds().translate(0f, top)
            // Each shape leans, so its middle is measured where it is: halfway along it.
            fun middle(shape: Path, x: Float) = Path.combine(PathOperation.Intersect, shape,
                Path().apply { addRect(Rect(x - 0.5f, -50f, x + 0.5f, 150f)) }).getBounds().center.y
            assertEquals("$seed", ROCKER_TRACK_TOP + middle(MouldedShapes.track(seed, ROCKER_WIDTH - MouldedShapes.TRACK_INSET), ROCKER_WIDTH / 2f),
                top + middle(MouldedShapes.block(seed), block.center.x), 1.5f)
            assertTrue("$seed $block", block.top >= 0f && block.bottom + MouldedShapes.LIP <= 65f)
        }
    }

    private fun shownLevel() {
        rule.setContent { ChunksTheme(AppTheme.DARK) { Column(Modifier.background(ChunksColors.Background)) {
            for (name in names) for (on in listOf(false, true)) ChunksSwitch(name, on, null, Modifier.testTag("$name $on"))
        } } }
        val off = names.flatMap { name -> listOf(false, true).map { on ->
            val map = rule.onNodeWithTag("$name $on").captureToImage().toPixelMap()
            val face = if (on) ChunksColors.PurpleLight else ChunksColors.TextSecondary
            fun middle(x: Float, colour: Color): Float {
                val column = (x / 116 * map.width).toInt()
                return (0 until map.height).filter { map[column, it] == colour }.let { (it.first() + it.last()) / 2f } / map.height * 65
            }
            // Measured away from the leaning ends: the middle of the block and the middle of the bare track.
            middle(if (on) 88f else 25f, face) - middle(if (on) 30f else 86f, ChunksColors.Muted)
        } }
        assertEquals("level on average $off", 0f, off.average().toFloat(), 1f)
        assertTrue("$off", off.all { kotlin.math.abs(it) < 2.5f })
    }
    private val names = listOf("client-colours", "ratio-colours", "vpn", "dht", "a", "b")

    @Test fun theBlockLooksLevelOnADensePhone() = shownLevel()
    @Test @Config(qualifiers = "w320dp-h500dp-mdpi") fun theBlockLooksLevelOnACoarseScreen() = shownLevel()
    @Test @Config(qualifiers = "w320dp-h400dp-420dpi") fun theBlockLooksLevelOnAnOrdinaryPhone() = shownLevel()

    @Test fun neighboursDifferAndEachKeepsItsShape() {
        var on by mutableStateOf(false)
        var theme by mutableStateOf(AppTheme.DARK)
        rule.setContent {
            ChunksTheme(theme) {
                Column(Modifier.background(ChunksColors.Background).padding(8.dp), Arrangement.spacedBy(8.dp)) {
                    repeat(4) { ChunksSwitch("option $it", on, null, Modifier.testTag("switch $it")) }
                    ChunksSwitch("option 4", on, null, Modifier.testTag("switch 4"))
                    // The same option elsewhere has the same shape.
                    Row { ChunksSwitch("option 0", on, null, Modifier.testTag("switch 5")) }
                    var a by remember { mutableStateOf(0f) }
                    ChunksSlider("a", a, { a = it }, Modifier.width(220.dp).testTag("slider"), valueRange = 0f..100f, steps = 99)
                    ChunksSlider("b", 40f, {}, Modifier.width(220.dp), valueRange = 0f..100f)
                    ChunksSlider("c", 100f, {}, Modifier.width(220.dp), valueRange = 0f..100f)
                    ChunksSlider("d", 60f, {}, Modifier.width(220.dp), valueRange = 0f..100f, enabled = false)
                }
            }
        }
        /** The pixels the block covers. */
        fun silhouette(index: Int): List<Boolean> = rule.onNodeWithTag("switch $index").captureToImage().toPixelMap().let { map ->
            (0 until map.height).flatMap { y -> (0 until map.width / 2).map { x -> map[x, y] == ChunksColors.TextSecondary } }
        }
        val before = (0..4).map(::silhouette)
        assertEquals("each its own", 5, before.toSet().size)
        assertEquals(before[0], silhouette(5))
        on = true
        rule.waitForIdle()
        on = false
        rule.waitForIdle()
        assertEquals("and always the same", before, (0..4).map(::silhouette))

        val slider = rule.onNodeWithTag("slider")
        slider.assertTouchHeightIsEqualTo(48.dp).assertRangeInfoEquals(ProgressBarRangeInfo(0f, 0f..100f, 99))
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(37f) }
        slider.assertRangeInfoEquals(ProgressBarRangeInfo(37f, 0f..100f, 99))
        slider.performTouchInput { swipe(Offset(width * 0.37f, centerY), Offset(width.toFloat(), centerY)) }
        slider.assertRangeInfoEquals(ProgressBarRangeInfo(100f, 0f..100f, 99))
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/moulded-dark.png")
        theme = AppTheme.LIGHT
        on = true
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/moulded-light.png")
    }

    @Test fun pieceTilesStayInTheirCellsWithStraightSides() {
        val size = Size(40f, 16f)
        for (variant in 0 until MouldedShapes.VARIANTS) {
            val bounds = MouldedShapes.tile(variant, size).getBounds()
            assertTrue("$bounds", bounds.left >= 0f && bounds.top >= 0f && bounds.right <= size.width && bounds.bottom <= size.height)
            assertTrue("$bounds", bounds.width > size.width - 2f && bounds.height > size.height - 2f)
        }
        val tiles = MouldedShapes.Tiles(size, "ab".repeat(20))
        val order = { hash: String -> MouldedShapes.Tiles(size, hash).let { own -> (0 until 64).map { own.shape(it).getBounds() } } }
        assertEquals("a transfer keeps its arrangement", order("ab".repeat(20)), order("AB".repeat(20)))
        assertTrue("another transfer has its own", order("ab".repeat(20)).zip(order("ac".repeat(20))).count { (a, b) -> a != b } > 48)
        assertEquals("names must keep their shapes in later versions", 0xe40c292c.toInt(), MouldedShapes.seed("a"))
        for ((width, columns) in listOf(280f to 25, 411f to 37, 900f to 81)) {
            for (count in listOf(1, 5, 64, 512)) {
                val grid = MouldedShapes.Grid(count, width, 1f)
                assertEquals("the current 11 dp design", minOf(columns, count), grid.columns)
                assertTrue(grid.cell in 11f..13.75f && grid.at(count - 1).x + grid.cell <= width + 0.01f)
                assertEquals(grid.at(count - 1).y + grid.cell, grid.height, 0.01f)
            }
        }
        assertTrue((0 until 64).map { tiles.shape(it) }.toSet().size > 24)
        assertSame(tiles.shape(4096), tiles.shape(4096))
        rule.setContent {
            Box(Modifier.size(320.dp, 72.dp).background(Color.Black)) {
                val cells = List(32) { PieceCell(it, 160, listOf(Color.Green to it * 5, Color.Yellow to 16)) }
                PieceGrid("cd".repeat(20), cells, Color.DarkGray)
            }
        }
        rule.onRoot().captureRoboImage("build/chunks-visual/piece-tiles.png")
    }
}
