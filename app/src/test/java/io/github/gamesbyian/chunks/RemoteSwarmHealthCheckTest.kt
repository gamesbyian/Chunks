package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.11 for rTorrent in Details: swarm counts read only when asked, off the main thread; unknown is never zero. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class RemoteSwarmHealthCheckTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "cd".repeat(20)

    private class Client(val reply: () -> SwarmHealthFacts?) : TorrentClient {
        override val kind = TorrentClientKind.RTORRENT
        val reads = AtomicInteger()
        @Volatile var readThread: Thread? = null
        @Volatile var readHash: String? = null
        override val reportsSwarmHealth get() = true
        override suspend fun swarmHealth(hash: String): SwarmHealthFacts? {
            reads.incrementAndGet(); readThread = Thread.currentThread(); readHash = hash; return reply()
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    @Test fun readsOnlyWhenAskedOffTheMainThreadForTheExactTransfer() {
        val client = Client { SwarmHealthFacts("rTorrent", 4, 1, null, null, 9, null) }
        var main: Thread? = null
        rule.setContent { main = Thread.currentThread(); ChunksTheme { RemoteSwarmHealthCheck(hash, "Box", true, client) } }
        rule.waitForIdle()
        assertEquals("nothing is read until the person asks", 0, client.reads.get())
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SWARM_HEALTH).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Connected now: 4 peers, of which 1 are seeds.")
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, client.reads.get())
        assertEquals(hash, client.readHash)
        assertNotEquals("the read runs off the main thread", main, client.readThread)
        rule.onNodeWithText("Tracker-reported swarm: not reported.").assertExists()
        rule.onNodeWithText("Known peer addresses: 9", substring = true).assertExists()
        rule.onNodeWithText("Availability among connected peers: not reported.").assertExists()
        rule.onNodeWithText("Source: rTorrent", substring = true).assertExists()
        rule.onNodeWithText("Check swarm again").assertExists()
    }

    @Test fun aFailedOrEmptyReadSaysSoAndClaimsNothing() {
        val failing = Client { throw java.io.IOException("rTorrent transport failed") }
        rule.setContent { ChunksTheme { RemoteSwarmHealthCheck(hash, "Box", true, failing) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SWARM_HEALTH).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Swarm counts could not be read", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, rule.onAllNodesWithText("Connected now", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun nothingReportedIsSaidPlainly() {
        rule.setContent { ChunksTheme { RemoteSwarmHealthCheck(hash, "Box", true, Client { null }) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SWARM_HEALTH).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Box does not report swarm counts.").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aStaleListCannotStartARead() {
        val client = Client { null }
        rule.setContent { ChunksTheme { RemoteSwarmHealthCheck(hash, "Box", false, client) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_SWARM_HEALTH).assertIsNotEnabled()
        assertEquals(0, client.reads.get())
    }
}
