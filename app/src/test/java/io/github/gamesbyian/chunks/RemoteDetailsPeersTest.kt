package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteConnectedPeer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F04.11 Details on a remote client: peers on request, a separately confirmed exact ban, readback-worded results. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class RemoteDetailsPeersTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "cd".repeat(20)
    private val tag = ChunksSemantics.PROTOCOL_PEER_BANS

    private fun client() = RemotePeerBansTest.BanClient(setOf("198.51.100.4")).apply {
        peers = listOf(RemoteConnectedPeer("203.0.113.9", 6881, "Fixture 1.0", 2048, 0, incoming = true),
            RemoteConnectedPeer(null, null, "", 0, 0, incoming = null))
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun banNeedsItsOwnConfirmationAndIsReportedFromTheFreshList() {
        val client = client()
        rule.setContent { ChunksTheme { RemoteDetailsPeers(hash, "Studio", true, client) } }
        rule.waitForIdle()
        assertEquals("nothing is read until asked", 0, client.writes)
        rule.onNodeWithTag(tag).assertHeightIsAtLeast(48.dp).performClick()
        waitText("2 connected on Studio now")
        rule.onNodeWithText("203.0.113.9 · Fixture 1.0 · it connected to Studio", substring = true).assertExists()
        rule.onNodeWithText("address not readable · unnamed client · direction not reported", substring = true).assertExists()
        assertEquals("an unreadable address offers no ban", 1, rule.onAllNodesWithTag("$tag.ban").fetchSemanticsNodes().size)
        rule.onNodeWithTag("$tag.ban").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("for every transfer it runs, until it is unbanned", substring = true).assertExists()
        assertEquals("opening the confirmation writes nothing", 0, client.writes)
        rule.onNodeWithTag("$tag.confirm").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Studio now bans 203.0.113.9.")
        assertEquals(1, client.writes)
        assertEquals(setOf("198.51.100.4", "203.0.113.9"), client.bans)
        waitText("Banned on Studio (2)")
        assertEquals("a banned peer offers no second ban", 0, rule.onAllNodesWithTag("$tag.ban").fetchSemanticsNodes().size)
    }

    @Test fun unbanKeepsTheOtherBansAndALostReplyIsNotClaimed() {
        val client = client().apply { bans += "203.0.113.9" }
        rule.setContent { ChunksTheme { RemoteDetailsPeers(hash, "Studio", true, client) } }
        rule.onNodeWithTag(tag).performClick()
        waitText("Banned on Studio (2)")
        rule.onNodeWithText("Unban 203.0.113.9").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Studio no longer bans 203.0.113.9.")
        assertEquals(setOf("198.51.100.4"), client.bans)
        client.applyBan = false; client.loseReply = true
        // The unban is followed by a fresh read of peers and bans; the ban action returns only with that read.
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$tag.ban").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("$tag.ban").performClick()
        rule.onNodeWithTag("$tag.confirm").performClick()
        waitText("it is not known whether the change was made")
        assertEquals(2, client.writes)
    }

    @Test fun aStaleListCannotBanAndAnUnreadableBanListOffersNone() {
        val client = client().apply { readFails = true }
        rule.setContent { ChunksTheme { RemoteDetailsPeers(hash, "Studio", true, client) } }
        rule.onNodeWithTag(tag).performClick()
        waitText("so banning is not offered")
        assertEquals(0, rule.onAllNodesWithTag("$tag.ban").fetchSemanticsNodes().size)
    }
}
