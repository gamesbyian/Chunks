package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalConnectedPeer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalDetailsPeersTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "c".repeat(40)

    private class FakePort : LocalPeerBlockPort {
        val blocks = LinkedHashMap<String, Long>()
        var reads = 0
        val calls = ArrayList<String>()
        override fun connectedPeers(infoHash: String): List<LocalConnectedPeer> { reads++; return listOf(
            LocalConnectedPeer("203.0.113.7", 6881, "qBittorrent 4.6", 2048, 0, outgoing = true,
                socket = io.github.gamesbyian.chunks.engine.LocalPeerSocket.UTP),
            LocalConnectedPeer("198.51.100.9", 51413, "", 0, 512, outgoing = false)) }
        override fun blocks(now: Long) = blocks.toMap()
        override fun block(address: String, expiresAt: Long, now: Long): LocalPeerBlocks.Result {
            calls += "block $address ${expiresAt - now}"; blocks[address] = expiresAt; return LocalPeerBlocks.Result.Applied }
        override fun unblock(address: String, now: Long): LocalPeerBlocks.Result {
            calls += "unblock $address"; blocks.remove(address); return LocalPeerBlocks.Result.SavedNotConfirmed }
    }

    @Test fun verifiedPeerPagesReuseOneSnapshotAndDismissOldConfirmations() {
        val delegate = FakePort()
        val id = io.github.gamesbyian.chunks.model.TorrentIdentity(null, "a".repeat(64))
        val expected = io.github.gamesbyian.chunks.engine.LocalFolderOwner(id, "session", "/place")
        var reads = 0
        val port = object : LocalPeerBlockPort by delegate {
            override fun reviewedPeers(owner: io.github.gamesbyian.chunks.engine.LocalFolderOwner): List<LocalConnectedPeer> {
                check(owner == expected)
                reads++
                return List(51) { LocalConnectedPeer("203.0.113.${it + 1}", 6881, "", 0, 0, outgoing = true) }
            }
        }
        rule.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LocalDetailsPeers(requireNotNull(id.v2), portFactory = { port }, reviewed = expected)
            }
        }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_PEERS).performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Next peers").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Block 203.0.113.1…").performScrollTo().performClick()
        rule.onNodeWithText("Next peers").performScrollTo().performClick()
        rule.onNodeWithText("Connections 51–51 of 51").assertExists()
        rule.onNodeWithText("Block 203.0.113.51…").assertExists()
        rule.onNodeWithText("Previous peers").performScrollTo().performClick()
        rule.onNodeWithText("Block 203.0.113.1…").assertExists()
        rule.onNodeWithText("For 7 days").assertDoesNotExist()
        assertEquals(1, reads)
        assertEquals(0, delegate.reads)
        assertTrue(delegate.calls.isEmpty())
    }

    @Test fun peersAreReadOnRequestAndOneExactAddressIsBlockedOnlyAfterConfirmation() {
        val port = FakePort()
        rule.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LocalDetailsPeers(hash, portFactory = { port }, clock = { 1_000L })
            }
        }
        assertEquals("nothing is read until asked", 0, port.reads)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_PEERS).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("${ChunksSemantics.DETAILS_LOCAL_PEERS}.row").fetchSemanticsNodes().size == 2 }
        rule.onNodeWithText("uTP · IPv4").assertExists()
        rule.onNodeWithText("Transport unknown · IPv4").assertExists()
        rule.onNodeWithText("IPv4 2 · IPv6 0").assertExists()
        rule.onNodeWithText("Peer encryption unknown 2").assertExists()
        rule.onNodeWithText("203.0.113.7 · qBittorrent 4.6 · Chunks connected to it · ↓ 2 KiB/s ↑ 0 B/s").assertExists()
        rule.onNodeWithText("198.51.100.9 · unnamed client · it connected to Chunks", substring = true).assertExists()

        rule.onNodeWithText("Block 203.0.113.7…").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("Other addresses, including others on the same network, are not affected", substring = true).assertExists()
        assertTrue("choosing Block only asks", port.calls.isEmpty())
        rule.onNodeWithText("Cancel").performScrollTo().performClick()
        rule.onAllNodesWithTag("${ChunksSemantics.DETAILS_LOCAL_PEERS}.confirm").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }

        rule.onNodeWithText("Block 203.0.113.7…").performScrollTo().performClick()
        rule.onNodeWithText("For 7 days").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("203.0.113.7 is blocked.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("block 203.0.113.7 ${7 * LocalPeerBlocks.DAY}"), port.calls)
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Unblock 203.0.113.7").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Blocked on this device (1)").assertExists()
        assertTrue("a blocked address offers no second Block",
            rule.onAllNodesWithText("Block 203.0.113.7…").fetchSemanticsNodes().isEmpty())

        rule.onNodeWithText("Unblock 203.0.113.7").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("stays blocked until the engine restarts", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals("unblock 203.0.113.7", port.calls.last())
    }
}
