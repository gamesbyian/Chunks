package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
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
@Config(sdk = [35], qualifiers = "w480dp-h900dp-xhdpi")
class TransferToolbarRowTest {
    @get:Rule val rule = createComposeRule()
    private var width by mutableStateOf(412)
    private var text by mutableStateOf(1f)
    private var finding by mutableStateOf(false)

    @After fun restore() { ChunksColors.palette = ChunksDarkPalette }

    private fun show() = rule.setContent {
        ChunksTheme(AppTheme.DARK) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, text)) {
                Box(Modifier.width(width.dp).padding(horizontal = 16.dp)) {
                    TransferToolButtons(finding, {}, {}, {}, {}, {}, {}, {})
                }
            }
        }
    }
    private fun bounds(tag: String) = rule.onNodeWithTag(tag).getBoundsInRoot()
    private val tags = listOf("transfer-search-mode-Transfers", "transfer-search-mode-Files", "transfers-discover", "transfers-list-menu")

    @Test fun oneRowHoldsEveryButtonAtOrdinaryWidths() {
        show()
        for (w in listOf(360, 393, 412)) for (scale in listOf(1f, 1.15f, 1.3f)) for (busy in listOf(false, true)) {
            if (busy && (w < 412 || scale > 1f)) continue
            rule.runOnIdle { width = w; text = scale; finding = busy }
            rule.waitForIdle()
            val rows = tags.map { bounds(it) }
            assertEquals("$w at $scale", 1, rows.map { it.top }.distinct().size)
            // The row ends where the list does: no gap after the last button.
            assertTrue("$w at $scale", (w.dp - 16.dp - rows.last().right).value in -1f..1f)
            assertTrue(rows.all { it.height >= 48.dp })
        }
    }

    @Test fun veryLargeTextTakesMoreRowsInsteadOfClipping() {
        show()
        rule.runOnIdle { width = 320; text = 2f }
        rule.waitForIdle()
        assertTrue(tags.map { bounds(it).top }.distinct().size > 1)
        tags.forEach { assertTrue(bounds(it).right <= 304.5.dp) }
        rule.onNodeWithText("Discover", useUnmergedTree = true).assertExists()
    }

    private fun badges(theme: AppTheme) {
        rule.setContent {
            ChunksTheme(theme) {
                Column(Modifier.width(412.dp).background(ChunksColors.Surface).padding(16.dp)) {
                    ChunksTone.entries.forEach { StatusPill(it.name.lowercase(), it, Modifier.padding(bottom = 6.dp)) }
                    TransferMetrics(5L shl 20, 900L shl 10, ratioThousandths = 1_350, peers = 12)
                    TransferMetrics(5L shl 20, 0, ratioThousandths = 420, peers = 3)
                    TransferMetrics(0, 0, ratioThousandths = 1_350, fresh = false)
                    TransferMetrics(0, 0, ratioThousandths = 420, fresh = false)
                    TransferMetrics(null, null, showUnreported = true)
                }
            }
        }
        rule.onRoot().captureRoboImage("build/chunks-visual/badges-${theme.name.lowercase()}.png")
    }
    @Test fun rendersBadgesDark() = badges(AppTheme.DARK)
    @Test fun rendersBadgesLight() = badges(AppTheme.LIGHT)
}
