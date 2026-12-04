package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F03.20 on the device screen's Remove review: delete-data shows the shared-link note too. With no engine to read,
 * it says unknown, never unshared; without delete-data there is no note. Callbacks are inert.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h2000dp")
class LocalTransferCardDeleteLinksTest {
    @get:Rule val rule = createComposeRule()
    private val name = "Fixture"
    private val status = LocalTransferStatus("e".repeat(40), name, LocalTransferState.SEEDING, false, 1_000_000,
        10, 10, 0, 0, 0, "/fixture/downloads", null)

    private fun open(removeData: (() -> Unit)?) {
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalTransferCard(status, busy = false, onToggle = {}, onRemove = {}, onRemoveData = removeData)
                }
            }
        }
        rule.onNodeWithContentDescription("More details for $name on this device").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Remove transfer $name from this device").performScrollTo().performClick()
    }

    private fun noteTexts() = rule.onAllNodesWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA_LINKS).fetchSemanticsNodes()
        .map { node -> node.config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString { it.text } }

    @Test fun deleteDataReviewShowsUnknownLinksWhenTheyCannotBeRead() {
        var removed = 0
        open { removed++ }
        rule.waitUntil(5_000) { noteTexts().any { "frees is unknown" in it } }
        assertTrue(noteTexts().single().startsWith("Shared links could not be checked"))
        assertEquals("reviewing removes nothing", 0, removed)
    }

    @Test fun withoutDeleteDataThereIsNoLinkNote() {
        open(null)
        rule.waitForIdle()
        assertTrue(noteTexts().isEmpty())
    }
}
