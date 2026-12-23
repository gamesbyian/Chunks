package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.model.ServerToLocalCopy
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientPeerCopy
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSeedingFacts
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O204: every write on the fake fails, so a passing case also shows the check only reads. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ClientToLocalCopyControlTest {
    @get:Rule val compose = createComposeRule()
    private val hash = "ab".repeat(20)

    private class Client(val hash: String) : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        var state = ClientRunState.SEEDING
        var held = 5L
        var private: Boolean? = false
        var pending: Boolean? = false
        var port: Long? = 51413
        var listed = true
        override suspend fun torrent(hash: String) = if (!listed) null else
            ClientTorrent(this.hash, "Public film", state, 10, 10, 0, 0, "/srv")
        override suspend fun files(hash: String) = listOf(
            ClientFile(0, "Public film/a", 5, 5, ClientFilePriority.NORMAL),
            ClientFile(1, "Public film/b", 5, held, ClientFilePriority.SKIP))
        override suspend fun seedingFacts(hash: String) =
            ClientSeedingFacts(hash, 0, 0, 0, true, private, emptyList(), pending)
        override suspend fun nativeNetwork() = NETWORK.copy(listenPort = port)
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private fun plan(change: Client.() -> Unit = {}) = runBlocking {
        ClientPeerCopy.plan(Client(hash).apply(change), hash, "Attic", "seed.example") {
            listOf(InetAddress.getByName("203.0.113.9")) }
    }

    @Test fun onlyAFinishedPublicRunningJobWithAnExactPortIsPlanned() {
        val ready = plan() as ServerToLocalCopy.Ready
        assertEquals("203.0.113.9:51413", ready.peer)
        assertEquals(10, ready.bytes)
        fun refused(change: Client.() -> Unit) = (plan(change) as ServerToLocalCopy.Refused).reason
        assertTrue("Attic does not share" in refused { private = true })
        assertTrue("did not say whether" in refused { private = null })
        // Before metadata a client's private flag is not the torrent's own.
        assertTrue("did not say whether" in refused { pending = true })
        // Complete to its client, which skipped one file: it cannot send everything.
        assertTrue("1 of this transfer's 2 files" in refused { held = 0 })
        assertTrue("listening port" in refused { port = null })
        assertTrue("listening port" in refused { port = 0 })
        assertTrue("no longer lists" in refused { listed = false })
        refused { state = ClientRunState.STOPPED }
        refused { state = ClientRunState.UNKNOWN }
    }

    @Test fun theReviewedPlanReachesLocalAddOnlyWhileItsClientIsStillTheSame() {
        var owner = false
        var current by mutableStateOf(false)
        val added = ArrayList<String>()
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ClientToLocalCopyControl(hash, "Attic", "127.0.0.1", "generation", current, complete = true,
                    { Client(hash) }, { owner }) { added += it }
            }
        }
        val copy = compose.onNodeWithText("Copy files to this device")
        copy.assertIsNotEnabled()
        current = true
        fun review() {
            copy.performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Review local Add")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Review local Add").performClick()
            compose.waitForIdle()
        }
        review()
        assertTrue(added.isEmpty())
        owner = true
        review()
        assertTrue(added.single().startsWith("magnet:?xt=urn:btih:$hash"))
        assertTrue("51413" in added.single())
    }

    private companion object {
        val NETWORK = NativeNetwork(51413, null, null, null, null, null, null, null, false)
    }
}
