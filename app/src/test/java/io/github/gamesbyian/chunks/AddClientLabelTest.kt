package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O014: a label typed on the Add form is set on the verified new job, once, and the answer never overstates it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class AddClientLabelTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)

    private class Client(override val kind: TorrentClientKind, val labelled: Boolean = true) :
        TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        var category: String? = null
        var writes = 0
        var failsRead = false
        var keeps = true
        override val reportsLabels get() = labelled
        override suspend fun labels(hash: String): List<ClientLabelField> {
            if (failsRead) throw IOException("gone")
            return listOf(ClientLabelField("category", true, listOfNotNull(category), emptyList(), createdFirst = true),
                ClientLabelField("tag", false, emptyList(), emptyList()))
        }
        override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) {
            writes++
            check(fresh.single && on)
            if (keeps) category = label
        }
    }

    private fun apply(client: Client, current: Boolean = true) =
        runBlocking { AddClientLabel.apply(client, null, hash, "tv", "Studio", { current }, waitMs = 1) }

    @Test fun theVerifiedJobGetsTheCategoryOnceAndADoubtIsSaid() {
        val client = Client(TorrentClientKind.QBITTORRENT)
        assertEquals("Studio shows the category “tv”.", apply(client))
        assertEquals("Studio shows the category “tv”.", apply(client))
        assertEquals(1, client.writes)
        val moved = Client(TorrentClientKind.QBITTORRENT)
        assertEquals("The category was not set, because the connection changed. Set it in Details.", apply(moved, current = false))
        moved.failsRead = true
        assertEquals("The category was not set: Studio could not be read again. Set it in Details.", apply(moved))
        assertEquals(0, moved.writes)
        val ignores = Client(TorrentClientKind.QBITTORRENT).apply { keeps = false }
        assertTrue(apply(ignores).startsWith("The category is not confirmed. "))
        assertEquals(1, ignores.writes)
    }

    @Test fun theFormAsksOnlyWhereTheClientHasLabels() {
        var text by mutableStateOf("")
        rule.setContent { ChunksTheme { Column {
            AddClientLabelChoice(Client(TorrentClientKind.DELUGE, labelled = false), "Plain", "", true) {}
            AddClientLabelChoice(Client(TorrentClientKind.QBITTORRENT), "Studio", text, true) { text = it }
        } } }
        assertEquals(1, rule.onAllNodesWithTag(ADD_CLIENT_LABEL_TAG).fetchSemanticsNodes().size)
        rule.onNodeWithText("Category on Studio (optional)").assertExists()
        rule.onNodeWithTag(ADD_CLIENT_LABEL_TAG).performTextReplacement("x".repeat(101))
        rule.onNodeWithText("Use up to 100 letters and symbols on one line.").assertExists()
        rule.onNodeWithTag(ADD_CLIENT_LABEL_TAG).performTextReplacement(" tv ")
        rule.runOnIdle { assertEquals("tv", AddClientLabel.chosen(text)) }
    }
}
