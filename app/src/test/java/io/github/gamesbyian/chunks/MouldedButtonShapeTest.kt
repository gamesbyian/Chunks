package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Framed things are slightly irregular, each always in its own way, and never outside the room the layout gave them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MouldedButtonShapeTest {
    @get:Rule val rule = createComposeRule()
    private val density = Density(3f)
    private val sizes = listOf(Size(144f, 144f), Size(360f, 144f), Size(1_000f, 150f), Size(300f, 420f), Size(90f, 60f))

    @Test fun everyOutlineIsSoftSlightlyLeaningAndInsideItsBounds() {
        val moulds = with(ChunksMoulds) { listOf(Button, Tile, Card, Artwork, Banner, Field, Panel, Check) }
        for (mould in moulds) for (seed in 0 until 200) for (size in sizes) {
            val shape = MouldedShape(seed, mould)
            val corners = shape.corners(size, density)
            val (leanX, leanY, nominal) = with(density) { listOf(mould.leanX.toPx(), mould.leanY.toPx(), mould.corner.toPx()) }
            for (corner in corners) {
                assertTrue("$corner in $size", corner.x in 0f..size.width && corner.y in 0f..size.height)
                assertTrue(minOf(corner.x, size.width - corner.x) <= leanX + .01f && minOf(corner.y, size.height - corner.y) <= leanY + .01f)
                assertTrue("never a sharp point", minOf(corner.before, corner.after) > nominal * .5f)
            }
            val bounds = shape.createOutline(size, androidx.compose.ui.unit.LayoutDirection.Ltr, density).bounds
            assertTrue("$bounds in $size", bounds.left >= -.01f && bounds.top >= -.01f && bounds.right <= size.width + .01f &&
                bounds.bottom <= size.height + .01f)
            assertTrue("fills its room", bounds.width > size.width * .88f && bounds.height > size.height * .88f)
        }
    }

    private fun key(n: Int) = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
        io.github.gamesbyian.chunks.model.EnvironmentId("client"), "%040x".format(n + 1))

    /** The client's colour band runs down the card's left edge, so that edge may not lean on any card. */
    @Test fun everyCardHasTheSameStraightLeftEdgeAndItsOwnCorners() {
        val size = Size(1_100f, 330f)
        val cards = (0 until 300).map { TransferShapes.card(key(it)).corners(size, density) }
        for (card in cards) {
            assertEquals(0f, card[0].x, 0f)
            assertEquals(0f, card[3].x, 0f)
            val straight = size.height - card[0].before - card[3].after
            assertTrue("most of the edge is straight: $straight", straight > size.height * .4f)
        }
        val upper = cards.map { it[0].after }
        assertTrue("corners differ visibly", upper.max() - upper.min() > with(density) { 8.dp.toPx() })
        // A card grows when it opens. Its corners stay as they were.
        val taller = TransferShapes.card(key(4)).corners(Size(1_100f, 900f), density)
        for (at in 0..3) assertEquals(cards[4][at].before, taller[at].before, .01f)
    }

    @Test fun aTransfersCardPictureAndBannerEachHaveTheirOwnLastingShape() {
        val id = "client|" + "%040x".format(9)
        assertEquals(TransferShapes.artwork(id), TransferShapes.artwork(id))
        assertEquals(TransferShapes.banner(id), TransferShapes.banner(id))
        val seeds = listOf(TransferShapes.card(key(8)).seed, TransferShapes.artwork(id).seed, TransferShapes.banner(id).seed)
        assertEquals(3, seeds.distinct().size)
        assertNotEquals(TransferShapes.artwork(id), TransferShapes.artwork("client|" + "%040x".format(10)))
        // Long banner edges stay almost level.
        for (n in 0 until 300) TransferShapes.banner("$n").corners(Size(1_100f, 366f), density).let {
            assertTrue(kotlin.math.abs(it[0].y - it[1].y) <= with(density) { .75.dp.toPx() })
        }
    }

    @Test fun oneUseIsAlwaysTheSameAndDifferentUsesDiffer() {
        val size = Size(360f, 144f)
        fun drawn(use: String) = MouldedButtonShape(use).corners(size, density).map { listOf(it.x, it.y, it.before, it.after) }
        assertEquals(drawn("Files"), drawn("Files"))
        val uses = listOf("Start/Stop", "Limits", "Priority", "Files", "Organize", "Recheck", "Move", "Remove", "Share")
        assertEquals(uses.size, uses.map(::drawn).distinct().size)
    }

    @Test fun aButtonKeepsItsShapeWhenItsWordsStateOrPlaceChange() {
        var label by mutableStateOf("Start")
        var above by mutableStateOf(false)
        val seen = mutableListOf<Int>()
        val others = mutableListOf<Int>()
        rule.setContent {
            Column {
                if (above) Text("Something new above")
                Record(seen) { Text(label) }
                Record(others) { Text("Another") }
            }
        }
        rule.runOnIdle { label = "Stop" }
        rule.waitForIdle()
        rule.runOnIdle { above = true }
        rule.waitForIdle()
        assertEquals(1, seen.distinct().size)
        assertNotEquals("a real identity, not the fallback", 0, seen.first())
        assertNotEquals(seen.first(), others.first())
    }

    @androidx.compose.runtime.Composable
    private fun Record(into: MutableList<Int>, content: @androidx.compose.runtime.Composable () -> Unit) {
        into += ContentUse.of(content)
        content()
    }
}
