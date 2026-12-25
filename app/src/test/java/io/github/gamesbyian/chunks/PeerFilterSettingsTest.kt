package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.ClientPeerFilter
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.PeerFilterClient
import io.github.gamesbyian.chunks.rpc.PeerFilterEditor
import io.github.gamesbyian.chunks.rpc.PeerFilterField
import io.github.gamesbyian.chunks.rpc.PeerFilterTarget
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O066: the review of a client's own peer blocklist. PeerFilterInteropTest covers the wire on real clients. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2400dp")
class PeerFilterSettingsTest {
    @get:Rule val rule = createComposeRule()

    private class Fake(var now: ClientPeerFilter) : PeerFilterClient,
        TorrentClient by TransmissionClient(RemoteCredentials("https://example.invalid/transmission/rpc", "", "")) {
        val writes = mutableListOf<PeerFilterField>()
        var downloads = true
        private var rules = 0L
        override suspend fun peerFilter() = now.copy().loaded(rules)
        override suspend fun setPeerFilter(field: PeerFilterField, target: PeerFilterTarget) {
            writes += field
            now = when (target) {
                is PeerFilterTarget.Source -> now.copy(source = target.value)
                is PeerFilterTarget.Switch -> if (field == PeerFilterField.ON) now.copy(on = target.on) else now.copy(trackers = target.on)
                PeerFilterTarget.Now -> error("not a setting")
            }
        }
        override suspend fun updatePeerFilter(reviewed: ClientPeerFilter): (ClientPeerFilter) -> Boolean {
            writes += PeerFilterField.UPDATE
            if (!downloads) throw ClientRefusedException("no list")
            rules = 7
            return { it.rules == 7L }
        }
    }

    @Test fun aListIsSetWithoutShowingItsFullAddressAgain() {
        val client = Fake(ClientPeerFilter(false, "", sourceIsFile = false, updates = true))
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            PeerFilterSettings("Home", "Transmission", PeerFilterEditor(client, 2, 1)) { true }
        } }
        fun await(text: String) = rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        await("The blocklist is off.")
        rule.onNodeWithText("Download the list now").assertDoesNotExist()
        rule.onNodeWithText("Change list address").performScrollTo().performClick()
        rule.onNodeWithText("List address (http or https)").performTextInput("ftp://lists.example/a")
        rule.onNodeWithText("Apply blocklist change").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Change list address").performScrollTo().performClick()
        rule.onNodeWithText("List address (http or https)").performTextInput("https://lists.example/a?pin=1234")
        rule.onNodeWithText("Apply blocklist change").performClick()
        await("Changed: the client now reports the new peer blocklist.")
        await("List from · lists.example")
        rule.onNodeWithText("pin=1234", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Download the list now").performScrollTo().performClick()
        assertEquals("nothing is asked before the review", listOf(PeerFilterField.SOURCE), client.writes)
        rule.onNodeWithText("Apply blocklist change").performClick()
        await("Rules loaded · 7")
        assertEquals(listOf(PeerFilterField.SOURCE, PeerFilterField.UPDATE), client.writes)
    }

    @Test fun aChangedListAndAnUnusableChoiceSendNothing() = runBlocking {
        val client = Fake(ClientPeerFilter(false, "/lists/a.p2p", sourceIsFile = true, trackers = false))
        val editor = PeerFilterEditor(client, 2, 1)
        val reviewed = requireNotNull(editor.read())
        for (bad in listOf("", "a.p2p", "/lists/a.txt", "https://lists.example/a.p2p"))
            assertTrue(bad, editor.apply(reviewed, PeerFilterField.SOURCE, PeerFilterTarget.Source(bad)) is SettingEditOutcome.Refused)
        assertTrue(editor.apply(reviewed, PeerFilterField.UPDATE, PeerFilterTarget.Now) is SettingEditOutcome.Refused)
        assertTrue(editor.apply(reviewed, PeerFilterField.ON_START, PeerFilterTarget.Switch(true)) is SettingEditOutcome.Refused)
        assertTrue(client.writes.isEmpty())
        for (good in listOf("/lists/b.DAT", "C:\\lists\\b.p2b")) assertNull(ClientPeerFilter.sourceProblem(good, file = true))
        client.now = client.now.copy(on = true)
        assertTrue(editor.apply(reviewed, PeerFilterField.TRACKERS, PeerFilterTarget.Switch(true)) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(client.writes.isEmpty())
    }

    @Test fun aFailedDownloadIsRefusedAndNotRepeated() = runBlocking {
        val client = Fake(ClientPeerFilter(true, "https://lists.example/a", sourceIsFile = false, updates = true)).apply { downloads = false }
        val editor = PeerFilterEditor(client, 2, 1)
        assertTrue(editor.apply(requireNotNull(editor.read()), PeerFilterField.UPDATE, PeerFilterTarget.Now) is SettingEditOutcome.Refused)
        assertEquals(listOf(PeerFilterField.UPDATE), client.writes)
    }
}
