package io.github.gamesbyian.chunks

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A fully spoken suggestion is still only an editable draft, never a rename. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi", fontScale = 2.0f)
class TransferAliasLongSuggestionTest {
    @get:Rule val rule = createComposeRule()

    @androidx.compose.runtime.Composable
    private fun Editor(original: String, onSave: (String?) -> Boolean) {
        val naming = TransferNaming(original, "c".repeat(40), null, onSave)
        val session = rememberNamingSession(naming)
        androidx.compose.runtime.LaunchedEffect(Unit) { session.begin(null) }
        MaterialTheme { TransferNameDialog(naming, session) }
    }

    @Test fun narrowLargeTextSaveAndCancelStayReachableBelowTheScrollingForm() {
        val calls = mutableIntStateOf(0)
        rule.setContent { Editor("Sample.Series.S01E01.1080p.mkv") { calls.intValue++; true } }
        val modal = rule.onNodeWithTag(ChunksSemantics.MODAL).getUnclippedBoundsInRoot()
        for (label in listOf("Save name", "Cancel")) {
            val button = rule.onNodeWithText(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$label is a full touch target", button.bottom - button.top >= 48.dp)
            assertTrue("$label is inside the dialog", button.right <= modal.right && button.bottom <= modal.bottom)
        }
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithTag(ChunksSemantics.MODAL).assertDoesNotExist()
        assertEquals(0, calls.intValue)
    }

    @Test fun longEpisodeSuggestionIsNotTruncatedOrSilentlyCommitted() {
        val original = "Chronicles.Of.The.Emerald.Observatory.With.An.Exceedingly.Long." +
            "Segment.Of.Visible.Words.S01E07.1080p.mkv"
        val expected = "Chronicles Of The Emerald Observatory With An Exceedingly " +
            "Long Segment Of Visible Words S01E07"
        val saved = mutableListOf<String?>()
        rule.setContent { Editor(original) { saved += it; true } }
        rule.onNodeWithText(expected, useUnmergedTree = true).assertExists()
        rule.onNodeWithContentDescription("Use list-name suggestion: $expected").performScrollTo().performClick()
        rule.runOnIdle { assertTrue("Selecting a suggested name cannot commit a rename", saved.isEmpty()) }
        rule.onNodeWithText("Save name").performClick()
        rule.runOnIdle { assertEquals(listOf<String?>(expected), saved) }
    }
}
