package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Installed Connect form: typing a catalogued provider host shows the honest
 * provider hint. Nothing is submitted, so no network or login occurs.
 */
@RunWith(AndroidJUnit4::class)
class SmartConnectProviderHintInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun cataloguedHostShowsDocumentedHintAndUnknownHostShowsNone() {
        val field = "Seedbox hostname, ruTorrent URL or RPC address"
        // The footer arrives after a short startup read; a slow emulator has not drawn it yet.
        rule.waitUntil(30_000) { rule.onAllNodesWithTag(ChunksSemantics.FOOTER_CONNECTIONS).fetchSemanticsNodes().size == 1 }
        rule.onNodeWithContentDescription("Connections").assertExists().performClick()
        rule.openConnectionFormIfNeeded(allowConnected = false)
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(field))
        rule.onNodeWithText(field).performTextInput("box.whatbox.ca")
        rule.waitForIdle()
        rule.onNodeWithText("Recognised Whatbox.", substring = true).assertExists()
        rule.onNodeWithText("not yet tested by Chunks with this provider", substring = true).assertExists()

        rule.onNodeWithText(field).performTextReplacement("https://apollo.feralhosting.com/")
        rule.waitForIdle()
        rule.onNodeWithText("Paste your full ruTorrent address", substring = true).assertExists()

        rule.onNodeWithText(field).performTextReplacement("my-server.example")
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithText("Recognised", substring = true).fetchSemanticsNodes().size)
    }
}
