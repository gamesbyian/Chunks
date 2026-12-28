package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Two actions that fit beside each other stand beside each other, whatever the phone's width and pixel density. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w480dp-h900dp-mdpi")
class ActionGroupRowsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun aPairSharesItsRowAtEveryOrdinaryWidthAndDensity() {
        val at = mutableStateOf(300 to 1f)
        rule.setContent { CompositionLocalProvider(LocalDensity provides Density(at.value.second, 1f)) { ChunksTheme {
            Box(Modifier.requiredWidth(with(LocalDensity.current) { at.value.first.toDp() })) {
                MediaManagerImportActions(io.github.gamesbyian.chunks.media.MediaManagerKind.entries.toSet(), "/downloads", "Field recordings", null)
            }
        } } }
        val apart = ArrayList<String>()
        for (density in listOf(1f, 2f, 2.55f, 2.608695f, 2.625f, 2.75f, 2.8125f, 3f, 3.5f, 3.75f)) {
            val from = (300 * density).toInt()
            for (px in from..from + 40) {
                rule.runOnIdle { at.value = px to density }
                rule.waitForIdle()
                val tops = listOf("Sonarr", "Radarr").map {
                    rule.onNode(hasText(it, substring = true)).fetchSemanticsNode().positionInRoot.y }
                if (tops[0] != tops[1]) apart += "$px px at $density"
            }
        }
        assertEquals(emptyList<String>(), apart)
    }
}
