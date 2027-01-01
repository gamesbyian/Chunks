package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.ClientLabelRefusedException
import io.github.gamesbyian.chunks.rpc.ClientLabelText
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O014: a transfer's own labels on its client change one at a time, and only a later read confirms it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class RemoteLabelsTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)

    private class Client(var category: String = "", var tags: List<String> = emptyList(), var locked: String? = null,
                         var write: (() -> Unit)? = null) : TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        var writes = 0
        override val reportsLabels get() = true
        override suspend fun labels(hash: String) = listOf(
            ClientLabelField("category", true, listOf(category).filter { it.isNotEmpty() }, listOf("movies", "tv"), createdFirst = true, plainNames = true, locked = locked),
            ClientLabelField("tag", false, tags, listOf("keep", "new")))
        override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) {
            writes++
            write?.let { it(); return }
            if (fresh.single) category = if (on) label else "" else tags = fresh.with(label, on)
        }
    }

    private fun change(client: Client, word: String, label: String, on: Boolean, before: () -> Unit = {}) = runBlocking {
        val shown = client.labels(hash).single { it.word == word }
        before()
        RemoteLabels.change(client, null, hash, shown, label, on, waitMs = 1)
    }

    @Test fun onlyAFreshEqualListIsChangedAndOnlyAReadConfirmsIt() {
        val client = Client(tags = listOf("keep"))
        assertEquals(RemotePeerBans.Result.Verified, change(client, "tag", "new", true))
        assertEquals(listOf("keep", "new"), client.tags)
        val sent = client.writes
        for (refused in listOf(
            change(client, "tag", "other", true) { client.tags = listOf("keep") },
            change(client, "tag", "keep", true), change(client, "tag", "a,b", true), change(client, "tag", " x", true),
            change(client, "category", "Books", true), change(client, "category", "tv", false)))
            assertTrue("$refused", refused is RemotePeerBans.Result.Refused)
        client.locked = "It could move files."
        assertEquals(RemotePeerBans.Result.Refused("It could move files."), change(client, "category", "tv", true))
        assertEquals("nothing was sent", sent, client.writes)

        val lost = Client(write = { throw IOException("reply lost") })
        assertEquals(RemotePeerBans.Result.Uncertain, change(lost, "tag", "new", true))
        assertEquals("a lost reply is never sent again", 1, lost.writes)
        assertTrue(change(Client(write = {}), "tag", "new", true) is RemotePeerBans.Result.NotConfirmed)
        assertEquals(RemotePeerBans.Result.Refused("It also sets limits."),
            change(Client(write = { throw ClientLabelRefusedException("It also sets limits.") }), "category", "tv", true))
        // Someone else's tag appeared at the same moment, so this is not reported as exactly what was asked.
        val raced = Client()
        raced.write = { raced.tags = listOf("new", "theirs") }
        assertTrue(change(raced, "tag", "new", true) is RemotePeerBans.Result.NotConfirmed)
    }

    @Test fun retiredOwnerCannotSendAfterFreshReadOrConfirmAnAttemptedWrite() = runBlocking {
        var current = true
        val client = Client()
        val shown = client.labels(hash).single { it.word == "tag" }
        val retiredDuringRead = object : TorrentClient by client {
            override suspend fun labels(hash: String): List<ClientLabelField> {
                current = false
                return client.labels(hash)
            }
        }
        val refused = RemoteLabels.change(retiredDuringRead, null, hash, shown, "new", true, waitMs = 1) { current }
        assertTrue(refused is RemotePeerBans.Result.Refused)
        assertEquals(0, client.writes)

        current = true
        client.write = {
            client.tags = listOf("new")
            current = false
        }
        assertEquals(RemotePeerBans.Result.Uncertain,
            RemoteLabels.change(client, null, hash, shown, "new", true, waitMs = 1) { current })
        assertEquals(1, client.writes)
    }

    @Test fun qBittorrentConfirmsTheExactTagWithoutReadingGlobalChoicesAgain() = runBlocking {
        val calls = mutableListOf<String>()
        var tags = "keep"
        val wire = object : QBittorrentReadOnlyRpc.Wire {
            override suspend fun exchange(
                request: QBittorrentReadOnlyRpc.Request
            ): QBittorrentReadOnlyRpc.Response {
                val path = request.url.path.substringAfter("/api/v2/")
                calls += path
                val response = when (path) {
                    "auth/login" -> return QBittorrentReadOnlyRpc.Response(
                        204, "", mapOf("Set-Cookie" to listOf("QBT_SID_8080=disposable-label-session")))
                    "torrents/info" -> {
                        assertEquals("hashes=$hash", request.url.query)
                        """[{"hash":"$hash","category":"","tags":"$tags","auto_tmm":false}]"""
                    }
                    "torrents/categories" -> "{}"
                    "torrents/tags" -> """["keep","new"]"""
                    "torrents/addTags" -> {
                        assertEquals("POST", request.method)
                        tags = "keep,new"
                        ""
                    }
                    else -> error("Unexpected RPC path $path")
                }
                return QBittorrentReadOnlyRpc.Response(200, response)
            }
        }
        val client = QBittorrentClient(
            RemoteCredentials("https://example.invalid/", "fixture", "disposable"), wire)
        val shown = requireNotNull(client.labels(hash)).single { it.word == "tag" }
        calls.clear()
        assertEquals(RemotePeerBans.Result.Verified, RemoteLabels.change(client, null, hash, shown, "new", true))
        assertEquals(listOf("torrents/info", "torrents/categories", "torrents/tags", "torrents/addTags", "torrents/info"), calls)
    }

    @Test fun ruTorrentLabelsKeepTheirTextBothWays() {
        for (label in listOf("tv", "a b/c", "é & 100% + x")) assertEquals(label, ClientLabelText.ruTorrent(ClientLabelText.toRuTorrent(label)))
        assertEquals("a%20b", ClientLabelText.toRuTorrent("a b"))
        for (raw in listOf("100%", "a+b", "%FF", "%0A")) assertEquals("text that is not encoded stays as it is", raw, ClientLabelText.ruTorrent(raw))
    }

    @Test fun detailsShowTheClientsLabelsAndSendOneChange() {
        val client = Client(category = "tv")
        rule.setContent { ChunksTheme { Column { RemoteDetailsLabels(hash, "Studio", null, true, client) { true } } } }
        fun wait(text: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(LABELS_TAG).performClick()
        wait("This transfer has no tag on Studio.")
        assertEquals(0, client.writes)
        rule.onNodeWithText("movies").performClick()
        wait("Studio now shows the category as you set it.")
        assertEquals("movies", client.category)
        // The outcome is shown before the finished change releases the controls.
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("$LABELS_TAG.new.tag") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("$LABELS_TAG.new.tag").performTextReplacement("a,b")
        rule.onNodeWithText("Add tag").assertIsNotEnabled()
        rule.onNodeWithTag("$LABELS_TAG.new.tag").performTextReplacement("later")
        rule.onNodeWithText("Add tag").performClick()
        wait("Studio now shows the tag as you set it.")
        assertEquals(listOf("later"), client.tags)
        assertEquals(2, client.writes)
    }
}
