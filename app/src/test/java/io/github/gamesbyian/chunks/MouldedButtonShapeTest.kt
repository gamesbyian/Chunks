package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Buttons are slightly irregular, each always in its own way, and never outside the room the layout gave them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MouldedButtonShapeTest {
    @get:Rule val rule = createComposeRule()
    private val density = Density(3f)
    private val sizes = listOf(Size(144f, 144f), Size(360f, 144f), Size(1_000f, 150f), Size(300f, 420f), Size(90f, 60f))

    @Test fun everyOutlineIsSoftSlightlyLeaningAndInsideItsBounds() {
        for (seed in 0 until 400) for (size in sizes) {
            val corners = MouldedButtonShape(seed).corners(size, density)
            val lean = with(density) { ChunksButtonMould.Lean.toPx() }
            for (corner in corners) {
                assertTrue("$corner in $size", corner.x in 0f..size.width && corner.y in 0f..size.height)
                assertTrue(minOf(corner.x, size.width - corner.x) <= lean + .01f && minOf(corner.y, size.height - corner.y) <= lean + .01f)
                val nominal = with(density) { ChunksButtonMould.Corner.toPx() }
                assertTrue("never a sharp point", minOf(corner.before, corner.after) > nominal * .7f)
            }
            val bounds = MouldedButtonShape(seed).createOutline(size, androidx.compose.ui.unit.LayoutDirection.Ltr, density).bounds
            assertTrue("$bounds in $size", bounds.left >= -.01f && bounds.top >= -.01f && bounds.right <= size.width + .01f &&
                bounds.bottom <= size.height + .01f)
            assertTrue("fills its room", bounds.width > size.width * .9f && bounds.height > size.height * .9f)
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
