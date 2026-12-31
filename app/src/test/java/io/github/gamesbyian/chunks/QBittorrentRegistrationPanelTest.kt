package io.github.gamesbyian.chunks

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Details controls of one stopped hybrid qBittorrent job. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class QBittorrentRegistrationPanelTest {
    @get:Rule val compose = createComposeRule()

    @Test fun movingFilesAndPieceOrderAreSentForTheExactRegistrationOnly() {
        val identity = TorrentIdentity("ab".repeat(20), "cd".repeat(32))
        val locator = requireNotNull(identity.v2).take(40)
        var place = "/old"
        var sequential = false
        val writes = mutableListOf<String>()
        val credentials = RemoteCredentials("https://example.invalid/", "alice", "test")
        val client = QBittorrentClient(credentials, QBittorrentReadOnlyRpc.Wire { call ->
            fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
            when (val path = call.url.path.substringAfter("/api/v2/")) {
                "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                "app/version" -> ok("v5.1.4")
                "app/webapiVersion" -> ok("2.11.4")
                "app/defaultSavePath" -> ok("/old")
                "torrents/info" -> ok("""[{"hash":"$locator","infohash_v1":"${identity.v1}","infohash_v2":"${identity.v2}","priority":1,
                    "added_on":42,"state":"stoppedDL","save_path":"$place","download_path":"","completed":0,"total_size":16384,"size":16384,
                    "amount_left":16384,"seq_dl":$sequential,"f_l_piece_prio":false,"dl_limit":0,"up_limit":0,"force_start":false,"name":"job"}]""")
                "torrents/setLocation" -> { writes += path + "?" + requireNotNull(call.body).decodeToString(); place = "/new"; ok("") }
                "torrents/toggleSequentialDownload" -> { writes += path + "?" + requireNotNull(call.body).decodeToString(); sequential = !sequential; ok("") }
                else -> QBittorrentReadOnlyRpc.Response(404, "")
            }
        })
        val profile = CombinedReadOnlyProtocolProfile(
            RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, credentials.endpoint, credentials.username).value,
            RemoteBackendKind.QBITTORRENT, "studio", 1, operations = { ClientOperations(client) }) { error("unused") }
        var registration by mutableStateOf(QBittorrentReportedIdentity(locator, identity, 42L, "/old"))
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                QBittorrentRegistrationPanel(profile, registration, active = false, documentPicker = null, metadataPending = false,
                    lookupActive = false, refresh = { registration = registration.copy(place = place) }) { true }
            }
        }
        fun shown(text: String) = compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
        tap("Review sequential download")
        shown("Sequential download · Off")
        tap("Turn on sequential download…")
        tap("Turn on sequential download")
        shown("Review sequential download")
        compose.waitUntil(10_000) { shadowOf(Looper.getMainLooper()).idle(); writes.size == 1 }
        compose.waitForIdle()

        tap("Move files to another folder…")
        shown("Current folder on studio: /old")
        compose.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_FOLDER).performScrollTo().performTextInput("/new")
        compose.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_MOVE_FILES).assertDoesNotExist()
        compose.onNodeWithTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM).performScrollTo().performClick()
        // The new folder makes this another registration. What is still unproven stays on screen.
        shown("studio reports the new folder")
        compose.waitUntil(10_000) { shadowOf(Looper.getMainLooper()).idle(); registration.place == "/new" }
        shown("Check Move files without retrying")
        assertEquals(listOf("torrents/toggleSequentialDownload?hashes=$locator",
            "torrents/setLocation?hashes=$locator&location=%2Fnew"), writes)
    }

    /** In Details every control of a hybrid job stands in one part, and none of its private reads starts by itself. */
    @Test fun detailsSplitsTheControlsAndReadsNothingUnasked() {
        val identity = TorrentIdentity("ef".repeat(20), "0a".repeat(32))
        val locator = requireNotNull(identity.v2).take(40)
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val credentials = RemoteCredentials("https://example.invalid/", "alice", "test")
        val client = QBittorrentClient(credentials, QBittorrentReadOnlyRpc.Wire { call ->
            asked += call.url.path.substringAfter("/api/v2/")
            QBittorrentReadOnlyRpc.Response(404, "")
        })
        val profile = CombinedReadOnlyProtocolProfile(
            RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, credentials.endpoint, credentials.username).value,
            RemoteBackendKind.QBITTORRENT, "studio", 1, operations = { ClientOperations(client) }) { error("unused") }
        val registration = QBittorrentReportedIdentity(locator, identity, 42L, "/old")
        val nav = DetailsNav(mutableStateOf(null))
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalDetailsNav provides nav) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    nav.actions.values.forEach { it(Modifier) }
                    QBittorrentRegistrationPanel(profile, registration, active = false, documentPicker = null, metadataPending = false,
                        lookupActive = false, refresh = {}) { true }
                    DetailsInlineSections(nav, "studio")
                }
            }
        }
        // A part's read is an icon button in Details, so its words are the button's spoken name.
        fun has(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() ||
            compose.onAllNodesWithContentDescription(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        fun open(section: DetailsSection) { compose.runOnIdle { nav.show(section) }; compose.waitForIdle() }
        compose.waitForIdle()
        assertEquals(listOf(true, true), listOf(has("Start"), has("Recheck")))
        assertEquals("nothing is read on the dashboard", emptyList<String>(), asked.toList())
        val homes = mapOf("Review sequential download" to DetailsSection.SPEED, "Queue order needs" to DetailsSection.PRIORITY,
            "Move files to another folder…" to DetailsSection.STORAGE, "Review file priorities on" to DetailsSection.FILES,
            "Read files" to DetailsSection.FILES, "Review existing data" to DetailsSection.FILES,
            "Review piece states…" to DetailsSection.PIECES)
        for (section in DetailsSection.entries) {
            open(section)
            for ((text, home) in homes) assertEquals("$text in ${section.label}", home == section, has(text))
            if (section.inline) compose.runOnIdle { nav.fold(section) } else compose.runOnIdle { nav.close() }
        }
        assertEquals("the private definition waits for the person", emptyList<String>(), asked.filter { "export" in it })
    }
}
