package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientSource
import io.github.gamesbyian.chunks.rpc.ClientSourceKind
import io.github.gamesbyian.chunks.rpc.ClientSources
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O162: clients without an exported .torrent share a magnet with their own reported trackers, after a review. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi")
class ReportedAddressShareTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)
    private val secret = "https://tracker.example/passkey123/announce"

    private class Reports(var trackers: List<String>, val seeds: List<String>, val private: Boolean?) :
        TorrentClient by TransmissionClient(RemoteCredentials("http://127.0.0.1:1/transmission/rpc", "", "")) {
        override val sourceKinds = ClientSourceKind.entries.toSet()
        override suspend fun sources(hash: String, kind: ClientSourceKind) = ClientSources(
            (if (kind == ClientSourceKind.TRACKER) trackers else seeds).map { ClientSource(it) }, adds = false, removes = false)
        override suspend fun privateTorrent(hash: String) = private
    }

    @Test fun onlyACompleteReviewableListIsOffered() = runBlocking {
        suspend fun read(client: TorrentClient) = ReportedAddressShare.read(client, hash, "film")
        assertNull(read(Reports(emptyList(), emptyList(), false)))
        assertNull(read(Reports(listOf(secret, "wss://tracker.example/x"), emptyList(), false)))
        assertNull(read(Reports(listOf("http://user:word@tracker.example/a"), emptyList(), false)))
        assertTrue("an unstated private flag is treated as private", requireNotNull(read(Reports(listOf(secret), emptyList(), null))).isPrivate)
        val share = requireNotNull(read(Reports(listOf(secret), listOf("https://seed.example/f"), false)))
        assertFalse(share.isPrivate)
        assertFalse("only hosts are shown", "passkey123" in requireNotNull(share.disclosure))
        assertEquals("magnet:?xt=urn:btih:$hash&dn=film&tr=https%3A%2F%2Ftracker.example%2Fpasskey123%2Fannounce" +
            "&ws=https%3A%2F%2Fseed.example%2Ff", share.sensitiveMagnet(share.bytes()))
        assertNull(share.sensitiveMagnet(requireNotNull(read(Reports(listOf("$secret/2"), emptyList(), false))).bytes()))
    }

    @Test fun nothingLeavesWithoutTheWarningAndAnUnchangedList() {
        val client = Reports(listOf(secret), emptyList(), true)
        val sent = mutableListOf<String>()
        rule.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ReportedAddressShareSection(hash, "film", client, "Transmission", enabled = true,
                    copyOwner = androidx.compose.runtime.remember { DetailCopyOwner("fixture") { true } }, tag = "share",
                    magnetAction = { _, magnet, _ -> sent += magnet; true })
            }
        }
        fun click(tag: String) {
            rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(tag).performScrollTo().performClick()
            rule.waitForIdle()
        }
        click("share.review_addresses")
        click("share.full")
        rule.onNodeWithTag("share.full_confirm").assertDoesNotExist()
        rule.onNodeWithText("personal passkey", substring = true).performScrollTo()
        client.trackers = listOf("$secret/2")
        click("share.address_magnet")
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Nothing was shared", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(sent.isEmpty())
        click("share.review_addresses")
        click("share.full")
        click("share.address_magnet")
        rule.waitUntil(5_000) { sent.isNotEmpty() }
        assertTrue(sent.single().endsWith("&tr=https%3A%2F%2Ftracker.example%2Fpasskey123%2Fannounce%2F2"))
    }

    @Test fun realTransmissionAndDelugeListTheAddressesThatWereAdded(): Unit = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()
        assumeTrue("Only with explicitly configured real clients", env("TRANSMISSION_URL").isNotBlank() && env("DELUGE_URL").isNotBlank())
        val deluge = RemoteCredentials(env("DELUGE_URL"), "", env("DELUGE_PASS"))
        val clients = listOf<TorrentClient>(
            TransmissionClient(RemoteCredentials(env("TRANSMISSION_URL"), env("TRANSMISSION_USER"), env("TRANSMISSION_PASS"))),
            DelugeClient(deluge, env("DELUGE_DAEMON_ID").ifBlank { DelugeReadOnlyRpc(deluge, "unselected").registeredDaemonIds().single() }))
        for (client in clients) {
            val name = "chunks-share-" + System.nanoTime()
            val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), 20_000) { ByteArray(20_000).inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:1/key%20one/announce")), pieceLength = 16 * 1024))
            val ops = ClientOperations(client)
            assertTrue(ops.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), null, startNow = false)) is ClientOperationOutcome.Verified)
            try {
                val share = requireNotNull(ReportedAddressShare.read(client, made.infoHashV1, name))
                assertFalse(share.isPrivate)
                assertEquals("magnet:?xt=urn:btih:${made.infoHashV1}&dn=$name&tr=http%3A%2F%2F127.0.0.1%3A1%2Fkey%2520one%2Fannounce",
                    share.sensitiveMagnet(share.bytes()))
                println("CHUNKS_REPORTED_ADDRESS_SHARE: ${client.kind} exact=true")
            } finally { ops.remove(made.infoHashV1, deleteData = false) }
        }
    }
}
