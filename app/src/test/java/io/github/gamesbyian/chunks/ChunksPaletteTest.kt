package io.github.gamesbyian.chunks

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunksPaletteTest {
    private fun contrast(a: Color, b: Color): Double {
        val (low, high) = listOf(a.luminance() + .05, b.luminance() + .05).sorted()
        return high / low
    }

    @Test fun everyLightTokenStaysReadable() = with(ChunksLightPalette) {
        val surfaces = listOf(background, surface, surfaceRaised, muted, trough)
        val accents = listOf(pink, purple, purpleLight, blue, yellow, green, cyan, orange, red)
        (accents + text + textSecondary).forEach { ink ->
            surfaces.forEach { assertTrue("$ink on $it", contrast(ink, it) >= 4.5) }
        }
        accents.forEach { assertTrue("onAccent on $it", contrast(onAccent, it) >= 4.5) }
        surfaces.forEach {
            assertTrue("outline on $it", contrast(outline, it) >= 3.0)
            assertTrue("progress edge on $it", contrast(progressEdge, it) >= 3.0)
        }
    }

    @Test fun onlySystemFollowsTheDevice() {
        assertEquals(listOf(true, false, true), AppTheme.entries.map { it.light(systemDark = false) })
        assertEquals(listOf(false, false, true), AppTheme.entries.map { it.light(systemDark = true) })
    }
}
