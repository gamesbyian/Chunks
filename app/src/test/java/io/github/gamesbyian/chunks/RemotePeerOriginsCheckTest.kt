package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.PeerOrigins
import io.github.gamesbyian.chunks.model.peerOriginLines
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.qBittorrentPeerOrigins
import io.github.gamesbyian.chunks.rpc.transmissionPeerOrigins
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O081: DHT, how peers were found, and hash-checked bytes stay separate facts. The interop tests cover real clients. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class RemotePeerOriginsCheckTest {
    @get:Rule val rule = createComposeRule()

    private class Client(val reply: suspend () -> PeerOrigins?) :
        TorrentClient by TransmissionClient(RemoteCredentials("https://example.invalid/transmission/rpc", "", "")) {
        @Volatile var reads = 0
        override val reportsPeerDirections get() = false
        override suspend fun peerOrigins(hash: String): PeerOrigins? { reads++; return reply() }
    }

    @Test fun eachKindOfEvidenceHasItsOwnLine() {
        assertEquals(listOf(
            "Connected peers by how they were found: trackers 3, DHT 2. One peer can count more than once.",
            "DHT nodes known to Home: 310, shared by all its transfers. Nodes are not peers with this content.",
            "Checked against the torrent's hashes: ${Units.bytes(4L shl 20)}. Another ${Units.bytes(16_384)} is not checked yet."),
            peerOriginLines(PeerOrigins(mapOf(PeerOrigins.Origin.TRACKER to 3, PeerOrigins.Origin.DHT to 2, PeerOrigins.Origin.PEX to 0),
                true, 310, 4L shl 20, 16_384), "Home"))
        assertEquals(listOf("How peers were found: Home does not report it for each peer.",
            "DHT nodes known to Home: not reported.", "Checked against the torrent's hashes: not reported."),
            peerOriginLines(PeerOrigins(), "Home"))
    }

    @Test fun malformedOrMissingFieldsStayUnknown() {
        assertNull("BiglyBT names no origin", transmissionPeerOrigins(JSONObject("""{"peersFrom":{},"haveValid":0}""")).found)
        val odd = transmissionPeerOrigins(JSONObject("""{"peersFrom":{"fromDht":-1,"fromPex":2,"fromTracker":"3"},"haveValid":-5}"""))
        assertEquals(mapOf(PeerOrigins.Origin.PEX to 2), odd.found)
        assertNull(odd.verifiedBytes)
        assertEquals(mapOf(PeerOrigins.Origin.DHT to 4), qBittorrentPeerOrigins(JSONArray(
            """[{"url":"** [DHT] **","num_peers":4},{"url":"https://a.example/announce","num_peers":9},{"url":"** [PeX] **","num_peers":-1}]""")))
        assertEquals(40L, PeerOrigins.pieces(3, 16, 40))
        assertEquals(32L, PeerOrigins.pieces(2, 16, 40))
        assertNull(PeerOrigins.pieces(4, 16, 40))
        assertNull(PeerOrigins.pieces(1, 0, 40))
        assertNull(PeerOrigins.pieces(3, 16, 32))
        assertNull(PeerOrigins.pieces(1, 16, 0))
        assertEquals(Long.MAX_VALUE, PeerOrigins.pieces(Long.MAX_VALUE, 1, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, PeerOrigins.pieces(Long.MAX_VALUE / 2 + 1, 2, Long.MAX_VALUE))
    }

    @Test fun itReadsOnlyWhenAskedAndAFailureClaimsNothing() {
        var fail = false
        val client = Client { if (fail) throw java.io.IOException("closed") else PeerOrigins(dhtNodes = 0, verifiedBytes = 0) }
        rule.setContent { ChunksTheme { RemotePeerChecks("ab".repeat(20), "Home", true, client) } }
        rule.waitForIdle()
        assertEquals(0, client.reads)
        fun check(expected: String) {
            rule.onNodeWithText("Check peer sources and verified data").performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithText(expected, substring = true).fetchSemanticsNodes().isNotEmpty() }
        }
        check("0, so DHT is off or has not started.")
        assertEquals(1, client.reads)
        fail = true
        check("Peer sources could not be read")
        rule.onNodeWithText("DHT nodes known", substring = true).assertDoesNotExist()
    }

    @Test fun replacingTheDisplayedConnectionCancelsItsPendingRead() {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val retired = Client {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val replacement = Client { PeerOrigins(dhtNodes = 7) }
        val useReplacement = mutableStateOf(false)
        rule.setContent {
            ChunksTheme {
                val other = useReplacement.value
                RemotePeerChecks("ab".repeat(20), if (other) "Replacement" else "Home", true,
                    if (other) replacement else retired)
            }
        }
        val check = rule.onNodeWithText("Check peer sources and verified data")
        check.performClick()
        rule.waitUntil(5_000) { entered.isCompleted }
        rule.runOnIdle { useReplacement.value = true }
        check.assertIsEnabled()
        rule.waitUntil(5_000) { cancelled.isCompleted }
        assertEquals(0, replacement.reads)
        check.performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("DHT nodes known to Replacement: 7", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, replacement.reads)
    }

    @Test fun aStaleTransferCannotStartARead() {
        val client = Client { PeerOrigins() }
        rule.setContent { ChunksTheme { RemotePeerChecks("ab".repeat(20), "Home", false, client) } }
        rule.onNodeWithText("Check peer sources and verified data").assertIsNotEnabled()
    }
}
