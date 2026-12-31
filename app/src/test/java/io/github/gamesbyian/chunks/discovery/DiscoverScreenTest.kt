package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.awaitAppShell
import android.app.NotificationManager
import android.content.ClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule as createComposeRuleV2
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.ChunksSemantics
import io.github.gamesbyian.chunks.ExternalAddSource
import io.github.gamesbyian.chunks.LazyComposeActions
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.OptionsCategory
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Discover journey on its real composable with a fake HTTPS transport: no network, no engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class DiscoverScreenTest {
    // Use the queued test dispatcher for asynchronous source-loading/refresh continuations.
    @get:Rule val rule = createComposeRuleV2()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private val feed = """<rss><channel><title>ISOs</title>
        <item><title>Distro 1.0</title><link>magnet:?xt=urn:btih:$hash&amp;dn=distro</link></item>
        <item><title>Distro 0.9 beta</title><enclosure url="https://files.example/d.torrent" type="application/x-bittorrent"/></item>
        </channel></rss>"""

    private class Keys : SealingKeys {
        private val k = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun encryptionKey(): SecretKey = k
        override fun decryptionKey(): SecretKey = k
        override fun erase() {}
    }

    private fun readyDiscoverySwitch(state: ToggleableState) =
        hasTestTag("chunks.discover.enabled") and isEnabled() and hasClickAction() and
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, state)

    private fun awaitSourceForm(state: ToggleableState) {
        val ready = readyDiscoverySwitch(state)
        // The heading is rendered while the source store is still loading.
        rule.waitUntil(5_000) {
            rule.onAllNodes(ready).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }

    @Before fun reset() {
        listOf("chunks_discovery_v1", FeedSubscriptionStore.PREFS, "chunks_discovery_seen_v1", DiscoverySavedFilterStore.PREFS, DiscoverySavedFilterStore.SEARCH_PREFS, DiscoveryWatchStore.PREFS).forEach {
            context.getSharedPreferences(it, 0).edit().clear().commit()
        }
        DiscoveryRuntime.resetForTest(); DiscoveryResults.clear()
    }

    @Test fun markScheduledListingWithoutOpeningAddOrContactingTheProvider() {
        val sources = FeedSubscriptionStore(context, Keys())
        val saved = (sources.add("Release fixture", "https://feeds.example/rss") as FeedSubscriptionStore.Saved.Persisted).subscription
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        assertEquals(saved, sources.list().single())
        val entries = (FeedParser.parse(feed.toByteArray()) as FeedParse.Parsed).entries
        DiscoveryResults.states[saved.id] = FeedRefreshState.Updated("ISOs", entries,
            System.currentTimeMillis(), false, requireNotNull(sources.ticket(saved)), setOf(0))
        val reviewed = mutableListOf<ExternalAddSource>()
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { reviewed += it },
                fetcherFactory = { error("No source request") }, storeFactory = { sources })
        }
        awaitSourceForm(ToggleableState.On)
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.mark_reviewed"))
        rule.waitUntil(5_000) { DiscoverySeenStore(context).isSeen("btih:$hash") }
        assertFalse(DiscoverySeenStore(context).isSeen(entries[1].reviewKey(saved.id)))
        assertTrue(reviewed.isEmpty())
        val list = rule.onNodeWithTag("chunks.discover")
        list.performScrollToNode(hasText("Reviewed before", substring = true))
        rule.onNodeWithTag("chunks.discover.mark_reviewed").assertDoesNotExist()
    }

    @Test fun choosingAFeedAlertFilterUsesTheSavedFilterOwnerAndSendsNothing() {
        val sources = FeedSubscriptionStore(context, Keys())
        val saved = DiscoverySavedFilterStore(context, Keys())
        assertEquals(DiscoverySavedFilterStore.Saved.Persisted, saved.add("distro -beta"))
        val feed = (sources.add("Release fixture", "https://feeds.example/rss") as FeedSubscriptionStore.Saved.Persisted).subscription
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { error("An alert setting cannot open Add") },
                fetcherFactory = { error("An alert setting cannot read a source") }, storeFactory = { sources },
                filterStoreFactory = { saved },
                searchStoreFactory = { DiscoverySavedFilterStore(it, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS, "search") },
                syncWatch = {})
        }
        LazyComposeActions.activateOnce(rule, hasText("Filter alerts for Release fixture…") and hasClickAction())
        LazyComposeActions.activateOnce(rule, hasText("Use filter · distro -beta") and hasClickAction(), scrollToTarget = false)
        val watch = DiscoveryWatchStore(context)
        rule.waitUntil(5_000) { watch.settings().alertFilters[feed.id] == DiscoveryWatchPolicy.filterIdentity("distro -beta") }
        assertTrue(!watch.settings().enabled)
        assertTrue(saved.remove("distro -beta"))
        assertEquals(DiscoveryWatchPolicy.filterIdentity("distro -beta"), watch.settings().alertFilters[feed.id])
    }

    @Test fun replacingCredentialsRetiresOnlyTheReviewedScheduleAndInvalidatesTheReview() {
        val sources = FeedSubscriptionStore(context, Keys())
        val watch = DiscoveryWatchStore(context)
        val query = DiscoveryWatchPolicy.filterIdentity("reviewed query")
        for (host in listOf("first.example", "second.example")) {
            val source = (sources.add(host, "https://$host/api", kind = FeedSubscription.Kind.TORZNAB,
                apiKey = "old-fixture-key") as FeedSubscriptionStore.Saved.Persisted).subscription
            assertTrue(watch.setSearchWatch(source.id, query) { true })
        }
        val original = sources.list().single { it.label == "first.example" }
        val other = sources.list().single { it.label == "second.example" }
        val owner = requireNotNull(sources.ticket(original))
        val before = watch.beginWatch().first
        assertTrue(watch.replaceIndexerKey(sources, original, "new-fixture-key") is FeedSubscriptionStore.Saved.Persisted)
        assertFalse(owner.current)
        assertFalse(watch.currentWatch(before))
        assertEquals(mapOf(other.id to query), watch.settings().searches)
        assertFalse(watch.setSearchWatch(original.id, query) { owner.current })
        assertTrue(watch.replaceIndexerKey(sources, original, "stale-key") is FeedSubscriptionStore.Saved.Refused)
        assertEquals("new-fixture-key", sources.list().single { it.id == original.id }.apiKey)
    }

    @Test fun reviewingASavedIndexerSearchUsesTheExactSourceForBackgroundAndManualChecks() {
        val sources = FeedSubscriptionStore(context, Keys())
        val saved = DiscoverySavedFilterStore(context, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS, "search")
        val query = "distro release"
        assertEquals(DiscoverySavedFilterStore.Saved.Persisted, saved.add(query))
        val source = (sources.add("Exact indexer", "https://saved-indexer.example/api", kind = FeedSubscription.Kind.TORZNAB,
            apiKey = "only-fixture-key") as FeedSubscriptionStore.Saved.Persisted).subscription
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        val requests = java.util.concurrent.CopyOnWriteArrayList<URI>()
        val publicAddress = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val transport = TorrentLinkTransport { uri, _, _ ->
            requests += uri
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = -1L
                override fun header(name: String): String? = null
                override fun body() = feed.byteInputStream()
                override fun close() = Unit
            }
        }
        val fetcher = { gate: DiscoveryGate -> DiscoveryFeedFetcher(gate, { listOf(publicAddress) }, transport, { 1_000L }) }
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { error("Background results cannot enter Add without a listing review") },
                fetcherFactory = fetcher, storeFactory = { sources }, searchStoreFactory = { saved }, syncWatch = {})
        }
        val list = rule.onNodeWithTag("chunks.discover")
        val queryField = "chunks.discover.query"
        LazyComposeActions.replaceText(rule, hasTestTag(queryField), query)
        fun activate(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
        activate("Review scheduling on Exact indexer")
        LazyComposeActions.replaceText(rule, hasTestTag("chunks.discover.schedule.category"), "2000")
        activate("Schedule this saved search")
        val watch = DiscoveryWatchStore(context)
        rule.waitUntil(5_000) { watch.settings().searches[source.id] == DiscoveryWatchPolicy.filterIdentity(query) + ":2000" }
        assertTrue(!watch.settings().enabled)
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.watch"))
        rule.waitUntil(5_000) { watch.settings().enabled }

        assertTrue("Watch setup is not a request", requests.isEmpty())
        assertEquals(0, DiscoveryWatch.runOnce(context, sourceStore = sources, searchStore = saved,
            fetcher = fetcher))
        assertEquals("t=search&q=distro%20release&apikey=only-fixture-key&limit=50&offset=0&cat=2000", requests.single().rawQuery)
        assertTrue(DiscoveryResults.searchQuery.value == null)
        activate("View checked results from Exact indexer")
        list.performScrollToNode(hasText("Distro 1.0"))
        rule.onNodeWithText("Distro 1.0").assertExists()
        assertEquals(1, requests.size)
        // Simulate the saved baseline of an empty feed before the next real pass.
        assertTrue(watch.write(mapOf(source.id to DiscoveryWatchPolicy.FeedState(0, 0, emptyList(), true)), null))
        assertEquals(2, DiscoveryWatch.runOnce(context, sourceStore = sources, searchStore = saved,
            fetcher = fetcher, notifier = {}))
        val savedState = watch.states()
        rule.runOnIdle { DiscoveryResults.clear() }
        activate("Check this search on Exact indexer now")
        rule.waitUntil(5_000) { DiscoveryResults.searchStates[source.id] is FeedRefreshState.Updated }
        assertEquals(3, requests.size)
        assertEquals(requests[0], requests[2])
        val restored = DiscoveryResults.searchStates[source.id] as FeedRefreshState.Updated
        assertEquals(setOf(0, 1), restored.watchMatches)
        assertEquals(savedState, watch.states())
        list.performScrollToNode(hasText("Only matches from background checks"))
        activate("Stop scheduled search on Exact indexer")
        rule.waitUntil(5_000) { watch.settings().searches.isEmpty() }
        assertEquals(query, DiscoveryResults.searchQuery.value)
        assertEquals(3, requests.size)
    }

    @Test fun savedFeedSignInIsUsedOnlyOnRefreshAndRemovalHoldsTheSource() {
        val feedKeys = TestFeedSignInKeys()
        val sources = FeedSubscriptionStore(context, Keys(), feedKeys::forSource)
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<URI, Map<String, String>>>())
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Unexpected anonymous read")

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                headers: Map<String, String>): TorrentLinkHop {
                requests += uri to headers
                return object : TorrentLinkHop {
                    override val status = 200
                    override val contentLength = -1L
                    override fun header(name: String): String? = null
                    override fun body() = ByteArrayInputStream(feed.toByteArray())
                    override fun close() = Unit
                }
            }
        }
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { error("Refresh cannot open Add") },
                fetcherFactory = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport, { 1_000L }) },
                storeFactory = { sources }, filterStoreFactory = { DiscoverySavedFilterStore(it, Keys()) },
                searchStoreFactory = { DiscoverySavedFilterStore(it, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS, "search") },
                syncWatch = {})
        }
        val list = rule.onNodeWithTag("chunks.discover")
        fun enter(tag: String, text: String) {
            list.performScrollToNode(hasTestTag(tag))
            rule.onNodeWithTag(tag).performTextInput(text)
        }
        fun tap(tag: String) = LazyComposeActions.activateOnce(rule, hasTestTag(tag))
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        awaitSourceForm(ToggleableState.On)
        enter("chunks.discover.feed_url", "https://private-feed.example/rss")
        tap("chunks.discover.require_feed_signin")
        enter("chunks.discover.feed_signin_name", "Authorization")
        enter("chunks.discover.feed_signin_value", "Bearer feed-fixture")
        tap("chunks.discover.save_feed")
        rule.waitUntil(5_000) { sources.list().singleOrNull()?.signIn != null }
        val sourceId = requireNotNull(sources.list().singleOrNull()).id
        assertTrue(requests.isEmpty())
        tap("chunks.discover.refresh")
        rule.waitUntil(5_000) { DiscoveryResults.states.values.any { it is FeedRefreshState.Updated } }
        assertEquals(listOf(URI("https://private-feed.example/rss") to mapOf("Authorization" to "Bearer feed-fixture")), requests)
        action("Remove sign-in…")
        action("Remove feed sign-in")
        rule.waitUntil(5_000) { sources.list().singleOrNull()?.let { it.requiresSignIn && it.signIn == null } == true }
        list.performScrollToNode(hasTestTag("chunks.discover.refresh"))
        rule.onNodeWithTag("chunks.discover.refresh").assertIsNotEnabled()
        rule.waitUntil(5_000) { DiscoveryResults.states[sourceId] == null }
        assertEquals(1, requests.size)
    }

    @Test fun checkedSourceStatusCopiesOnlyTheVisibleAccountFactsAndRevokesOnDisable() {
        val sources = FeedSubscriptionStore(context, Keys())
        val name = "Lab Cafe\u0301"
        val saved = sources.add(name, "https://feeds.example/owned-path/rss?key=secret-value")
            as FeedSubscriptionStore.Saved.Persisted
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { error("Copy cannot open Add") },
                fetcherFactory = { error("Copy cannot fetch a source") }, storeFactory = { sources },
                filterStoreFactory = { DiscoverySavedFilterStore(it, Keys()) },
                searchStoreFactory = { DiscoverySavedFilterStore(it, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS, "search") },
                syncWatch = {})
        }
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        action("Review source status for $name")
        rule.onNodeWithTag("chunks.discover.refresh").assertDoesNotExist()
        rule.onNodeWithText("Remove feed").assertDoesNotExist()
        action("Copy source status")
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals("$name\nRSS/Atom feed · contacts feeds.example\nNot refreshed yet",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        val toggle = hasTestTag("chunks.discover.enabled")
        LazyComposeActions.activateOnce(rule, toggle)
        rule.waitUntil(5_000) { !DiscoveryRuntime.gate(context).enabled && !DiscoveryResults.changingEnabled.value }
        rule.onNodeWithText("Copy source status").assertDoesNotExist()
        LazyComposeActions.activateOnce(rule, toggle)
        rule.waitUntil(5_000) { DiscoveryRuntime.gate(context).enabled && !DiscoveryResults.changingEnabled.value }
        rule.onNodeWithText("Copy source status").assertDoesNotExist()
        action("Review source status for $name")
        action("Done reviewing source status")
        rule.onNodeWithTag("chunks.discover.refresh").assertExists()
        assertEquals(saved.subscription, sources.list().single())
    }

    @Test fun v2ComparisonHandsOnlyTheChosenListingToAdd() {
        val sources = FeedSubscriptionStore(context, Keys())
        val hosts = listOf("first.example", "second.example")
        for (host in hosts) {
            assertTrue(sources.add(host, "https://$host/api", kind = FeedSubscription.Kind.TORZNAB,
                apiKey = "fixture") is FeedSubscriptionStore.Saved.Persisted)
        }
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val reviewed = mutableListOf<ExternalAddSource>()
        fun magnet(host: String) = "magnet:?xt=urn:btmh:1220${"a".repeat(64)}&tr=https%3A%2F%2Ftracker.example%2F$host"
        val transport = TorrentLinkTransport { uri, _, _ ->
            requests += uri.host
            val body = """<rss><channel><item><title>Release from ${uri.host}</title>
                <link><![CDATA[${magnet(uri.host)}]]></link></item></channel></rss>""".toByteArray()
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = body.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = ByteArrayInputStream(body)
                override fun close() = Unit
            }
        }
        val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { reviewed += it },
                fetcherFactory = { DiscoveryFeedFetcher(it, { listOf(publicIp) }, transport, { 1L }) },
                storeFactory = { sources })
        }
        awaitSourceForm(ToggleableState.On)
        LazyComposeActions.replaceText(rule, hasTestTag("chunks.discover.query"), "release")
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.search"))
        rule.waitUntil(5_000) {
            requests.size == 2 && DiscoveryResults.searchStates.values.count { it is FeedRefreshState.Updated } == 2
        }
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.compare"))
        LazyComposeActions.activateOnce(rule, hasText("Next listing") and hasClickAction(), scrollToTarget = false)
        rule.onNodeWithText("Listing 2 of 2", substring = true).assertExists()
        rule.onNodeWithText("V2 magnet", substring = true).assertExists()
        LazyComposeActions.activateOnce(rule, hasText("Jump to listing") and hasClickAction(), scrollToTarget = false)
        rule.onNodeWithTag("chunks.discover.jump.0").performClick()
        rule.onNodeWithText("Listing 1 of 2", substring = true).assertExists()
        val chosen = hosts.single { rule.onAllNodesWithText("Release from $it", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(reviewed.isEmpty())
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.review_add"), scrollToTarget = false)
        assertEquals(listOf(ExternalAddSource.Magnet(magnet(chosen))), reviewed)
        assertEquals(hosts, requests.sorted())
    }

    @Test fun refreshingTheSameMagnetClosesTheComparisonOfThePreviousListings() {
        val sources = FeedSubscriptionStore(context, Keys())
        for (host in listOf("first.example", "second.example")) {
            val stored = sources.add(host, "https://$host/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "fixture")
            assertTrue(stored is FeedSubscriptionStore.Saved.Persisted)
        }
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        val revision = AtomicInteger(1)
        val requests = AtomicInteger()
        val transport = TorrentLinkTransport { uri, _, _ ->
            requests.incrementAndGet()
            val title = "Release ${revision.get()} from ${uri.host}"
            val body = """<rss xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel>
                <item><title>$title</title><torznab:attr name="magneturl" value="magnet:?xt=urn:btih:$hash"/></item>
                </channel></rss>""".toByteArray()
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = body.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = ByteArrayInputStream(body)
                override fun close() = Unit
            }
        }
        val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { error("Comparing results cannot open an Add review") },
                fetcherFactory = { DiscoveryFeedFetcher(it, { listOf(publicIp) }, transport, { revision.get().toLong() }) },
                storeFactory = { sources })
        }
        awaitSourceForm(ToggleableState.On)
        LazyComposeActions.replaceText(rule, hasTestTag("chunks.discover.query"), "release")
        val compare = hasTestTag("chunks.discover.compare")
        val list = rule.onNodeWithTag("chunks.discover")
        fun search(expectedRequests: Int) {
            LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.search"))
            rule.waitUntil(5_000) {
                requests.get() == expectedRequests &&
                    DiscoveryResults.searchStates.values.count { it is FeedRefreshState.Updated } == 2
            }
        }

        search(2)
        LazyComposeActions.activateOnce(rule, compare)
        val next = hasText("Next listing") and hasClickAction()
        LazyComposeActions.activateOnce(rule, next, scrollToTarget = false)
        rule.onNodeWithText("Listing 2 of 2", substring = true).assertExists()

        revision.set(2)
        search(4)
        list.performScrollToNode(compare)
        rule.onNode(compare).assertExists()
        rule.onNode(next).assertDoesNotExist()
        LazyComposeActions.activateOnce(rule, compare)
        rule.onNodeWithText("Listing 1 of 2", substring = true).assertExists()
        assertEquals(1, rule.onAllNodesWithText("Release 2 from", substring = true).fetchSemanticsNodes().size)
        assertEquals(4, requests.get())
    }

    @Test fun offByDefaultThenManualRefreshShowsAttributedResultsAndOnlyOpensAddReview() {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val requests = java.util.Collections.synchronizedList(mutableListOf<URI>())
        val reviewed = mutableListOf<ExternalAddSource>()
        val transport = TorrentLinkTransport { uri, _, _ ->
            requests += uri
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = -1L
                override fun header(name: String): String? = null
                override fun body() = ByteArrayInputStream(feed.toByteArray())
                override fun close() {}
            }
        }
        val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val persisted = FeedSubscriptionStore(context, Keys())
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { reviewed += it },
                fetcherFactory = { DiscoveryFeedFetcher(it, { listOf(publicIp) }, transport, { 0L }) },
                storeFactory = { FeedSubscriptionStore(it, Keys()) },
                filterStoreFactory = { DiscoverySavedFilterStore(it, Keys()) },
                searchStoreFactory = { DiscoverySavedFilterStore(it, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS, "search") })
        }
        val list = rule.onNodeWithTag("chunks.discover")
        val enableTag = hasTestTag("chunks.discover.enabled")
        rule.onNodeWithTag("chunks.discover.enabled").assertIsOff()
        rule.onNodeWithText("Discovery is off", substring = true).assertIsDisplayed()

        // A feed can be saved while off; the outgoing host is disclosed before any request.
        awaitSourceForm(ToggleableState.Off)
        val readyOff = readyDiscoverySwitch(ToggleableState.Off)
        list.performScrollToNode(hasTestTag("chunks.discover.feed_url"))
        rule.onNodeWithTag("chunks.discover.feed_url").performTextInput("https://feeds.example/rss?key=SECRET")
        rule.onNodeWithText("Chunks will contact feeds.example when you refresh or turn on background feed checks",
            substring = true).assertExists()
        list.performScrollToNode(hasTestTag("chunks.discover.save_feed"))
        rule.onNodeWithTag("chunks.discover.save_feed").assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(15_000) { persisted.list().singleOrNull()?.host == "feeds.example" }
        // Storage and the lazily rendered row commit separately.
        rule.waitUntil(15_000) {
            runCatching { list.performScrollToNode(hasTestTag("chunks.discover.refresh")) }.isSuccess
        }
        rule.onNodeWithTag("chunks.discover.refresh").assertIsNotEnabled()
        assertTrue("no request while Discovery is off", requests.isEmpty())

        val readyOn = readyDiscoverySwitch(ToggleableState.On)
        list.performScrollToNode(enableTag)
        rule.onNodeWithTag("chunks.discover.enabled").assertIsOff().assertIsEnabled().performClick()
        // The persisted volatile gate may become On before the UI continuation
        // completes syncWatch and clears changingEnabled. Do not dispatch Refresh
        // until the same real switch has recomposed to its actionable On state.
        rule.waitUntil(5_000) {
            DiscoveryRuntime.gate(context).enabled && !DiscoveryResults.changingEnabled.value &&
                rule.onAllNodes(readyOn).fetchSemanticsNodes().size == 1
        }
        assertTrue(DiscoveryGate.PreferencesStore(context).read().enabled)
        rule.onNodeWithTag("chunks.discover.enabled").assertIsOn().assertIsEnabled()
        assertTrue("enabling alone makes no request", requests.isEmpty())
        list.performScrollToNode(hasTestTag("chunks.discover.refresh"))
        rule.onNodeWithTag("chunks.discover.refresh").assertIsEnabled().performClick()
        rule.waitUntil(5_000) { DiscoveryResults.states.values.any { it is FeedRefreshState.Updated } }
        assertEquals(1, requests.size)
        list.performScrollToNode(hasTestTag("chunks.discover.count"))
        rule.onNodeWithText("2 items from your feeds").assertExists()
        list.performScrollToNode(hasTestTag("chunks.discover.select_text"))
        rule.onNodeWithTag("chunks.discover.select_text").assertHeightIsAtLeast(48.dp).performClick()
        list.performScrollToNode(hasText("Distro 1.0"))
        rule.onNodeWithTag("chunks.discover.review_add").assertDoesNotExist()
        LazyComposeActions.activateOnce(rule, hasContentDescription("Copy full title for Distro 1.0") and hasClickAction())
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals("Distro 1.0", clipboard.primaryClip?.getItemAt(0)?.text.toString())
        LazyComposeActions.activateOnce(rule, hasContentDescription("Copy result values for Distro 1.0") and hasClickAction())
        LazyComposeActions.activateOnce(rule, hasContentDescription("Copy Listed v1 info hash for Distro 1.0") and hasClickAction())
        assertEquals(hash, clipboard.primaryClip?.getItemAt(0)?.text.toString())
        LazyComposeActions.activateOnce(rule, hasContentDescription("Copy Source host for Distro 1.0") and hasClickAction())
        assertEquals("feeds.example", clipboard.primaryClip?.getItemAt(0)?.text.toString())
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        assertTrue(reviewed.isEmpty())
        assertEquals(1, requests.size)
        list.performScrollToNode(hasTestTag("chunks.discover.select_text"))
        rule.onNodeWithTag("chunks.discover.select_text").performClick()
        list.performScrollToNode(hasText("Distro 1.0"))
        rule.onAllNodesWithTag("chunks.discover.review_add")[0].performClick()
        rule.waitForIdle()
        assertEquals("only the Add review is opened, with the exact magnet",
            listOf(ExternalAddSource.Magnet("magnet:?xt=urn:btih:$hash&dn=distro")), reviewed)
        rule.waitUntil(5_000) { DiscoverySeenStore(context).isSeen("btih:$hash") }

        // Filter explains what it hides.
        list.performScrollToNode(hasTestTag("chunks.discover.filter"))
        rule.onNodeWithTag("chunks.discover.filter").performTextInput("-beta")
        rule.onNodeWithText("1 of 2 items shown", substring = true).assertExists()
        rule.onNodeWithTag("chunks.discover.filter_explained").assertExists()
        list.performScrollToNode(hasTestTag("chunks.discover.why_hidden"))
        rule.onNodeWithTag("chunks.discover.why_hidden").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("hidden: contains \"beta\"", substring = true).assertExists()
        rule.onNodeWithTag("chunks.discover.why_hidden").performClick()

        // A saved filter is sealed, counts unreviewed matches and only narrows the list.
        list.performScrollToNode(hasTestTag("chunks.discover.save_filter"))
        rule.onNodeWithTag("chunks.discover.save_filter").performClick()
        rule.waitUntil(5_000) { DiscoverySavedFilterStore(context, Keys()).list() == listOf("-beta") }
        assertTrue("filter words are not stored in clear", context.getSharedPreferences(DiscoverySavedFilterStore.PREFS, 0)
            .all.values.none { it.toString().contains("beta") })
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.discover.saved_filter").fetchSemanticsNodes().isNotEmpty() }
        list.performScrollToNode(hasTestTag("chunks.discover.saved_filter"))
        rule.onNodeWithText("-beta · 0 new").assertExists()
        rule.onNodeWithTag("chunks.discover.saved_filter").performClick()
        rule.onNodeWithText("2 items from your feeds").assertExists()
        rule.onNodeWithTag("chunks.discover.saved_filter").performClick()
        rule.onNodeWithText("1 of 2 items shown", substring = true).assertExists()
        rule.onNodeWithTag("chunks.discover.remove_filter").assertExists()
        assertEquals("filters make no request", 1, requests.size)

        // Background checks are their own consent; choosing them schedules Android's job and reads nothing now.
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        list.performScrollToNode(hasTestTag("chunks.discover.watch"))
        rule.onNodeWithTag("chunks.discover.watch").assertIsOff().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { scheduler.getPendingJob(DiscoveryWatch.JOB_ID) != null }
        assertEquals(60 * 60_000L, scheduler.getPendingJob(DiscoveryWatch.JOB_ID)!!.intervalMillis)
        // JobScheduler becomes observable before the settings readback reaches Compose.
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("chunks.discover.watch_status").fetchSemanticsNodes().size == 1
        }
        rule.onNodeWithTag("chunks.discover.watch_status").assertExists()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Open feed notification settings").fetchSemanticsNodes().size == 1
        }
        list.performScrollToNode(hasText("Open feed notification settings"))
        rule.onNodeWithText("Open feed notification settings").assertHeightIsAtLeast(48.dp).assertIsEnabled()
        assertEquals("choosing background checks sends nothing now", 1, requests.size)

        // Off forgets fetched results and disables refresh.
        list.performScrollToNode(hasTestTag("chunks.discover.enabled"))
        rule.onNodeWithTag("chunks.discover.enabled").performClick()
        rule.waitUntil(5_000) {
            !DiscoveryRuntime.gate(context).enabled && !DiscoveryResults.changingEnabled.value &&
                DiscoveryResults.states.isEmpty() && rule.onAllNodes(readyOff).fetchSemanticsNodes().size == 1
        }
        assertTrue(!DiscoveryGate.PreferencesStore(context).read().enabled)
        rule.onNodeWithTag("chunks.discover.enabled").assertIsOff().assertIsEnabled()
        rule.waitUntil(5_000) { scheduler.getPendingJob(DiscoveryWatch.JOB_ID) == null }
        assertTrue("the background choice stays saved while off", DiscoveryWatchStore(context).settings().enabled)
        rule.waitForIdle()
        rule.onAllNodesWithTag("chunks.discover.result").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        assertEquals(1, requests.size)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class DiscoverSearchTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private class Keys : SealingKeys {
        private val k = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun encryptionKey(): SecretKey = k
        override fun decryptionKey(): SecretKey = k
        override fun erase() {}
    }

    @Before fun reset() {
        listOf("chunks_discovery_v1", FeedSubscriptionStore.PREFS, "chunks_discovery_seen_v1", DiscoverySavedFilterStore.PREFS, DiscoverySavedFilterStore.SEARCH_PREFS, DiscoveryWatchStore.PREFS).forEach {
            context.getSharedPreferences(it, 0).edit().clear().commit()
        }
        DiscoveryRuntime.resetForTest(); DiscoveryResults.clear()
        DiscoveryRuntime.gate(context).setEnabled(true)
        val store = FeedSubscriptionStore(context, Keys())
        store.add("Good", "https://good.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "GOODKEY")
        store.add("Expired", "https://expired.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "OLDKEY")
        store.add("A feed", "https://feed.example/rss")
    }

    @Test fun rememberedDestinationsExcludeNewAndRecreatedSourcesAndFailClosedOnDamage() {
        val owner = FeedSubscriptionStore(context, Keys())
        val indexers = owner.list().filter { it.kind == FeedSubscription.Kind.TORZNAB }
        val good = indexers.single { it.host == "good.example" }
        assertEquals(null, owner.searchSelection())
        assertFalse(owner.rememberSearchSelection(indexers, setOf("unknown")))
        assertTrue(owner.rememberSearchSelection(indexers, setOf(good.id)))
        val reopened = FeedSubscriptionStore(context, Keys())
        assertEquals(setOf(good.id), reopened.searchSelection())
        assertTrue(reopened.remove(good.id))
        reopened.add("Replacement", good.url, kind = FeedSubscription.Kind.TORZNAB, apiKey = "OTHER")
        val latest = reopened.list().filter { it.kind == FeedSubscription.Kind.TORZNAB }
        assertFalse(reopened.rememberSearchSelection(indexers, setOf(good.id)))
        assertTrue(latest.none { it.id in requireNotNull(reopened.searchSelection()) })
        assertTrue(reopened.rememberSearchSelection(latest, emptySet()))
        assertEquals(emptySet<String>(), reopened.searchSelection())
        val prefs = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0)
        assertTrue(prefs.edit().putString("sealed_indexer_selection", "damaged").commit())
        assertEquals(emptySet<String>(), reopened.searchSelection())
        assertTrue(latest.all { it in reopened.list() })
    }

    @Test fun restoredSearchRoutesOnlyToTheSavedIndexer() {
        val store = FeedSubscriptionStore(context, Keys())
        val sources = store.list().filter { it.kind == FeedSubscription.Kind.TORZNAB }
        assertTrue(store.rememberSearchSelection(sources, setOf(sources.single { it.host == "good.example" }.id)))
        store.add("Another", "https://new.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "NEW")
        val hosts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val transport = TorrentLinkTransport { uri, _, _ ->
            hosts += uri.host
            throw java.io.IOException("End of fixture")
        }
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { error("No Add") },
                fetcherFactory = { DiscoveryFeedFetcher(it, { listOf(publicIp) }, transport, { 0L }) },
                storeFactory = { FeedSubscriptionStore(it, Keys()) }, syncWatch = {})
        }
        LazyComposeActions.replaceText(rule, hasTestTag("chunks.discover.query"), "distro")
        assertTrue(hosts.isEmpty())
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.search"))
        rule.waitUntil(5_000) { DiscoveryResults.searchStates.values.any { it is FeedRefreshState.Failed } }
        assertEquals(listOf("good.example"), hosts.toList())
        assertEquals(1, DiscoveryResults.searchStates.size)
    }

    @Test fun searchQueriesOnlyIndexersAttributesResultsAndNamesAuthFailures() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<URI>())
        val transport = TorrentLinkTransport { uri, _, _ ->
            requests += uri
            val body = if (uri.host == "good.example") """<rss xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel>
                <item><title>Distro 1.0</title><guid>1</guid><torznab:attr name="magneturl" value="magnet:?xt=urn:btih:$hash"/>
                <torznab:attr name="seeders" value="12"/></item></channel></rss>"""
                else """<error code="100" description="bad key"/>"""
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = -1L
                override fun header(name: String): String? = null
                override fun body() = ByteArrayInputStream(body.toByteArray())
                override fun close() {}
            }
        }
        val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val reviewed = mutableListOf<ExternalAddSource>()
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = { reviewed += it },
                fetcherFactory = { DiscoveryFeedFetcher(it, { listOf(publicIp) }, transport, { 0L }) },
                storeFactory = { FeedSubscriptionStore(it, Keys()) },
                filterStoreFactory = { DiscoverySavedFilterStore(it, Keys()) },
                searchStoreFactory = { DiscoverySavedFilterStore(it, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS, "search") })
        }
        val list = rule.onNodeWithTag("chunks.discover")
        LazyComposeActions.replaceText(rule, hasTestTag("chunks.discover.query"), "distro 1.0")
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.search"))
        rule.waitUntil(5_000) { DiscoveryResults.searchStates.size == 2 &&
            DiscoveryResults.searchStates.values.none { it == FeedRefreshState.Refreshing } }
        assertEquals("one request per indexer, none to the feed", setOf("good.example", "expired.example"),
            requests.map { it.host }.toSet())
        assertEquals(2, requests.size)
        assertTrue(requests.single { it.host == "good.example" }.rawQuery.contains("q=distro%201.0"))
        rule.onNodeWithText("Expired: " + FeedParser.INDEXER_AUTH).assertExists()
        list.performScrollToNode(hasText("Distro 1.0"))
        rule.onNodeWithText("12 seeders (reported by indexer)", substring = true).assertExists()
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.review_add"))
        rule.waitForIdle()
        assertEquals(listOf(ExternalAddSource.Magnet("magnet:?xt=urn:btih:$hash")), reviewed)
        assertEquals("reviewing makes no further request", 2, requests.size)

        // A saved search is sealed and sends nothing until the person taps it.
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.save_search"))
        rule.waitUntil(5_000) { DiscoverySavedFilterStore(context, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS).list() == listOf("distro 1.0") }
        assertTrue(context.getSharedPreferences(DiscoverySavedFilterStore.SEARCH_PREFS, 0).all.values.none { it.toString().contains("distro") })
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.discover.saved_search").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("saving a search sends nothing", 2, requests.size)
        list.performScrollToNode(hasTestTag("chunks.discover.saved_search"))
        rule.onNodeWithTag("chunks.discover.saved_search").assertHeightIsAtLeast(48.dp)
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.saved_search"))
        rule.waitUntil(5_000) { requests.size == 4 && DiscoveryResults.searchStates.values.none { it == FeedRefreshState.Refreshing } }
        assertEquals("one tap re-runs it once per indexer", 2, requests.drop(2).map { it.host }.toSet().size)

        LazyComposeActions.activateOnce(rule, hasText("Expired · expired.example") and hasClickAction())
        assertEquals("changing providers does not dispatch a search", 4, requests.size)
        LazyComposeActions.activateOnce(rule, hasText("Remember selected indexers") and hasClickAction())
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasText("Saved search destinations · 1 selected")).fetchSemanticsNodes().isNotEmpty()
        }
        val owner = FeedSubscriptionStore(context, Keys())
        assertEquals(setOf(owner.list().single { it.host == "good.example" }.id), owner.searchSelection())
        assertEquals(4, requests.size)
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.saved_search"))
        rule.waitUntil(5_000) { requests.size == 5 && DiscoveryResults.searchStates.values.none { it == FeedRefreshState.Refreshing } }
        assertEquals("good.example", requests.last().host)
        assertEquals(1, DiscoveryResults.searchStates.size)
    }

    @Test fun anExpiredIndexerKeyIsReplacedInPlaceAndUsedForTheNextSearch() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<URI>())
        val transport = TorrentLinkTransport { uri, _, _ ->
            requests += uri
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = -1L
                override fun header(name: String): String? = null
                override fun body() = ByteArrayInputStream("<rss><channel></channel></rss>".toByteArray())
                override fun close() {}
            }
        }
        val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        rule.setContent {
            DiscoverScreen(onBack = {}, onReviewAdd = {},
                fetcherFactory = { DiscoveryFeedFetcher(it, { listOf(publicIp) }, transport, { 0L }) },
                storeFactory = { FeedSubscriptionStore(it, Keys()) },
                filterStoreFactory = { DiscoverySavedFilterStore(it, Keys()) },
                searchStoreFactory = { DiscoverySavedFilterStore(it, Keys(), DiscoverySavedFilterStore.SEARCH_PREFS, "search") })
        }
        val list = rule.onNodeWithTag("chunks.discover")
        val expired = FeedSubscriptionStore(context, Keys()).list().single { it.label == "Expired" }
        val replaceExpired = hasTestTag("chunks.discover.replace_key") and
            hasContentDescription("Replace key for ${expired.label}")
        rule.waitUntil(5_000) { runCatching { list.performScrollToNode(replaceExpired) }.isSuccess }
        rule.onNode(replaceExpired).assertHeightIsAtLeast(48.dp).assertIsEnabled().performClick()
        rule.onNodeWithTag("chunks.discover.new_key").performTextInput("FRESHKEY")
        rule.onNodeWithTag("chunks.discover.save_key").assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("The key for Expired was replaced.").fetchSemanticsNodes().isNotEmpty() }
        val saved = FeedSubscriptionStore(context, Keys()).list().associateBy { it.label }
        assertEquals("FRESHKEY", saved.getValue("Expired").apiKey)
        assertEquals("GOODKEY", saved.getValue("Good").apiKey)
        assertEquals(expired.id, saved.getValue("Expired").id)
        assertTrue("replacing a key sends nothing", requests.isEmpty())

        LazyComposeActions.replaceText(rule, hasTestTag("chunks.discover.query"), "x")
        LazyComposeActions.activateOnce(rule, hasTestTag("chunks.discover.search"))
        rule.waitUntil(5_000) { requests.size == 2 }
        val sent = requests.associate { it.host to it.rawQuery }
        assertTrue(sent.getValue("expired.example").endsWith("apikey=FRESHKEY"))
        assertTrue("each key goes only to its own indexer", sent.getValue("good.example").endsWith("apikey=GOODKEY"))
    }
}

/** Real app routing: Options → Downloads & storage → Discover, with no request made. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class DiscoverRouteTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()

    @Test fun discoverIsReachableFromOptionsAndStartsOff() {
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
        rule.onNodeWithTag(OptionsCategory.DOWNLOADS.tag).performScrollTo().performClick()
        // Options panels above the button finish loading off the main thread and can move it after a
        // scroll; wait for the Low storage panel to load before scrolling to and pressing the button.
        rule.waitUntil(10_000) { runCatching {
            rule.onNodeWithTag("chunks.options.space_guard").assertIsEnabled() }.isSuccess }
        rule.onNodeWithTag("chunks.options.discover").performScrollTo().assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.discover.enabled").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("chunks.discover.enabled").assertIsOff()
        rule.onNodeWithText("Back").performClick()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).assertExists()
    }
}
