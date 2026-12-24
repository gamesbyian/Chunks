package io.github.gamesbyian.chunks

import org.junit.Assert.assertNull
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientConnectionPreset
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicReference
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

    /** O064 upload slots on a qBittorrent-shaped client; a read can be held after taking its observation. */
    private class SlotDaemon(var value: NativeNetwork) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val writes = mutableListOf<Pair<NetworkField, NetworkTarget>>()
        @Volatile var hold: CompletableDeferred<Unit>? = null
        override suspend fun nativeNetwork(): NativeNetwork {
            val observed = value
            hold?.await()
            return observed
        }
        override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
            writes += field to target
            value = value.copy(uploadSlotsGlobal = NativeNetwork.Limit(true, (target as NetworkTarget.Count).count))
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

    private fun slots() = SlotDaemon(NativeNetwork(6881, null, true, true, true, true,
        NativeNetwork.Limit(true, 500), NativeNetwork.Limit(true, 100), unlimitedPeersExpressible = true,
        uploadSlotsGlobal = NativeNetwork.Limit(true, 20), uploadSlotsPerTorrent = NativeNetwork.Limit(true, 4)))

    /** O042: every limit is writable; other settings never change. */
    private class LimitDaemon(var value: NativeNetwork) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val writes = mutableListOf<Pair<NetworkField, NetworkTarget>>()
        override suspend fun nativeNetwork() = value
        override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
            writes += field to target
            val limit = if (target is NetworkTarget.Count) NativeNetwork.Limit(true, target.count) else NativeNetwork.Limit(false, -1)
            value = when (field) {
                NetworkField.PEERS_GLOBAL -> value.copy(peersGlobal = limit)
                NetworkField.PEERS_PER_TORRENT -> value.copy(peersPerTorrent = limit)
                NetworkField.UPLOAD_SLOTS_GLOBAL -> value.copy(uploadSlotsGlobal = limit)
                else -> value.copy(uploadSlotsPerTorrent = limit)
            }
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

    @Test fun savedSlotsRequireReviewAndOneExplicitApply() {
        val daemon = slots()
        val editor = ClientNetworkEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeNetworkSettings("Box", "qBittorrent", editor) { daemon.nativeNetwork() }
                }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Transfer peer limits")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Transfer peer limits").performScrollTo().performClick()
        val saved = PortableNativeSettings.export(PortableNativeSettings.Client.QBITTORRENT_NETWORK,
            mapOf("upload_slots_global" to 12L, "peers_global" to 200L))
        rule.onNode(hasSetTextAction() and hasText("Saved native settings text")).performScrollTo().performTextReplacement(saved)
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved overall upload-slot limit: 12").performScrollTo().performClick()
        rule.onNodeWithText("Set overall upload-slot limit on Box", substring = true).assertExists()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        rule.waitUntil(10_000) { daemon.value.uploadSlotsGlobal?.count == 12L }
        assertEquals(listOf(NetworkField.UPLOAD_SLOTS_GLOBAL to NetworkTarget.Count(12)), daemon.writes)
    }

    @Test fun aPresetShowsBeforeAndAfterAppliesOneVerifiedFieldAtATimeAndGoesBackExactly() {
        val original = NativeNetwork(6881, null, true, true, true, true,
            NativeNetwork.Limit(true, 500), NativeNetwork.Limit(false, -1), unlimitedPeersExpressible = true,
            uploadSlotsGlobal = NativeNetwork.Limit(true, 20), uploadSlotsPerTorrent = NativeNetwork.Limit(true, 4))
        val daemon = LimitDaemon(original)
        rule.setContent {
            ChunksTheme { NativeNetworkSettings("Box", "qBittorrent", ClientNetworkEditor(daemon, 2, 0)) { daemon.nativeNetwork() } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Review Lighter on the client")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Review Lighter on the client").performClick()
        rule.onNodeWithText("Peer connections, all transfers · 500 → 100").assertExists()
        rule.onNodeWithText("Peer connections per transfer · unlimited → 30").assertExists()
        rule.onNodeWithText("Upload slots per transfer · 4 → 3").assertExists()
        assertTrue("nothing is written by reviewing", daemon.writes.isEmpty())
        rule.onNodeWithText("Apply preset").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Lighter on the client applied", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(NetworkField.PEERS_GLOBAL to NetworkTarget.Count(100),
            NetworkField.PEERS_PER_TORRENT to NetworkTarget.Count(30),
            NetworkField.UPLOAD_SLOTS_GLOBAL to NetworkTarget.Count(8),
            NetworkField.UPLOAD_SLOTS_PER_TORRENT to NetworkTarget.Count(3)), daemon.writes)
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Go back to the earlier values")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Go back to the earlier values").performClick()
        rule.onNodeWithText("Peer connections per transfer · 30 → unlimited").assertExists()
        rule.onNodeWithText("Go back").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Back to the earlier values", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(original, daemon.value)
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Review Lighter on the client")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Go back to the earlier values").assertDoesNotExist()
    }

    @Test fun goBackSurvivesLeavingTheScreenForThatExactClientOnly() {
        io.github.gamesbyian.chunks.rpc.ConnectionPresetJournal.clearForTest()
        val original = NativeNetwork(6881, null, true, true, true, true,
            NativeNetwork.Limit(true, 500), NativeNetwork.Limit(false, -1), unlimitedPeersExpressible = true,
            uploadSlotsGlobal = NativeNetwork.Limit(true, 20), uploadSlotsPerTorrent = NativeNetwork.Limit(true, 4))
        val daemon = LimitDaemon(original)
        var screen by mutableStateOf("first")
        rule.setContent {
            ChunksTheme {
                when (screen) {
                    "first" -> NativeNetworkSettings("Box", "qBittorrent", ClientNetworkEditor(daemon, 2, 0),
                        presetJournalKey = "client-a") { daemon.nativeNetwork() }
                    "other" -> NativeNetworkSettings("Box", "qBittorrent", ClientNetworkEditor(daemon, 2, 0),
                        presetJournalKey = "client-b") { daemon.nativeNetwork() }
                    "again" -> NativeNetworkSettings("Box", "qBittorrent", ClientNetworkEditor(daemon, 2, 0),
                        presetJournalKey = "client-a") { daemon.nativeNetwork() }
                    else -> Text("Elsewhere")
                }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Review Lighter on the client")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Review Lighter on the client").performClick()
        rule.onNodeWithText("Apply preset").performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Go back to the earlier values")).fetchSemanticsNodes().isNotEmpty() }
        screen = "away"
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Elsewhere")).fetchSemanticsNodes().isNotEmpty() }
        screen = "other"
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Review More connections")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Go back to the earlier values").assertDoesNotExist()
        screen = "away"
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Elsewhere")).fetchSemanticsNodes().isNotEmpty() }
        val writesBefore = daemon.writes.size
        screen = "again"
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Go back to the earlier values")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("reopening sends nothing", writesBefore, daemon.writes.size)
        rule.onNodeWithText("Go back to the earlier values").performClick()
        rule.onNodeWithText("Peer connections per transfer · 30 → unlimited").assertExists()
        rule.onNodeWithText("Go back").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Back to the earlier values", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(original, daemon.value)
        assertNull(io.github.gamesbyian.chunks.rpc.ConnectionPresetJournal.earlier("client-a"))
    }

    /** The process journal is empty after Chunks closes; only a saved client's own record remains. */
    @Test fun goBackSurvivesChunksClosingForASavedClient() {
        val journal = io.github.gamesbyian.chunks.rpc.ConnectionPresetJournal
        journal.clearForTest()
        val store = ConnectionPresetStore(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val original = NativeNetwork(6881, null, true, true, true, true,
            NativeNetwork.Limit(true, 500), NativeNetwork.Limit(false, -1), unlimitedPeersExpressible = true,
            uploadSlotsGlobal = NativeNetwork.Limit(true, 20), uploadSlotsPerTorrent = NativeNetwork.Limit(true, 4))
        val daemon = LimitDaemon(original)
        var screen by mutableStateOf("saved:a")
        rule.setContent {
            ChunksTheme {
                val key = screen
                if (key.isEmpty()) Text("Elsewhere") else androidx.compose.runtime.key(key) {
                    NativeNetworkSettings("Box", "qBittorrent", ClientNetworkEditor(daemon, 2, 0),
                        presetJournalKey = "witness", presetSavedKey = key) { daemon.nativeNetwork() }
                }
            }
        }
        fun shown(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        fun reopen(key: String) {
            screen = ""
            rule.waitUntil(10_000) { shown("Elsewhere") }
            journal.clearForTest()
            screen = key
            rule.waitUntil(10_000) { shown("Review More connections") }
        }
        rule.waitUntil(10_000) { shown("Review Lighter on the client") }
        rule.onNodeWithText("Review Lighter on the client").performClick()
        rule.onNodeWithText("Apply preset").performClick()
        rule.waitUntil(10_000) { shown("Go back to the earlier values") }
        assertEquals(ClientConnectionPreset.values(original), store.read("saved:a"))
        reopen("saved:b")
        rule.onNodeWithText("Go back to the earlier values").assertDoesNotExist()
        reopen("saved:a")
        rule.waitUntil(10_000) { shown("Go back to the earlier values") }
        rule.onNodeWithText("Go back to the earlier values").performClick()
        rule.onNodeWithText("Peer connections per transfer · 30 → unlimited").assertExists()
        rule.onNodeWithText("Go back").performClick()
        rule.waitUntil(10_000) { daemon.value == original && store.read("saved:a") == null }
    }

    private fun reviewTwelveSlots(daemon: SlotDaemon) {
        rule.setContent {
            ChunksTheme { NativeNetworkSettings("Box", "qBittorrent", ClientNetworkEditor(daemon, 2, 0)) { daemon.nativeNetwork() } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Upload slots, all transfers · 20")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Change overall upload-slot limit").performClick()
        rule.onNodeWithText("New overall upload-slot limit (upload slots)").performTextInput("12")
        rule.onNodeWithText("Review limit").performClick()
        rule.onNodeWithText("Apply change").assertExists()
    }

    @Test fun twoActivationsOfOneUploadSlotConfirmationSendOneWrite() {
        val daemon = slots()
        reviewTwelveSlots(daemon)
        val held = CompletableDeferred<Unit>()
        daemon.hold = held
        rule.mainClock.autoAdvance = false
        val apply = rule.onNodeWithText("Apply change")
        apply.performSemanticsAction(SemanticsActions.OnClick)
        apply.performSemanticsAction(SemanticsActions.OnClick)
        rule.mainClock.autoAdvance = true
        daemon.hold = null
        held.complete(Unit)
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Upload slots, all transfers · 12")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(NetworkField.UPLOAD_SLOTS_GLOBAL to NetworkTarget.Count(12)), daemon.writes)
    }

    @Test fun aCredentialChangeDuringTheHeldUploadSlotReadRefusesTheWrite() {
        val daemon = slots()
        reviewTwelveSlots(daemon)
        val held = CompletableDeferred<Unit>()
        daemon.hold = held
        rule.onNodeWithText("Apply change").performClick()
        RemoteCredentialLock.invalidate()
        daemon.hold = null
        held.complete(Unit)
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("The selected connection changed; nothing was written", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(daemon.writes.isEmpty())
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Upload slots, all transfers · 20")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aCredentialChangeBeforeTheRenderedUploadSlotConfirmationIsInvokedRefusesTheWrite() {
        val daemon = slots()
        reviewTwelveSlots(daemon)
        rule.mainClock.autoAdvance = false
        val apply = rule.onNodeWithText("Apply change")
        RemoteCredentialLock.invalidate()
        apply.performSemanticsAction(SemanticsActions.OnClick)
        rule.mainClock.autoAdvance = true
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("The selected connection changed; nothing was written", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun enablingDhtIsReviewedWithItsDiscoveryEffectAndSentOnce() {
        val daemon = Daemon(NativeNetwork(51413, NativeNetwork.Encryption.PREFERRED, false, true, false, false,
            NativeNetwork.Limit(true, 200), NativeNetwork.Limit(true, 50), unlimitedPeersExpressible = false,
            randomPortOnRestart = true))
        rule.setContent {
            ChunksTheme { NativeNetworkSettings("Studio", "Transmission", ClientNetworkEditor(daemon, 2, 0)) { daemon.nativeNetwork() } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("DHT · off")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Configured peer port · 51413 (read-only here)").assertExists()
        rule.onNodeWithText("Choose a random peer port on restart · on").assertExists()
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

    @Test fun qbittorrentPeerStatusIsOneReadPerActionWithExactValuesOrUnknown() {
        val reply = AtomicReference("{}")
        val reads = AtomicInteger()
        val session = "a".repeat(32)
        val client = QBittorrentClient(RemoteCredentials("https://fixture.example/", "fixture", "password")) { request ->
            assertEquals("fixture.example", request.url.host)
            when (request.url.path) {
                "/api/v2/auth/login" -> {
                    assertEquals("POST", request.method)
                    QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("SID=$session")))
                }
                "/api/v2/transfer/info" -> {
                    assertEquals("GET", request.method)
                    assertEquals("SID=$session", request.cookie)
                    assertEquals(null, request.url.query)
                    assertEquals(16_384, request.maxResponseBytes)
                    reads.incrementAndGet()
                    QBittorrentReadOnlyRpc.Response(200, reply.get())
                }
                else -> error("Unexpected qBittorrent request")
            }
        }
        rule.setContent { ChunksTheme { QBittorrentPeerConnectionCheck(client) } }
        val button = rule.onNodeWithText("Check peer connection status")
        button.assertHeightIsAtLeast(48.dp)
        assertEquals(0, reads.get())

        val cases = listOf(
            """{"connection_status":"firewalled","tracker":"private fixture"}""" to "qBittorrent reports Firewalled.",
            """{"connection_status":"connected"}""" to "qBittorrent reports Connected.",
            """{"connection_status":"disconnected"}""" to "qBittorrent reports Disconnected.",
            """{"connection_status":"connected","connection_status":"firewalled"}""" to
                "qBittorrent's peer connection status could not be confirmed.")
        cases.forEachIndexed { index, (body, expected) ->
            reply.set(body)
            button.performClick()
            rule.waitUntil(10_000) { rule.onAllNodes(hasText(expected)).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("External port reachability remains unverified.").assertExists()
            rule.onNodeWithText("private fixture").assertDoesNotExist()
            assertEquals(index + 1, reads.get())
        }
    }
}
