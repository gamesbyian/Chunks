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
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertTrue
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

    @Test fun aTimedBanShowsItsEndAndCanBeKept() {
        val client = client()
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TimedPeerBans.Store(context).apply { reset() }
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column {
            RemoteDetailsPeers(hash, "Studio", true, client) { TimedSwitchTarget("p", "b") } } } }
        rule.onNodeWithTag(tag).performClick()
        waitText("2 connected on Studio now")
        rule.onNodeWithTag("$tag.ban").performClick()
        rule.onNodeWithText("Until I unban it").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("For 7 days").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Keep 203.0.113.9 banned")
        assertTrue(store.bansOrNull()!!.single().endsAtMillis > System.currentTimeMillis() + 6 * LocalPeerBlocks.DAY)
        rule.onNodeWithTag("$tag.keep").assertHeightIsAtLeast(48.dp).performClick()
        waitText("stays banned on Studio until you unban it")
        assertTrue(store.bansOrNull()!!.isEmpty())
        assertEquals("keeping a ban sends nothing", 1, client.writes)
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

    /** A client with no banned list of its own, as Deluge and rTorrent are. */
    private class PeerClient(val base: RemotePeerBansTest.BanClient, var private: Boolean?) :
        io.github.gamesbyian.chunks.rpc.TorrentClient by base {
        override val supportsPeerBans get() = false
        override val supportsPeerAdd get() = true
        override val supportsPeerDrop get() = true
        val sent = ArrayList<String>()
        var accepts = true
        override suspend fun bannedPeerAddresses(): Set<String>? = error("a client without bans is never asked for them")
        override suspend fun privateTorrent(hash: String) = private
        override suspend fun addPeer(hash: String, address: String, port: Int) {
            sent += "add $address $port"
            if (accepts) base.peers = base.peers.orEmpty() + RemoteConnectedPeer(address, port, "New", 0, 0, false)
        }
        override suspend fun dropPeer(hash: String, address: String, port: Int) {
            sent += "drop $address $port"
            if (accepts) base.peers = base.peers.orEmpty().filterNot { it.address == address && it.port == port }
        }
    }

    @Test fun onePeerIsAddedAndAnotherDroppedOnlyAsTheFreshListShows() {
        val client = PeerClient(client(), private = false)
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column { RemoteDetailsPeers(hash, "Studio", true, client) } } }
        rule.onNodeWithTag(tag).performClick()
        waitText("2 connected on Studio now")
        assertEquals(0, rule.onAllNodesWithTag("$tag.ban").fetchSemanticsNodes().size)
        val add = rule.onNodeWithTag("$tag.add")
        for (wrong in listOf("peer.example:51413", "203.0.113.20", "0.0.0.0:51413", "203.0.113.20:0")) {
            rule.onNodeWithTag("$tag.address").performTextReplacement(wrong)
            add.assertIsNotEnabled()
        }
        rule.onNodeWithTag("$tag.address").performTextReplacement("[2001:db8::9]:51413")
        add.performClick()
        waitText("Studio is connected to 2001:db8:0:0:0:0:0:9 for this transfer.")
        rule.onAllNodesWithTag("$tag.drop")[0].performClick()
        assertEquals("asking first sends nothing", 1, client.sent.size)
        rule.onNodeWithTag("$tag.dropConfirm").performClick()
        waitText("Studio disconnected 203.0.113.9 from this transfer.")
        assertEquals(listOf("add 2001:db8:0:0:0:0:0:9 51413", "drop 203.0.113.9 6881"), client.sent)
    }

    @Test fun aPrivateOrUnknownTorrentSendsNothingAndAnUnseenPeerIsNotClaimed() = kotlinx.coroutines.runBlocking {
        val client = PeerClient(client(), private = true)
        suspend fun add() = RemotePeerBans.add(client, hash, "203.0.113.20", 51413, waitMs = 1)
        assertTrue(add() is RemotePeerBans.Result.Refused)
        client.private = null
        assertTrue(add() is RemotePeerBans.Result.Refused)
        assertTrue(client.sent.isEmpty())
        client.private = false
        client.accepts = false
        assertTrue(add() is RemotePeerBans.Result.NotConfirmed)
        assertEquals("one request, never repeated", listOf("add 203.0.113.20 51413"), client.sent)
        assertTrue(RemotePeerBans.drop(client, hash, "203.0.113.9", 6881, 1) is RemotePeerBans.Result.NotConfirmed)
    }
}
