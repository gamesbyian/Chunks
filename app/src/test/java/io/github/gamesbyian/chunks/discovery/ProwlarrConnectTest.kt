package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.PinnedServiceHttp
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.ServiceHttpFailure
import io.github.gamesbyian.chunks.ServiceHttpProblem
import io.github.gamesbyian.chunks.ServiceRequestNotSent
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.normalServiceBase
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P6 Prowlarr adapter without a service: strict addresses, the key only in Prowlarr's header to its own origin, no
 * redirect followed, a non-Prowlarr answer refused, only ticked torrent indexers added (once), and the panel never
 * offers an unsupported indexer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h2400dp-xxhdpi")
class ProwlarrConnectTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val sourceKeys = TestFeedSignInKeys()
    private val key = "0123456789abcdef0123456789abcdef"

    private class Keys : SealingKeys {
        private val k = SecretKeySpec(ByteArray(32) { (it + 9).toByte() }, "AES")
        override fun encryptionKey(): SecretKey = k
        override fun decryptionKey(): SecretKey = k
        override fun erase() {}
    }

    private class Gate(var on: Boolean = true) : DiscoveryGate.Store {
        override fun read() = DiscoveryGate.Settings(enabled = on)
        override fun write(settings: DiscoveryGate.Settings): Boolean { on = settings.enabled; return true }
    }

    @Before fun reset() { context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).edit().clear().commit() }

    private val status = """{"appName":"Prowlarr","version":"3.1.0.5799"}"""
    private val indexers = """[{"id":1,"name":"Public One","protocol":"torrent","enable":true,"privacy":"public"},
        {"id":2,"name":"Usenet Two","protocol":"usenet","enable":true,"privacy":"private"},
        {"id":3,"name":"Off Three","protocol":"torrent","enable":false,"privacy":"private"},
        {"id":4,"name":"Private Four","protocol":"torrent","enable":true,"privacy":"private"}]"""

    private class Http(val replies: Map<String, Pair<Int, String>>) : ServiceHttp {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<URI, Map<String, String>>>()
        override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
            seen += uri to headers
            val (code, body) = replies[uri.toString()] ?: throw IOException("unexpected")
            return code to body.toByteArray()
        }
    }

    private fun prowlarr(base: String = "https://prowlarr.example/base") = Http(mapOf(
        "$base/api/v1/system/status" to (200 to status), "$base/api/v1/indexer" to (200 to indexers)))

    @Test fun ambiguousIdentityOrIndexerFieldsDoNotCreateAReview() {
        val base = "https://prowlarr.example/base"
        val statusUrl = "$base/api/v1/system/status"
        val indexersUrl = "$base/api/v1/indexer"
        val conflictingIdentity = Http(mapOf(
            statusUrl to (200 to """{"appName":"Other","appName":"Prowlarr"}"""),
            indexersUrl to (200 to indexers)
        ))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.NOT_PROWLARR),
            ProwlarrClient(DiscoveryGate(Gate()), conflictingIdentity).check(base, key))
        assertEquals(listOf(statusUrl), conflictingIdentity.seen.map { it.first.toString() })
        val conflictingIndexer = Http(mapOf(statusUrl to (200 to status),
            indexersUrl to (200 to """[{"id":1,"id":2,"name":"Indexer","protocol":"torrent","enable":true}]""")))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.UNEXPECTED),
            ProwlarrClient(DiscoveryGate(Gate()), conflictingIndexer).check(base, key))
    }

    @Test fun retiredResponseBodyDoesNotClaimAnAuthenticatedRequestWasNeverSent() {
        val uri = URI("https://prowlarr.example/api/v1/command")
        var current = true
        var sent = 0
        var closed = false
        val transport = TorrentLinkTransport { target, _, _ ->
            assertEquals(uri, target)
            sent++
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = 2L
                override fun header(name: String): String? = null
                override fun body() = object : java.io.ByteArrayInputStream(byteArrayOf(1, 2)) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        current = false
                        return super.read(buffer, offset, minOf(length, 1))
                    }
                }
                override fun close() { closed = true }
            }
        }
        val http = PinnedServiceHttp(traffic = WebTraffic.PROWLARR, resolve = { listOf(InetAddress.getByName("207.241.224.2")) },
            transport = transport)
        val error = org.junit.Assert.assertThrows(IOException::class.java) {
            http.sendGet(uri, emptyMap()) { current }
        }
        assertFalse(error is ServiceRequestNotSent)
        assertEquals(1, sent)
        assertTrue(closed)
    }

    @Test fun reviewReportsOnlyBoundedNumericCategoriesAndGeneralSearchCapability() {
        val base = "https://prowlarr.example/base"
        val json = """[{"id":1,"name":"Music","protocol":"torrent","enable":true,
            "capabilities":{"searchParams":["Q"],"categories":[{"id":3000,"name":"Audio",
            "subCategories":[{"id":3010,"name":"MP3"},{"id":3020.5,"name":"Wrong"}]}]}},
            {"id":2,"name":"Special","protocol":"torrent","enable":true,"capabilities":{"searchParams":[]}},
            {"id":2.5,"name":"Ambiguous","protocol":"torrent","enable":true}]"""
        val http = Http(mapOf("$base/api/v1/system/status" to (200 to status), "$base/api/v1/indexer" to (200 to json)))
        val seen = ProwlarrClient(DiscoveryGate(Gate()), http).check(base, key) as ProwlarrCheck.Connected
        assertEquals(2, http.seen.size)
        assertEquals(listOf(1, 2), seen.indexers.map { it.id })
        assertEquals(1, seen.skipped)
        val music = seen.indexers.first()
        assertEquals(mapOf(3000 to "Audio", 3010 to "MP3"), music.categories)
        assertTrue(music.categoriesIncomplete)
        assertEquals(true, music.textSearch)
        assertNull(music.unsupported)
        assertNotNull(seen.indexers.last().unsupported)
    }

    @Test fun refreshComparesIndexerIdsAndShowsChangedDisclosureAndCapabilities() {
        val first = ProwlarrIndexer(3, "Old", "torrent", true, "public", mapOf(1 to "A", 2 to "B"), true)
        val revised = first.copy(name = "New", enabled = false, privacy = "private", categories = mapOf(2 to "C", 3 to "D"),
            textSearch = null, categoriesIncomplete = true)
        val other = first.copy(id = 4)
        assertTrue(compareIndexers(listOf(first, other), listOf(other, first)).isEmpty())
        val differences = compareIndexers(listOf(first, other), listOf(revised, first.copy(id = 2)))
        assertEquals(listOf(2, 3, 4), differences.map { it.id })
        assertEquals(listOf("Previous name · Old", "Now disabled", "Privacy · public → private",
            "General search · yes → unknown", "New category numbers · 3", "Absent category numbers · 1",
            "Changed category names · 2", "Category comparison incomplete"), differences[1].changes)
        assertFalse(differences.toString().contains("private"))
        val invalid = org.json.JSONObject().put("id", 3).put("enable", true).put("protocol", "torr\u202eent")
        assertNotNull(requireNotNull(readProwlarrIndexer(invalid)).unsupported)
    }

    @Test fun addressesAreStrict() {
        assertEquals("https://prowlarr.example/base", normalServiceBase(" https://Prowlarr.Example/base/ "))
        assertEquals("https://prowlarr.example:9696", normalServiceBase("https://prowlarr.example:9696"))
        listOf("http://prowlarr.example", "https://u:p@prowlarr.example", "https://prowlarr.example/?apikey=x",
            "https://prowlarr.example/#x", "https://prowlarr.example/../x", "prowlarr.example").forEach {
            assertNull(it, normalServiceBase(it))
        }
    }

    @Test fun theKeyGoesOnlyInProwlarrsHeaderAndTheIndexersAreRead() {
        val http = prowlarr()
        val connected = ProwlarrClient(DiscoveryGate(Gate()), http).check("https://prowlarr.example/base/", key) as ProwlarrCheck.Connected
        assertEquals("3.1.0.5799", connected.version)
        assertEquals(listOf(1, 2, 3, 4), connected.indexers.map { it.id })
        assertEquals(listOf(null, "Usenet indexer: Chunks searches torrent indexers only.", "Turned off in Prowlarr.", null),
            connected.indexers.map { it.unsupported })
        http.seen.forEach { (uri, headers) ->
            assertEquals("prowlarr.example", uri.host)
            assertNull("never in the address", uri.rawQuery)
            assertEquals(key, headers["X-Api-Key"])
        }

        val redirect = Http(mapOf("https://p.example/api/v1/system/status" to (302 to "")))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.REDIRECTED), ProwlarrClient(DiscoveryGate(Gate()), redirect).check("https://p.example", key))
        assertEquals("no redirect is followed", 1, redirect.seen.size)
        val other = Http(mapOf("https://p.example/api/v1/system/status" to (200 to """{"appName":"Sonarr"}""")))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.NOT_PROWLARR), ProwlarrClient(DiscoveryGate(Gate()), other).check("https://p.example", key))
        assertEquals("the indexer list is never read from something else", 1, other.seen.size)
        val off = prowlarr()
        assertEquals(ProwlarrCheck.Stopped, ProwlarrClient(DiscoveryGate(Gate(false)), off).check("https://prowlarr.example/base", key))
        assertTrue(off.seen.isEmpty())

        // Discovery turned off while the first request runs: the indexer list is not requested.
        val store = Gate(); val gate = DiscoveryGate(store)
        val midway = object : ServiceHttp {
            val seen = ArrayList<URI>()
            override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
                seen += uri; gate.setEnabled(false); return 200 to status.toByteArray()
            }
        }
        assertEquals(ProwlarrCheck.Stopped, ProwlarrClient(gate, midway).check("https://prowlarr.example", key))
        assertEquals(1, midway.seen.size)
    }

    @Test fun revokingASavedProwlarrSourceDuringResolutionStopsBeforeTheTransport() {
        val root = "https://prowlarr.example/base"
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val saved = (store.add("Fixture", "$root/1/api", kind = FeedSubscription.Kind.TORZNAB,
            apiKey = key, prowlarrBase = root) as FeedSubscriptionStore.Saved.Persisted).subscription
        val review = requireNotNull(ProwlarrDisconnectReview.from(saved, store.list()))
        val ticket = requireNotNull(store.ticket(saved))
        var resolves = 0
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) =
                error("A revoked source cannot use an anonymous transport")
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop =
                error("A revoked source cannot submit its authenticated request")
        }
        val http = PinnedServiceHttp(traffic = WebTraffic.PROWLARR, resolve = {
            resolves++
            assertEquals(FeedSubscriptionStore.DisconnectResult.CONFIRMED, store.disconnectProwlarr(review))
            listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        }, transport = transport)
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.SOURCE_CHANGED),
            ProwlarrClient(DiscoveryGate(Gate()), http).checkSaved(ticket))
        assertEquals(1, resolves)
        assertFalse(ticket.current)
    }

    @Test fun theProductionTransportRefusesPlainHttpAndPrivateAddressesBeforeAnyRequest() {
        var sent = 0
        val transport = TorrentLinkTransport { _, _, _ -> sent++; error("no request") }
        val local = PinnedServiceHttp(traffic = WebTraffic.PROWLARR, resolve = { listOf(InetAddress.getByName("192.168.1.5")) }, transport = transport)
        val e = runCatching { local.get(URI("https://prowlarr.lan/api/v1/indexer"), mapOf("X-Api-Key" to key)) }.exceptionOrNull()
        assertEquals(ServiceHttpProblem.PRIVATE_ADDRESS, (e as? ServiceHttpFailure)?.problem)
        val plain = runCatching { local.get(URI("http://prowlarr.example/api/v1/indexer"), emptyMap()) }.exceptionOrNull()
        assertEquals(ServiceHttpProblem.INVALID_ADDRESS, (plain as? ServiceHttpFailure)?.problem)
        assertEquals(0, sent)
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.LOCAL_NETWORK),
            ProwlarrClient(DiscoveryGate(Gate()), local).check("https://prowlarr.lan", key))
    }

    @Test fun onlyTickedTorrentIndexersAreAddedAndNeverTwice() {
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val connected = ProwlarrClient(DiscoveryGate(Gate()), prowlarr()).check("https://prowlarr.example/base", key) as ProwlarrCheck.Connected
        val first = requireNotNull(connected.saveSelected(store, connected.indexers.map { it.id }.toSet(), 5L))
        assertEquals(listOf("Public One", "Private Four"), first.added)
        val saved = store.list()
        assertEquals(listOf("https://prowlarr.example/base/1/api", "https://prowlarr.example/base/4/api"), saved.map { it.url })
        assertTrue(saved.all { it.kind == FeedSubscription.Kind.TORZNAB && it.apiKey == key })
        val again = requireNotNull(connected.saveSelected(store, setOf(1), 6L))
        assertEquals(listOf("Public One"), again.alreadyThere)
        assertEquals(2, store.list().size)
        assertEquals("https://prowlarr.example/base/1/api?t=search&q=distro&apikey=$key", saved.first().searchUrl("distro"))
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun thePanelOffersOnlySupportedIndexersAndAddsTheTickedOnes() {
        val imported = ArrayList<List<Int>>()
        val client = ProwlarrClient(DiscoveryGate(Gate()), prowlarr())
        rule.setContent {
            ProwlarrConnectSection(enabled = true, check = { b, k -> client.check(b, k) },
                import = { _, picked -> imported += picked.toList(); "Added ${picked.size}." })
        }
        rule.onNodeWithTag("$PROWLARR_TAG.base").performTextInput("https://prowlarr.example/base")
        rule.onNodeWithTag("$PROWLARR_TAG.key").performTextInput(key)
        rule.onNodeWithTag("$PROWLARR_TAG.check").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Prowlarr 3.1.0.5799: 4 indexer(s). Nothing is added until you choose.")
        rule.onNodeWithTag("$PROWLARR_TAG.indexer.2").assertIsNotEnabled()
        rule.onNodeWithTag("$PROWLARR_TAG.indexer.3").assertIsNotEnabled()
        rule.onNodeWithTag("$PROWLARR_TAG.indexer.4").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("$PROWLARR_TAG.add").performClick()
        waitText("Added 1.")
        assertEquals(listOf(listOf(4)), imported)
    }

    @Test fun withDiscoveryOffThePanelCannotConnect() {
        rule.setContent { ProwlarrConnectSection(enabled = false, check = { _, _ -> error("no") }, import = { _, _ -> error("no") }) }
        rule.onNodeWithTag("$PROWLARR_TAG.base").performTextInput("https://prowlarr.example")
        rule.onNodeWithTag("$PROWLARR_TAG.key").performTextInput(key)
        rule.onNodeWithTag("$PROWLARR_TAG.check").assertIsNotEnabled()
        waitText("Turn on Discovery to connect.")
    }

    @Test fun changingTheAddressOrKeyRetiresTheIndexersBeforeAnyImport() {
        val client = ProwlarrClient(DiscoveryGate(Gate()), prowlarr())
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val root = "https://prowlarr.example/base"
        rule.setContent {
            ProwlarrConnectSection(enabled = true, check = client::check,
                import = { verified, selected -> ProwlarrImport.describe(requireNotNull(verified.saveSelected(store, selected, 5L))) })
        }
        val base = rule.onNodeWithTag("$PROWLARR_TAG.base")
        val credential = rule.onNodeWithTag("$PROWLARR_TAG.key")
        base.performTextInput(root)
        credential.performTextInput(key)
        fun review() {
            rule.onNodeWithTag("$PROWLARR_TAG.check").performClick()
            waitText("Public One")
            rule.onNodeWithTag("$PROWLARR_TAG.indexer.1").performClick()
        }
        review()
        base.performTextReplacement("https://other.example/alternate")
        rule.onNodeWithTag("$PROWLARR_TAG.add").assertDoesNotExist()
        assertTrue(store.list().isEmpty())
        base.performTextReplacement(root)
        review()
        val newKey = "changed-key-after-review"
        credential.performTextReplacement(newKey)
        rule.onNodeWithTag("$PROWLARR_TAG.add").assertDoesNotExist()
        assertTrue(store.list().isEmpty())
        review()
        rule.onNodeWithTag("$PROWLARR_TAG.add").performClick()
        waitText("Added 1: Public One.")
        val saved = store.list().single()
        assertEquals("$root/1/api", saved.url)
        assertEquals(newKey, saved.apiKey)
    }

    @Test fun switchingDiscoveryOffAndOnDoesNotReauthorizeThePreviousReview() {
        val gate = DiscoveryGate(Gate())
        val client = ProwlarrClient(gate, prowlarr())
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val root = "https://prowlarr.example/base"
        val earlier = client.check(root, key) as ProwlarrCheck.Connected
        assertTrue(gate.setEnabled(false))
        assertTrue(gate.setEnabled(true))
        assertNull(earlier.saveSelected(store, setOf(1), 5L))
        assertTrue(store.list().isEmpty())
        val current = client.check(root, key) as ProwlarrCheck.Connected
        assertEquals(listOf("Public One"), current.saveSelected(store, setOf(1), 6L)?.added)
    }

    @Test fun anExplicitSavedReviewReopensTheSealedConnectionAndRotationRevokesThatReview() {
        val root = "https://prowlarr.example/base"
        val gate = DiscoveryGate(Gate())
        val initialStore = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val first = ProwlarrClient(gate, prowlarr()).check(root, key) as ProwlarrCheck.Connected
        assertEquals(listOf("Public One"), first.saveSelected(initialStore, setOf(1), 5L)?.added)
        val prefs = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0)
        val record = requireNotNull(prefs.getString(FeedSubscriptionStore.K_RECORD, null))
        assertTrue(key !in record && root !in record)

        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val saved = store.list().single()
        assertEquals(root, saved.prowlarrBase)
        val http = prowlarr()
        val client = ProwlarrClient(gate, http)
        val ticket = requireNotNull(store.ticket(saved))
        assertTrue(http.seen.isEmpty())
        val reviewed = client.checkSaved(ticket) as ProwlarrCheck.Connected
        assertEquals(listOf("$root/api/v1/system/status", "$root/api/v1/indexer"), http.seen.map { it.first.toString() })
        assertTrue(http.seen.all { (_, headers) -> headers["X-Api-Key"] == key })
        assertEquals(listOf(saved.id), store.list().map { it.id })

        val newKey = "replacement-key"
        assertTrue(store.replaceApiKey(saved.id, newKey) is FeedSubscriptionStore.Saved.Persisted)
        assertNull(reviewed.saveSelected(store, setOf(4), 6L))
        http.seen.clear()
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.SOURCE_CHANGED), client.checkSaved(ticket))
        assertTrue(http.seen.isEmpty())
        val rotated = requireNotNull(store.ticket(store.list().single()))
        val current = client.checkSaved(rotated) as ProwlarrCheck.Connected
        assertTrue(http.seen.all { (_, headers) -> headers["X-Api-Key"] == newKey })
        assertEquals(listOf("Private Four"), current.saveSelected(store, setOf(4), 7L)?.added)
        assertEquals(listOf("$root/1/api", "$root/4/api"), store.list().map { it.url })
        assertTrue(store.remove(saved.id))
        assertNull(current.saveSelected(store, setOf(1), 8L))
    }

    @Test fun existingTorznabCredentialsStayIndependentWhenAReviewedProwlarrSignInIsWithdrawn() {
        val root = "https://prowlarr.example/base"
        val keys = Keys()
        val store = FeedSubscriptionStore(context, keys, sourceKeys::forSource)
        val existing = (store.add("Existing One", "$root/1/api", 5L, FeedSubscription.Kind.TORZNAB, key)
            as FeedSubscriptionStore.Saved.Persisted).subscription
        val independent = (store.add("Other Origin", "https://other.example/base/1/api", 5L, FeedSubscription.Kind.TORZNAB,
            "other-key") as FeedSubscriptionStore.Saved.Persisted).subscription
        val oldTicket = requireNotNull(store.ticket(existing))
        val http = prowlarr()
        val client = ProwlarrClient(DiscoveryGate(Gate()), http)
        val direct = client.check(root, key) as ProwlarrCheck.Connected
        val result = requireNotNull(direct.saveSelected(store, setOf(1, 4), 6L))
        assertEquals(listOf(existing.label), result.independent)
        assertEquals(listOf("Private Four"), result.added)
        assertTrue(result.alreadyThere.isEmpty())
        assertTrue(ProwlarrImport.describe(result).contains("Managed separately in Sources: Existing One."))
        val roster = store.list()
        assertEquals(listOf(existing, independent), roster.take(2))
        assertTrue(oldTicket.current)
        assertNull(ProwlarrDisconnectReview.from(existing, roster))
        val linked = roster.single { it.prowlarrBase == root }
        val disconnect = requireNotNull(ProwlarrDisconnectReview.from(linked, roster))
        assertEquals(listOf(linked), disconnect.sources)
        val disk = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0)
        val mixedRecord = requireNotNull(disk.getString(FeedSubscriptionStore.K_RECORD, null))

        assertEquals(FeedSubscriptionStore.DisconnectResult.CONFIRMED, store.disconnectProwlarr(disconnect))
        assertEquals(listOf(existing, independent, linked.copy(apiKey = null)), store.list())
        assertTrue(disk.edit().putString(FeedSubscriptionStore.K_RECORD, mixedRecord).commit())
        val reopened = FeedSubscriptionStore(context, keys, sourceKeys::forSource)
        val reopenedRoster = reopened.list()
        assertEquals(listOf(existing, independent, linked.copy(apiKey = null)), reopenedRoster)
        assertNull(reopenedRoster.last().searchUrl("distro"))
        assertEquals("https://other.example/base/1/api?t=search&q=distro&apikey=other-key", reopenedRoster[1].searchUrl("distro"))
        http.seen.clear()
        reopenedRoster.forEach { source ->
            assertEquals(ProwlarrCheck.Refused(ProwlarrClient.SOURCE_CHANGED), client.checkSaved(requireNotNull(reopened.ticket(source))))
        }
        assertTrue(http.seen.isEmpty())
    }

    @Test fun savedComparisonKeepsOtherKeysBasesAndIndependentSourcesSeparate() {
        val root = "https://prowlarr.example/base"
        val gate = DiscoveryGate(Gate())
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        fun add(label: String, id: Int, credential: String, base: String = root, managed: Boolean = true) {
            assertTrue(store.add(label, "$base/$id/api", kind = FeedSubscription.Kind.TORZNAB,
                apiKey = credential, prowlarrBase = base.takeIf { managed }) is FeedSubscriptionStore.Saved.Persisted)
        }
        add("First", 1, key)
        add("Absent", 5, key)
        add("Elsewhere", 6, key, "https://prowlarr.example/other")
        add("Alternate", 3, "a-different-key")
        add("Independent", 4, key, managed = false)
        val roster = store.list()
        val http = prowlarr()
        val current = ProwlarrClient(gate, http).checkSaved(requireNotNull(store.ticket(roster.first()))) as ProwlarrCheck.Connected
        val compared = requireNotNull(current.compareSaved(roster))
        assertEquals(listOf("Absent"), compared.absent)
        assertEquals("Saved with this sign-in", compared.labels[1])
        assertTrue(compared.labels.getValue(3).startsWith("Saved separately"))
        assertTrue(compared.labels.getValue(4).startsWith("Independent"))
        assertEquals(roster, store.list())
        assertTrue(gate.setEnabled(false))
        assertNull(current.compareSaved(roster))
        assertEquals(2, http.seen.size)
    }

    @Test fun savedRefreshRechecksItsLeaseBetweenRequestsAndCannotExpandTheRoster() {
        val root = "https://prowlarr.example/base"
        val gate = DiscoveryGate(Gate())
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val first = ProwlarrClient(gate, prowlarr()).check(root, key) as ProwlarrCheck.Connected
        assertEquals(ProwlarrCheck.Stopped, first.refresh { true })
        first.saveSelected(store, setOf(1), 5L)
        val roster = store.list()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                paths.add(path)
                val body = (if (path.endsWith("/status")) status else indexers).toByteArray()
                it.sendResponseHeaders(if (it.requestHeaders.getFirst("X-Api-Key") == key) 200 else 403, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        try {
            val client = ProwlarrClient(gate, ServiceHttp { uri, headers ->
                require(uri.host == "prowlarr.example")
                val conn = URI("http://127.0.0.1:${server.address.port}${uri.path}").toURL().openConnection() as java.net.HttpURLConnection
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                try { conn.responseCode to conn.inputStream.use { it.readBytes() } } finally { conn.disconnect() }
            })
            val saved = client.checkSaved(requireNotNull(store.ticket(roster.single()))) as ProwlarrCheck.Connected
            paths.clear()
            val next = saved.refresh { true } as ProwlarrCheck.Connected
            assertEquals(listOf("/base/api/v1/system/status", "/base/api/v1/indexer"), paths.toList())
            assertEquals(roster, store.list())
            paths.clear()
            assertEquals(ProwlarrCheck.Stopped, next.refresh { paths.isEmpty() })
            assertEquals(listOf("/base/api/v1/system/status"), paths.toList())
            gate.setEnabled(false)
            gate.setEnabled(true)
            assertEquals(ProwlarrCheck.Stopped, next.refresh { true })
            assertEquals(1, paths.size)
        } finally { server.stop(0) }
    }

    @Test fun theSavedSignInIsUsedOnlyAfterChoosingItAndImportStillNeedsApproval() {
        val root = "https://prowlarr.example/base"
        val gate = DiscoveryGate(Gate())
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val first = ProwlarrClient(gate, prowlarr()).check(root, key) as ProwlarrCheck.Connected
        first.saveSelected(store, setOf(1), 5L)
        val roster = store.list()
        val http = prowlarr()
        val client = ProwlarrClient(gate, http)
        rule.setContent {
            ProwlarrConnectSection(enabled = true, check = { _, _ -> error("manual check") },
                import = { reviewed, ids -> ProwlarrImport.describe(requireNotNull(reviewed.saveSelected(store, ids, 6L))) },
                savedSources = roster, checkSaved = { client.checkSaved(requireNotNull(store.ticket(it))) })
        }
        rule.onNodeWithText("Use a saved Prowlarr sign-in").performClick()
        assertTrue(http.seen.isEmpty())
        rule.onNodeWithTag("$PROWLARR_TAG.saved.${roster.single().id}").performClick()
        waitText("Private Four")
        waitText("Saved with this sign-in")
        waitText("Available to add")
        rule.onNodeWithText("Refresh and compare now").performClick()
        rule.waitUntil(10_000) { http.seen.size == 4 }
        waitText("Refresh this sign-in every 15 minutes")
        assertEquals(roster, store.list())
        rule.onNodeWithText("Refresh this sign-in every 15 minutes").performClick()
        waitText("Stop refreshing indexers")
        rule.onNodeWithTag("$PROWLARR_TAG.check").assertIsNotEnabled()
        rule.onNodeWithTag("$PROWLARR_TAG.add").assertIsNotEnabled()
        rule.onNodeWithTag("$PROWLARR_TAG.indexer.4").performClick()
        assertEquals(roster, store.list())
        rule.onNodeWithTag("$PROWLARR_TAG.add").performClick()
        waitText("Added 1: Private Four.")
        assertEquals(listOf("$root/1/api", "$root/4/api"), store.list().map { it.url })
    }

    @Test fun disconnectRevokesTheReviewedExactSignInAndKeepsOtherSignInsAndSourceRows() {
        val base = "https://prowlarr.example/base"
        val other = "https://prowlarr.example/another"
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val first = ProwlarrClient(DiscoveryGate(Gate()), prowlarr()).check(base, key) as ProwlarrCheck.Connected
        first.saveSelected(store, setOf(1, 4), 5L)
        store.add("Other origin path", "$other/1/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = key, prowlarrBase = other)
        val before = store.list()
        val initial = requireNotNull(ProwlarrDisconnectReview.from(before[0], before))
        val retired = requireNotNull(store.ticket(before[0]))
        val otherKey = "another-sign-in"
        assertTrue(store.replaceApiKey(before[1].id, otherKey) is FeedSubscriptionStore.Saved.Persisted)
        assertEquals(FeedSubscriptionStore.DisconnectResult.CHANGED, store.disconnectProwlarr(initial))
        assertTrue(retired.current)
        assertEquals(key, store.list().first().apiKey)
        val current = requireNotNull(ProwlarrDisconnectReview.from(before[0], store.list()))
        assertEquals(listOf(before[0]), current.sources)
        assertEquals(FeedSubscriptionStore.DisconnectResult.CONFIRMED, store.disconnectProwlarr(current))
        assertFalse(retired.current)
        val reopened = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource).list()
        assertEquals(before.map { it.id }, reopened.map { it.id })
        assertEquals(listOf(null, otherKey, key), reopened.map { it.apiKey })
        assertNull(reopened.first().searchUrl("distro"))
    }

    @Test fun disconnectFromThePanelRequiresConfirmationAndWorksWithDiscoveryOff() {
        val root = "https://prowlarr.example/base"
        val gate = DiscoveryGate(Gate())
        val store = FeedSubscriptionStore(context, Keys(), sourceKeys::forSource)
        val checked = ProwlarrClient(gate, prowlarr()).check(root, key) as ProwlarrCheck.Connected
        checked.saveSelected(store, setOf(1, 4), 5L)
        val saved = store.list()
        assertTrue(gate.setEnabled(false))
        rule.setContent {
            ProwlarrConnectSection(enabled = false, check = { _, _ -> error("Discovery off") }, import = { _, _ -> error("Discovery off") },
                savedSources = saved, checkSaved = { error("Discovery off") }, disconnect = { store.disconnectProwlarr(it) })
        }
        rule.onNodeWithText("Manage saved Prowlarr sign-ins").performClick()
        rule.onNodeWithText("Review disconnect for Public One · Prowlarr").performClick()
        assertEquals(saved, store.list())
        rule.onNodeWithText("Disconnect sign-in").performClick()
        waitText("Prowlarr sign-in removed.")
        assertEquals(saved.map { it.id }, store.list().map { it.id })
        assertTrue(store.list().all { it.searchUrl("distro") == null })
    }

    @Test fun disconnectDoesNotConfirmWhenOneKeystoreErasureFailsEvenAfterSavingTheHeldGroup() {
        val root = "https://prowlarr.example/base"
        val keys = Keys()
        val store = FeedSubscriptionStore(context, keys, sourceKeys::forSource)
        val checked = ProwlarrClient(DiscoveryGate(Gate()), prowlarr()).check(root, key) as ProwlarrCheck.Connected
        assertEquals(listOf("Public One", "Private Four"), checked.saveSelected(store, setOf(1, 4), 5L)?.added)
        val current = store.list()
        val affected = requireNotNull(ProwlarrDisconnectReview.from(current.first(), current))
        val tickets = current.map { requireNotNull(store.ticket(it)) }
        sourceKeys.blockErase(current.first().id)
        assertEquals(FeedSubscriptionStore.DisconnectResult.UNCONFIRMED, store.disconnectProwlarr(affected))
        assertTrue(tickets.none { it.current })
        val reopened = FeedSubscriptionStore(context, keys, sourceKeys::forSource).list()
        assertEquals(current.map { it.copy(apiKey = null) }, reopened)
        assertTrue(reopened.all { it.searchUrl("distro") == null })
        assertNotNull(sourceKeys.forSource(current.first().id).decryptionKey())
        assertNull(sourceKeys.forSource(current.last().id).decryptionKey())
    }

    @Test fun aFailedDisconnectRereadsTheOlderRosterWithoutRegainingEitherKey() {
        val root = "https://prowlarr.example/base"
        val keys = Keys()
        val initial = FeedSubscriptionStore(context, keys, sourceKeys::forSource)
        val http = prowlarr()
        val client = ProwlarrClient(DiscoveryGate(Gate()), http)
        val checked = client.check(root, key) as ProwlarrCheck.Connected
        assertEquals(listOf("Public One", "Private Four"), checked.saveSelected(initial, setOf(1, 4), 5L)?.added)
        assertTrue(initial.add("Separate indexer", "https://other.example/api", kind = FeedSubscription.Kind.TORZNAB,
            apiKey = "other-key") is FeedSubscriptionStore.Saved.Persisted)
        val disk = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0)
        val previous = disk.getString(FeedSubscriptionStore.K_RECORD, null)
        val rejecting = object : SharedPreferences by disk {
            override fun edit(): SharedPreferences.Editor {
                val edit = disk.edit()
                return object : SharedPreferences.Editor by edit {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        edit.putString(key, value)
                        return this
                    }
                    override fun commit() = false
                }
            }
        }
        val wrapper = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String?, mode: Int) = rejecting
        }
        val failing = FeedSubscriptionStore(wrapper, keys, sourceKeys::forSource)
        val sources = failing.list()
        val review = requireNotNull(ProwlarrDisconnectReview.from(sources.first(), sources))
        assertEquals(FeedSubscriptionStore.DisconnectResult.UNCONFIRMED, failing.disconnectProwlarr(review))
        assertEquals(previous, disk.getString(FeedSubscriptionStore.K_RECORD, null))

        val fresh = FeedSubscriptionStore(context, keys, sourceKeys::forSource)
        val retained = fresh.list()
        assertEquals(sources.map { it.id }, retained.map { it.id })
        assertEquals(listOf(null, null, "other-key"), retained.map { it.apiKey })
        http.seen.clear()
        retained.take(2).forEach { source ->
            assertNull(source.searchUrl("distro"))
            assertEquals(ProwlarrCheck.Refused(ProwlarrClient.SOURCE_CHANGED), client.checkSaved(requireNotNull(fresh.ticket(source))))
        }
        assertTrue(http.seen.isEmpty())
    }
}
