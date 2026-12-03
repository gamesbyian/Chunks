package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Network settings: port and encryption shown read-only; a discovery switch changes only after review. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeNetworkEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeNetwork) : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        val writes = mutableListOf<Pair<NetworkField, NetworkTarget>>()
        override suspend fun nativeNetwork() = value
        override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
            writes += field to target
            value = value.copy(dht = (target as NetworkTarget.Switch).on)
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

    @Test fun enablingDhtIsReviewedWithItsDiscoveryEffectAndSentOnce() {
        val daemon = Daemon(NativeNetwork(51413, NativeNetwork.Encryption.PREFERRED, false, true, false, false,
            NativeNetwork.Limit(true, 200), NativeNetwork.Limit(true, 50), unlimitedPeersExpressible = false))
        rule.setContent {
            ChunksTheme { NativeNetworkSettings("Studio", "Transmission", ClientNetworkEditor(daemon, 2, 0)) { daemon.nativeNetwork() } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("DHT · off")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Listening port · 51413 (read-only here)").assertExists()
        rule.onNodeWithText(PEER_PORT_DISTINCTION).assertExists()
        rule.onNodeWithText("Encryption · preferred (read-only here)").assertExists()
        rule.onNodeWithText("Change DHT").performClick()
        rule.onNodeWithText("Review turning on").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Set DHT on Studio to on? This changes the client itself and applies to every transfer on " +
            "it, not only those added with Chunks. The client will find and announce to more peers; clients still keep " +
            "this off for private torrents.").assertExists()
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("DHT · on")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(NetworkField.DHT to NetworkTarget.Switch(true)), daemon.writes)
    }
}
