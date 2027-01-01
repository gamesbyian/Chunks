package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.RemotePeerBans.Result
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientSource
import io.github.gamesbyian.chunks.rpc.ClientSourceKind
import io.github.gamesbyian.chunks.rpc.ClientSourceText
import io.github.gamesbyian.chunks.rpc.ClientSources
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O219/O220 on a remote client: exact, reviewed, read back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class RemoteSourcesTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "cd".repeat(20)

    private class Client(vararg addresses: String) : TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        val listed = addresses.toMutableList()
        var private: Boolean? = false
        var apply = true
        var failure: Exception? = null
        var extra: String? = null
        var writes = 0
        override val sourceKinds get() = setOf(ClientSourceKind.TRACKER)
        override suspend fun privateTorrent(hash: String) = private
        override suspend fun sources(hash: String, kind: ClientSourceKind) =
            ClientSources(listed.mapIndexed { index, it -> ClientSource(it, index * 2) }, adds = true, removes = true, orders = true)
        override suspend fun orderTrackers(hash: String, tiers: List<List<ClientSource>>) {
            writes++
            if (apply) { listed.clear(); listed += tiers.flatten().map { it.address }; extra?.let(listed::add) }
            failure?.let { throw it }
        }
        override suspend fun changeSource(hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?) {
            writes++
            if (apply) { add?.let(listed::add); remove?.let { listed.remove(it.address) }; extra?.let(listed::add) }
            failure?.let { throw it }
        }
    }

    private val one = "https://one.example/abc/announce"
    private val two = "udp://two.example:80/announce"

    private fun change(client: Client, add: String? = null, remove: String? = null, shown: List<String> = client.listed.toList()) = runBlocking {
        val list = ClientSources(shown.mapIndexed { index, it -> ClientSource(it, index * 2) }, adds = true, removes = true)
        RemoteSources.change(client, null, hash, ClientSourceKind.TRACKER, list, add, remove?.let { r -> list.entries.first { it.address == r } }, waitMs = 1)
    }

    @Test fun onlyAnExactReadBackCounts() {
        assertEquals(Result.Verified, change(Client(one), add = two))
        assertEquals(Result.Verified, change(Client(one, two), remove = one))
        assertEquals("a lost reply is settled by the list", Result.Verified,
            change(Client(one).apply { failure = ClientWriteUncertainException("lost") }, add = two))
        assertEquals(Result.Uncertain, change(Client(one).apply { apply = false; failure = ClientWriteUncertainException("lost") }, add = two))
        assertTrue(change(Client(one).apply { apply = false }, add = two) is Result.NotConfirmed)
        assertTrue(change(Client(one).apply { extra = "udp://other.example/announce" }, add = two) is Result.NotConfirmed)
        assertTrue(change(Client(one).apply { apply = false; failure = ClientRefusedException("no") }, add = two) is Result.Refused)
    }

    @Test fun aTierMovesOnePlaceEarlierAndKeepsEveryTracker(): Unit = runBlocking {
        val three = "udp://three.example/announce"
        suspend fun move(client: Client, tier: Int) =
            RemoteSources.promote(client, null, hash, requireNotNull(client.sources(hash, ClientSourceKind.TRACKER)), tier, waitMs = 1)
        val client = Client(one, two, three)
        assertEquals(Result.Verified, move(client, 4))
        assertEquals(listOf(one, three, two), client.listed)
        assertTrue("already first", move(client, 0) is Result.Refused)
        assertTrue("no such tier", move(client, 3) is Result.Refused)
        for (state in listOf(true, null)) { client.private = state; assertTrue(move(client, 2) is Result.Refused) }
        assertEquals(1, client.writes)
        assertTrue(move(Client(one, two).apply { extra = three }, 2) is Result.NotConfirmed)
        assertTrue(move(Client(one, two).apply { apply = false }, 2) is Result.NotConfirmed)
        assertEquals(Result.Uncertain, move(Client(one, two).apply { apply = false; failure = ClientWriteUncertainException("lost") }, 2))
        val shared = ClientSources(listOf(ClientSource(one, 0), ClientSource(two, 3), ClientSource(three, 3)), true, true)
        assertEquals("a tier moves whole", listOf(listOf(two, three), listOf(one)), shared.promoted(3)?.map { t -> t.map { it.address } })
    }

    @Test fun aTrackerIsTurnedOffAndOnWithoutLosingItsAddress(): Unit = runBlocking {
        val states = mutableMapOf(one to true, two to true)
        var writes = 0
        var other = false
        val base = Client(one, two)
        val client = object : TorrentClient by base {
            override suspend fun sources(hash: String, kind: ClientSourceKind) = ClientSources(
                states.keys.mapIndexed { index, it -> ClientSource(it, index, enabled = states[it]) }, adds = true, removes = false, switches = true)
            override suspend fun switchSource(hash: String, fresh: ClientSource, on: Boolean) {
                writes++
                states[if (other) one else fresh.address] = on
            }
        }
        suspend fun list() = client.sources(hash, ClientSourceKind.TRACKER)
        suspend fun switch(shown: ClientSources, address: String, to: Boolean) =
            RemoteSources.switch(client, null, hash, shown, shown.entries.first { it.address == address }, to, waitMs = 1)
        val first = list()
        assertEquals(Result.Verified, switch(first, two, false))
        assertEquals(mapOf(one to true, two to false), states)
        assertTrue("the shown list is old", switch(first, two, false) is Result.Refused)
        assertTrue("already off", switch(list(), two, false) is Result.Refused)
        assertEquals(Result.Verified, switch(list(), two, true))
        base.private = null
        assertTrue(switch(list(), two, false) is Result.Refused)
        assertEquals(2, writes)
        base.private = false
        other = true
        assertTrue("another tracker changed", switch(list(), two, false) is Result.NotConfirmed)
        assertTrue("no such command", RemoteSources.switch(base, null, hash, base.sources(hash, ClientSourceKind.TRACKER),
            ClientSource(one), false, waitMs = 1) is Result.Refused)
    }

    @Test fun nothingIsSentForAPrivateChangedDuplicateOrInvalidRequest() {
        val client = Client(one, two)
        fun refused(add: String? = null, remove: String? = null, shown: List<String> = client.listed.toList()) =
            assertTrue("$add $remove", change(client, add, remove, shown) is Result.Refused)
        for (state in listOf(true, null)) { client.private = state; refused(add = "udp://three.example/announce") }
        client.private = false
        refused(add = "udp://three.example/announce", shown = listOf(one))
        refused(add = "HTTPS://ONE.example/%61bc/announce".replace("HTTPS", "https"))
        refused(add = "ftp://three.example/announce")
        refused(add = "udp://three.example/a b")
        client.listed += one
        refused(remove = one)
        repeat(50) { client.listed += "udp://n$it.example/announce" }
        refused(add = "udp://three.example/announce")
        assertEquals(0, client.writes)
        assertEquals("That address contains a user name or password, so it is not sent.",
            RemoteSources.problem(ClientSourceKind.WEB_SEED, "https://me:secret@seed.example/"))
        assertEquals("https://h.example/", ClientSourceText.canonical("HTTPS://H.example"))
        assertEquals("a path keeps its case", "https://h.example/Ab c", ClientSourceText.canonical("https://h.example/Ab%20c"))
    }

    /** WebAPI 2.11.3 splits, decodes once and parses strictly; older versions compare tracker text as it was sent. */
    private class Wire(val api: String) : QBittorrentReadOnlyRpc.Wire {
        val writes = ArrayList<Pair<String, String>>()
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            val text = when (path) {
                "auth/login" -> return QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("SID=fictional-session-000123")))
                "app/version" -> "v5.1.4"
                "app/webapiVersion" -> api
                "app/defaultSavePath" -> "/data"
                "torrents/trackers" -> JSONArray().put(JSONObject().put("url", "** [DHT] **").put("tier", ""))
                    .put(JSONObject().put("url", "https://one.example/a").put("tier", 0)).toString()
                "torrents/webseeds" -> JSONArray().put(JSONObject().put("url", "http://seed.example/a b")).toString()
                else -> {
                    val fields = request.body!!.toString(Charsets.UTF_8).split('&').associate {
                        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                    writes += path to fields.getValue("urls"); ""
                }
            }
            return QBittorrentReadOnlyRpc.Response(200, text)
        }
    }

    @Test fun qBittorrentAddressesAreSentTheWayEachVersionReadsThem(): Unit = runBlocking {
        suspend fun sent(api: String, kind: ClientSourceKind, add: String? = null, remove: String? = null): Pair<String, String> {
            val wire = Wire(api)
            QBittorrentClient(RemoteCredentials("http://127.0.0.1/", "fixture", "disposable"), wire)
                .changeSource(hash, kind, ClientSources(emptyList(), true, true), add, remove?.let { ClientSource(it) })
            return wire.writes.single()
        }
        fun once(text: String) = URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
        val tracker = "https://t.example/a%2Fb|c?k=x%26y"
        assertEquals("torrents/addTrackers" to tracker, sent("2.11.4", ClientSourceKind.TRACKER, add = tracker))
        sent("2.11.4", ClientSourceKind.TRACKER, remove = tracker).let { (path, urls) ->
            assertEquals("torrents/removeTrackers", path)
            assertFalse('|' in urls)
            assertEquals(tracker, once(urls))
        }
        assertEquals("https://t.example/a%2Fb", sent("2.9.3", ClientSourceKind.TRACKER, remove = "https://t.example/a%2Fb").second)
        assertEquals("https://t.example/a", sent("2.11.2", ClientSourceKind.TRACKER, remove = "https://t.example/a").second)
        assertTrue(runCatching { sent("2.11.2", ClientSourceKind.TRACKER, remove = "https://t.example/a%2Fb") }.exceptionOrNull() is ClientRefusedException)
        assertEquals("http://seed.example/a%20b", once(sent("2.11.4", ClientSourceKind.WEB_SEED, add = "http://seed.example/a%20b").second))
        assertEquals("http://seed.example/a%20b", once(sent("2.11.4", ClientSourceKind.WEB_SEED, remove = "http://seed.example/a b").second))
        assertTrue(runCatching { sent("2.9.3", ClientSourceKind.WEB_SEED, add = "http://seed.example/a") }.exceptionOrNull() is ClientRefusedException)
        val old = QBittorrentClient(RemoteCredentials("http://127.0.0.1/", "fixture", "disposable"), Wire("2.9.3"))
        assertEquals(listOf("https://one.example/a" to 0), old.sources(hash, ClientSourceKind.TRACKER)!!.entries.map { it.address to it.tier })
        assertFalse(old.sources(hash, ClientSourceKind.WEB_SEED)!!.adds)
    }

    @Test fun detailsShowOnlyHostsAndConfirmARemoval() {
        val client = Client(one, two)
        rule.setContent { ChunksTheme { Column { RemoteDetailsSources(hash, "Studio", null, true, client) { true } } } }
        val tag = "${ChunksSemantics.PROTOCOL_SOURCES}.tracker"
        fun waitText(text: String) = rule.waitUntil(30_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(tag).performClick()
        waitText("one.example (HTTPS) · tier 0")
        assertEquals(0, rule.onAllNodesWithText("abc", substring = true).fetchSemanticsNodes().size)
        rule.onNodeWithText("Remove two.example (UDP)…").performClick()
        assertEquals(0, client.writes)
        rule.onNodeWithTag("$tag.confirm").performClick()
        waitText("Studio no longer lists two.example (UDP) for this transfer.")
        rule.onNodeWithTag("$tag.address").performTextReplacement("three.example")
        rule.onNodeWithTag("$tag.add").assertIsNotEnabled()
        rule.onNodeWithTag("$tag.address").performTextReplacement("http://three.example/key/announce")
        rule.onNodeWithText("This address is not encrypted.", substring = true).assertExists()
        rule.onNodeWithTag("$tag.add").assertIsEnabled().performClick()
        waitText("Studio now lists three.example (HTTP) for this transfer.")
        assertEquals(listOf(one, "http://three.example/key/announce"), client.listed)
        assertEquals(2, client.writes)
        rule.onNodeWithTag("$tag.order").performClick()
        rule.onNodeWithText("Move tier 2 earlier").performClick()
        rule.onNodeWithText("1. three.example (HTTP)").assertExists()
        assertEquals(2, client.writes)
        rule.onNodeWithTag("$tag.order.confirm").performClick()
        waitText("Studio now lists that tier one place earlier.")
        assertEquals(listOf("http://three.example/key/announce", one), client.listed)
    }
}
