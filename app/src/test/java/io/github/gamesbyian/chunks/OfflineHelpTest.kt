package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineHelpTest {
    @get:Rule val rule = createComposeRule()

    @Test fun topicsOpenOneAtATimeAndUseClientNotServerTerminology() {
        rule.setContent { ChunksTheme { OfflineHelpPanel() } }
        assertEquals(0, rule.onAllNodesWithTag("chunks.options.offline_help.topic").fetchSemanticsNodes().size)
        rule.onNodeWithTag("chunks.options.offline_help").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(OfflineHelp.topics.size, rule.onAllNodesWithTag("chunks.options.offline_help.topic").fetchSemanticsNodes().size)
        rule.onNodeWithText("Checking and repairing a stopped transfer").performClick()
        rule.onNodeWithText("Find moved files", substring = true).assertExists()
        rule.onNodeWithText("Discover").performClick()
        assertEquals(1, rule.onAllNodesWithTag("chunks.options.offline_help.body").fetchSemanticsNodes().size)
        rule.onNodeWithText("Discovery is off until you enable it", substring = true).assertExists()
        // AGENTS terminology: a remote BitTorrent program is a remote client, never a "server".
        OfflineHelp.topics.forEach { assertFalse(it.title, (it.title + it.body).contains("server", ignoreCase = true)) }
    }
}
