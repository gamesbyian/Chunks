package io.github.gamesbyian.chunks.discovery

import android.app.job.JobScheduler
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.AppNoticeChannel
import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscoveryWatchTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hour = 3_600_000L
    private val feed = FeedSubscription("f1", "Feed", "https://feeds.example/rss", 0)
    private val other = FeedSubscription("f2", "Other", "https://other.example/rss", 0)
    private val indexer = FeedSubscription("i1", "Idx", "https://idx.example/api", 0, FeedSubscription.Kind.TORZNAB, "K")

    private fun entry(key: String, title: String) = FeedEntry(key, title, "magnet:?xt=urn:btih:" + "a".repeat(40), null,
        null, null, null, null, false, null, null)
    private fun fetched(vararg e: FeedEntry) = FeedFetch.Fetched(FeedParse.Parsed("T", e.toList(), false), 0)

    @Before fun reset() {
        listOf("chunks_discovery_v1", DiscoveryWatchStore.PREFS, "chunks_discovery_seen_v1",
            FeedSubscriptionStore.PREFS, DiscoverySavedFilterStore.SEARCH_PREFS).forEach {
            context.getSharedPreferences(it, 0).edit().clear().commit()
        }
        DiscoveryRuntime.resetForTest(); DiscoveryResults.clear()
        context.getSystemService(JobScheduler::class.java).cancelAll()
    }

    @Test fun watchAndReviewShareWarmSeenHistoryAcrossMarksAndClear() {
        val watch = DiscoveryRuntime.seen(context)
        val review = DiscoveryRuntime.seen(context)
        val key = "entry"
        assertFalse(watch.isSeen(key))
        review.markSeen(listOf(key))
        assertTrue(watch.isSeen(key))
        assertTrue(DiscoverySeenStore(context).isSeen(key))
        review.clear()
        assertFalse(watch.isSeen(key))
    }

    @Test fun previewUsesWatchRulesAndDistinctReviewKeysWithoutAdvancingTheBaseline() {
        val saved = listOf("distro -beta", "provider:feeds.example sports")
        val entries = listOf(entry("a", "Distro"), entry("a", "Distro duplicate"),
            entry("b", "Distro beta"), entry("c", "Sports"))
        val counts = DiscoveryWatchPolicy.AlertConditions(saved).preview(feed, entries, hour)
        assertEquals(3, counts[DiscoveryWatchPolicy.ANY_NEW_ITEM])
        assertEquals(2, counts[null])
        for (filter in saved) {
            val id = DiscoveryWatchPolicy.filterIdentity(filter)
            val baseline = mapOf(feed.id to DiscoveryWatchPolicy.FeedState(0, 0, emptyList(), true))
            val actual = DiscoveryWatchPolicy.run(listOf(feed), baseline, saved, hour, hour, { false },
                { fetched(*entries.toTypedArray()) }, alertFilters = mapOf(feed.id to id))
            assertEquals(1, counts[id])
            assertEquals(actual.newMatches, counts[id])
        }
        assertTrue(DiscoveryWatchStore(context).states().isEmpty())
    }

    @Test fun firstCheckIsABaselineThenOnlyNewUnreviewedMatchesCount() {
        val first = DiscoveryWatchPolicy.run(listOf(feed), emptyMap(), emptyList(), hour, 0, { false },
            { fetched(entry("a", "Distro 1.0"), entry("b", "Distro 1.1")) })
        assertEquals("no backlog on the first check", 0, first.newMatches)
        val state = first.states.getValue("f1")
        assertEquals(hour, state.nextDueMillis)
        val digests = requireNotNull(state.known)
        assertTrue("digests only", digests.none { it == "a" || it == "b" } && digests.all { it.length == 16 })

        var requests = 0
        val notDue = DiscoveryWatchPolicy.run(listOf(feed), first.states, emptyList(), hour, hour - 1, { false },
            { requests++; fetched() })
        assertEquals("not due: no request", 0, requests); assertEquals(first.states, notDue.states)

        val reviewedKey = entry("d", "").reviewKey(feed.id)
        val later = DiscoveryWatchPolicy.run(listOf(feed), first.states, listOf("distro -beta"), hour, hour, { it == reviewedKey },
            { fetched(entry("a", "Distro 1.0"), entry("c", "Distro 2.0"), entry("d", "Distro 2.1"), entry("e", "Distro 3 beta"), entry("f", "Other")) })
        assertEquals("only c: d was reviewed, e and f do not match the filter", 1, later.newMatches)
        val again = DiscoveryWatchPolicy.run(listOf(feed), later.states, emptyList(), hour, 2 * hour, { false },
            { fetched(entry("c", "Distro 2.0"), entry("e", "Distro 3 beta")) })
        assertEquals("an item is counted once", 0, again.newMatches)
    }

    @Test fun eachFeedUsesItsOwnAlertFilterAndADisappearedFilterHoldsOnlyThatFeed() {
        val store = DiscoveryWatchStore(context)
        val feeds = listOf(feed, other)
        val filter = DiscoveryWatchPolicy.filterIdentity("distro")
        val chosen = setOf(feed.id, other.id)
        val initial = feeds.associate { it.id to DiscoveryWatchPolicy.FeedState(0, 0, emptyList()) }
        assertTrue(store.write(initial, null))
        assertTrue(store.setSourceAlertFilter(feed.id, chosen, filter) { true })
        assertNull(store.states()[feed.id])
        assertEquals(initial[other.id], store.states()[other.id])
        assertTrue(store.setSourceAlertFilter(other.id, chosen, DiscoveryWatchPolicy.ANY_NEW_ITEM) { true })
        val rules = DiscoveryWatchStore(context).settings().alertFilters
        assertEquals(mapOf(feed.id to filter, other.id to DiscoveryWatchPolicy.ANY_NEW_ITEM), rules)

        val baseline = DiscoveryWatchPolicy.run(feeds, store.states(), listOf("distro", "sports"), hour, 0,
            { false }, { fetched(entry("old", "Old distro")) }, alertFilters = rules)
        assertEquals(0, baseline.newMatches)
        val polled = DiscoveryWatchPolicy.run(feeds, baseline.states, listOf("distro", "sports"), hour, hour,
            { false }, { sub -> if (sub.id == feed.id) fetched(entry("sports", "New sports"), entry("distro", "New distro"))
                else fetched(entry("any", "New book")) }, alertFilters = rules)
        assertEquals("only distro from the first feed, any title from the second", 2, polled.newMatches)

        val removed = DiscoveryWatchPolicy.run(feeds, polled.states, listOf("sports"), hour, 2 * hour,
            { false }, { fetched(entry("missing", "Another sports item")) }, alertFilters = rules)
        assertEquals("losing the first filter does not switch that feed to the other rule", 1, removed.newMatches)
        assertTrue("held alert items still become part of the baseline", feedItemDigest("missing") in
            requireNotNull(removed.states.getValue(feed.id).known))
    }

    @Test fun failuresBackOffKeepHistoryIndexersAreNeverReadAndRemovedFeedsArePruned() {
        val base = DiscoveryWatchPolicy.run(listOf(feed), emptyMap(), emptyList(), hour, 0, { false }, { fetched(entry("a", "x")) })
        val fetchedUrls = mutableListOf<String>()
        val failed = DiscoveryWatchPolicy.run(listOf(feed, indexer), base.states, emptyList(), hour, hour, { false },
            { fetchedUrls += it.url; FeedFetch.Refused("no") })
        assertEquals(listOf(feed.url), fetchedUrls)
        assertEquals(1, failed.states.getValue("f1").failures)
        assertEquals("no", failed.states.getValue("f1").issue)
        val recovered = DiscoveryWatchPolicy.run(listOf(feed), failed.states, emptyList(), hour, 5 * hour, { false }, { fetched() })
        assertNull(recovered.states.getValue("f1").issue)
        assertEquals(hour + 2 * hour, failed.states.getValue("f1").nextDueMillis)
        assertEquals(base.states.getValue("f1").known, failed.states.getValue("f1").known)
        assertEquals(DiscoveryWatchPolicy.MAX_BACKOFF_MS, DiscoveryWatchPolicy.backoff(hour, 9))
        val pruned = DiscoveryWatchPolicy.run(listOf(other), failed.states, emptyList(), hour, 10 * hour, { false }, { fetched() })
        assertEquals(setOf("f2"), pruned.states.keys)
    }

    @Test fun refusalBeforeFirstSuccessDoesNotTurnFeedBacklogIntoNewItems() {
        val store = DiscoveryWatchStore(context)
        val failed = DiscoveryWatchPolicy.run(listOf(feed), emptyMap(), emptyList(), hour, 0, { false },
            { FeedFetch.Refused("Offline") })
        assertTrue(store.write(failed.states, null))
        assertEquals(failed.states, DiscoveryWatchStore(context).states())
        assertNull(store.states().getValue(feed.id).known)

        val firstSuccess = DiscoveryWatchPolicy.run(listOf(feed), store.states(), emptyList(), hour, 2 * hour,
            { false }, { fetched(entry("old", "Already published")) })
        assertEquals(1, firstSuccess.checked)
        assertEquals(0, firstSuccess.newMatches)
        assertTrue(store.write(firstSuccess.states, 2 * hour))
        val next = DiscoveryWatchPolicy.run(listOf(feed), store.states(), emptyList(), hour, 3 * hour,
            { false }, { fetched(entry("old", "Already published"), entry("new", "New release")) })
        assertEquals(1, next.newMatches)
    }

    @Test fun aSuccessfulEmptyBaselineSurvivesFailureAndPersistence() {
        val store = DiscoveryWatchStore(context)
        val empty = DiscoveryWatchPolicy.run(listOf(feed), emptyMap(), emptyList(), hour, 0, { false },
            { fetched() })
        val failed = DiscoveryWatchPolicy.run(listOf(feed), empty.states, emptyList(), hour, hour, { false },
            { FeedFetch.Refused("Offline") })
        assertTrue(store.write(failed.states, 0))
        assertEquals(emptyList<String>(), store.states().getValue(feed.id).known)
        val recovered = DiscoveryWatchPolicy.run(listOf(feed), store.states(), emptyList(), hour, 3 * hour,
            { false }, { fetched(entry("new", "New release")) })
        assertEquals(1, recovered.newMatches)
    }

    @Test fun previousStoredBaselinesRetainOnlyUnambiguousHistory() {
        val digest = feedItemDigest("entry")
        val prefs = context.getSharedPreferences(DiscoveryWatchStore.PREFS, 0)
        assertTrue(prefs.edit().putString(DiscoveryWatchStore.K_STATES, """
            {
                "neverOrEmpty": {"next": 10, "fails": 1, "known": []},
                "empty": {"next": 10, "fails": 0, "known": []},
                "populated": {"next": 10, "fails": 2, "known": ["$digest"]}
            }
        """.trimIndent()).commit())
        val states = DiscoveryWatchStore(context).states()
        assertNull(states.getValue("neverOrEmpty").known)
        assertEquals(emptyList<String>(), states.getValue("empty").known)
        assertEquals(listOf(digest), states.getValue("populated").known)
    }

    @Test fun legacyV1WatchMigratesWithoutReplayThenDetectsAChangedHybridTopic() {
        val hash = "a".repeat(40)
        val legacy = feedItemDigest("btih:$hash")
        val prefs = context.getSharedPreferences(DiscoveryWatchStore.PREFS, 0)
        assertTrue(prefs.edit().putString(DiscoveryWatchStore.K_STATES,
            """{"f1":{"next":0,"fails":0,"hasBaseline":true,"known":["$legacy"]}}""").commit())
        fun poll(now: Long, v2: Char): DiscoveryWatchPolicy.Outcome {
            val store = DiscoveryWatchStore(context)
            val xml = """<rss><channel><item><title>Hybrid fixture</title>
                <link>magnet:?xt=urn:btih:$hash&amp;xt=urn:btmh:1220${v2.toString().repeat(64)}</link>
                </item></channel></rss>"""
            val parsed = FeedParser.parse(xml.toByteArray()) as FeedParse.Parsed
            val outcome = DiscoveryWatchPolicy.run(listOf(feed), store.states(), emptyList(), hour, now,
                { false }, { FeedFetch.Fetched(parsed, now) })
            assertTrue(store.write(outcome.states, now))
            return outcome
        }
        val migrated = poll(0, 'b')
        assertEquals(0, migrated.newMatches)
        assertTrue(DiscoveryWatchStore(context).states().getValue(feed.id).fullTopics)
        assertEquals(0, poll(hour, 'b').newMatches)
        assertEquals(1, poll(2 * hour, 'c').newMatches)
        assertEquals(0, poll(3 * hour, 'c').newMatches)
    }

    @Test fun discoveryOffStopsThePassAtItsNextStep() {
        val fetchedIds = mutableListOf<String>()
        val outcome = DiscoveryWatchPolicy.run(listOf(feed, other), emptyMap(), emptyList(), hour, 0, { false },
            { fetchedIds += it.id; FeedFetch.Stopped })
        assertTrue(outcome.stopped); assertEquals(listOf("f1"), fetchedIds)
    }

    private fun transport(body: () -> String, requests: MutableList<URI>, onRequest: () -> Unit = {}) = TorrentLinkTransport { uri, _, _ ->
        requests += uri; onRequest()
        object : TorrentLinkHop {
            override val status = 200
            override val contentLength = -1L
            override fun header(name: String): String? = null
            override fun body() = ByteArrayInputStream(body().toByteArray())
            override fun close() {}
        }
    }

    private fun rss(vararg titles: String) = "<rss><channel><title>T</title>" + titles.joinToString("") {
        "<item><title>$it</title><guid>$it</guid></item>" } + "</channel></rss>"

    @Test fun realPassesNeedBothSwitchesNotifyOnlyNewItemsAndOffWins() {
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()
        var body = rss("Distro 1.0")
        var onRequest: () -> Unit = {}
        val notified = mutableListOf<Int>()
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ body }, requests) { onRequest() }, { now }) },
            subscriptions = { listOf(feed, indexer) }, savedFilters = { emptyList() }, notifier = { notified += it })

        assertEquals(0, pass(0)); assertTrue("Discovery off: nothing is read", requests.isEmpty())
        DiscoveryRuntime.gate(context).setEnabled(true)
        assertEquals(0, pass(0)); assertTrue("background checks not chosen: nothing is read", requests.isEmpty())
        DiscoveryWatchStore(context).setSettings(DiscoveryWatchStore.Settings(enabled = true, intervalMinutes = 60))

        assertEquals(0, pass(0)); assertEquals(1, requests.size)
        assertTrue("results also wait in Discover", DiscoveryResults.states["f1"] is FeedRefreshState.Updated)
        assertTrue("baseline: no notification", notified.isEmpty())
        fun matches() = DiscoveryResults.rows(listOf(feed), DiscoveryResults.states)
            .flatMap { it.listings }.filter { it.watchMatch }.map { it.entry.title }
        assertTrue(matches().isEmpty())
        assertEquals(0L, DiscoveryWatchStore(context).lastCheckMillis)

        body = rss("Distro 1.0", "Distro 2.0")
        assertEquals(1, pass(hour)); assertEquals(listOf(1), notified)
        assertEquals(listOf("Distro 2.0"), matches())
        assertEquals(DiscoveryWatch.notice(1), "1 new feed item to review in Discover. Nothing was added.")

        DiscoveryResults.clear()
        assertEquals(0, pass(2 * hour))
        assertEquals(listOf("Distro 2.0"), matches())
        assertEquals(listOf(1), notified)
        val persisted = context.getSharedPreferences(DiscoveryWatchStore.PREFS, 0).all.toString()
        assertFalse(persisted.contains("Distro"))
        assertFalse(persisted.contains("magnet:"))
        val keys = DiscoveryResults.rows(listOf(feed), DiscoveryResults.states).flatMap { it.listings }.map { it.reviewKey }
        DiscoveryRuntime.seen(context).markSeen(keys)
        assertEquals(0, pass(3 * hour))
        assertTrue(matches().isEmpty())
        assertTrue(DiscoveryWatchStore(context).states().getValue(feed.id).pending.isEmpty())

        // Turned off while the request is in flight: the pass stops and nothing is notified.
        body = rss("Distro 1.0", "Distro 2.0", "Distro 3.0")
        onRequest = { DiscoveryRuntime.gate(context).setEnabled(false) }
        assertEquals(0, pass(4 * hour)); assertEquals(listOf(1), notified)
        assertEquals("indexers are never read in the background", setOf("feeds.example"), requests.map { it.host }.toSet())
    }

    @Test fun pendingRequiresTheSameOfferAndCurrentRuleEvenAfterFailure() {
        val arrival = entry("same", "Distro").copy(torrentLink = "https://feeds.example/a")
        var matches = emptySet<Int>()
        fun check(previous: DiscoveryWatchPolicy.FeedState, next: FeedEntry, filter: String = "Distro") =
            DiscoveryWatchPolicy.run(listOf(feed), mapOf(feed.id to previous), listOf(filter), hour,
                previous.nextDueMillis, { false }, { fetched(next) }, { _, _, found -> matches = found })
        val fresh = check(DiscoveryWatchPolicy.FeedState(0, 0, emptyList()), arrival)
        assertEquals(1, fresh.newMatches)
        val pending = fresh.states.getValue(feed.id)
        assertEquals(1, pending.pending.size)
        fun restore(items: List<FeedEntry>, filter: String = "Distro", seen: Boolean = false) =
            DiscoveryWatchPolicy.restoreMatches(feed, fetched(*items.toTypedArray()), pending.pending,
                listOf(filter), null) { seen }
        assertEquals(setOf(1), restore(listOf(arrival.copy(title = "Changed"), arrival, arrival)))
        assertTrue(restore(listOf(arrival.copy(torrentLink = "https://feeds.example/b"))).isEmpty())
        assertTrue(restore(listOf(arrival), seen = true).isEmpty())
        assertTrue(restore(listOf(arrival), "unrelated").isEmpty())
        val failed = DiscoveryWatchPolicy.run(listOf(feed), fresh.states, listOf("Distro"), hour,
            pending.nextDueMillis, { false }, { FeedFetch.Refused("offline") })
        assertEquals(0, check(failed.states.getValue(feed.id), arrival).newMatches)
        assertEquals(setOf(0), matches)
        check(pending, arrival.copy(torrentLink = "https://feeds.example/b"))
        assertTrue(matches.isEmpty())
        check(pending, arrival, "unrelated")
        assertTrue(matches.isEmpty())
    }

    @Test fun scheduledSearchUsesOnlyTheReviewedIndexerAndRetainsAnIndependentBaseline() {
        val choice = "Linux desktop"
        val queryId = DiscoveryWatchPolicy.filterIdentity(choice)
        val unrelated = indexer.copy(id = "i2", label = "Unselected", url = "https://other-indexer.example/api", apiKey = "other")
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()
        val notices = mutableListOf<Int>()
        var decryptions = 0
        val key = SecretKeySpec(ByteArray(32) { 4 }, "AES")
        val keys = object : SealingKeys {
            override fun encryptionKey() = key
            override fun decryptionKey() = key.also { decryptions++ }
            override fun erase() = Unit
        }
        val saved = DiscoverySavedFilterStore(context, keys, DiscoverySavedFilterStore.SEARCH_PREFS, "search")
        fun restoreChoice() = assertEquals(DiscoverySavedFilterStore.Saved.Persisted, saved.add(choice))
        restoreChoice()
        var body = rss("Stable first result")
        var removeDuringRequest = false
        var removeDuringLookup = false
        var hostLookups = 0
        val store = DiscoveryWatchStore(context)
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = { DiscoveryFeedFetcher(it, {
                hostLookups++
                if (removeDuringLookup) assertTrue(saved.remove(choice))
                listOf(ip)
            }, transport({ body }, requests) {
                if (removeDuringRequest) assertTrue(saved.remove(choice))
            }, { now }) },
            subscriptions = { listOf(indexer, unrelated) }, notifier = { notices += it },
            savedFilters = { listOf("stable") }, searchStore = saved)

        assertTrue(store.setSearchWatch(indexer.id, queryId) { true })
        assertTrue(store.setSettings(store.settings().copy(enabled = true, selectedSources = emptySet())))
        assertEquals(0, pass(0))
        assertTrue(requests.isEmpty())
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        assertTrue(DiscoveryWatch.sync(context))
        DiscoveryResults.searchQuery.value = "An unrelated manual search"
        DiscoveryResults.searchStates[unrelated.id] = FeedRefreshState.Refreshing
        assertEquals(0, pass(0))
        assertEquals("One open for the snapshot, one at dispatch, and one before publication", 3, decryptions)
        assertEquals("t=search&q=Linux%20desktop&apikey=K", requests.single().rawQuery)
        assertEquals("idx.example", requests.single().host)
        assertEquals(queryId, DiscoveryResults.watchedSearches.getValue(indexer.id).queryId)
        assertTrue(notices.isEmpty())
        assertEquals("An unrelated manual search", DiscoveryResults.searchQuery.value)
        assertEquals(FeedRefreshState.Refreshing, DiscoveryResults.searchStates[unrelated.id])

        body = rss("Stable first result", "Stable new result", "Unmatched release")
        assertEquals(1, pass(hour))
        assertEquals(listOf(1), notices)
        assertEquals(0, pass(2 * hour))
        assertEquals(listOf(1), notices)
        val snapshot = store.states()
        val reloaded = DiscoveryWatchStore(context)
        val result = FeedFetch.Fetched(FeedParser.parse(body.toByteArray()) as FeedParse.Parsed, 2 * hour)
        fun restore(query: String) = reloaded.foregroundMatches(indexer, query, result, { listOf("stable") }) { false }
        assertEquals(setOf(1), restore(choice))
        assertTrue(restore("other words").isEmpty())
        assertEquals(snapshot, store.states())
        val previousRequests = requests.size
        removeDuringLookup = true
        assertEquals(0, pass(3 * hour))
        assertEquals(previousRequests, requests.size)
        removeDuringLookup = false
        restoreChoice()
        removeDuringRequest = true
        body = rss("Stable result after removal")
        assertEquals(0, pass(3 * hour))
        assertEquals(2 * hour, DiscoveryResults.watchedSearches.getValue(indexer.id).update.atMillis)
        val count = requests.size
        val lookups = hostLookups
        assertEquals(0, pass(4 * hour))
        assertEquals(count, requests.size)
        assertEquals(lookups, hostLookups)
        restoreChoice()
        removeDuringRequest = false
        val category = ScheduledIndexerSearch(queryId, 5000)
        for (bad in listOf("0", "100000", "05000", "+5000", "5000&cat=1", "1:1", ""))
            assertFalse(store.setSearchWatch(indexer.id, "$queryId:$bad") { true })
        assertTrue(category.request(indexer.copy(url = indexer.url + "?existing=1"), choice) == null)
        assertTrue(category.request(indexer, "different") == null)
        assertTrue(store.setSearchWatch(indexer.id, category.id) { true })
        assertTrue(store.states().isEmpty())
        assertEquals(category.id, reloaded.settings().searches[indexer.id])
        assertEquals(0, pass(5 * hour))
        assertEquals("t=search&q=Linux%20desktop&apikey=K&limit=50&offset=0&cat=5000", requests.last().rawQuery)
        assertEquals(category.id, DiscoveryResults.watchedSearches.getValue(indexer.id).queryId)
        body = rss("Stable first result", "Stable new result", "Unmatched release")
        assertEquals(2, pass(6 * hour))
        assertTrue(restore(choice).isEmpty())
        assertTrue(reloaded.foregroundMatches(indexer, choice, result, { listOf("stable") }, 2000) { false }.isEmpty())
        assertEquals(setOf(0, 1), reloaded.foregroundMatches(indexer, choice, result, { listOf("stable") }, 5000) { false })
        assertTrue(store.retireSearch(queryId) {
            assertEquals(emptyMap<String, String>(), store.settings().searches)
            saved.remove(choice)
        })
        assertFalse(store.setSearchWatch(indexer.id, queryId) { choice in saved.confirmed() })
        assertEquals(emptyMap<String, String>(), store.settings().searches)
    }

    @Test fun scheduledReadUsesOnlyTheFeedGrantAndHoldsAfterRevocation() {
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop =
                getSigned(uri, addresses, timeoutMs, emptyMap())

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                headers: Map<String, String>): TorrentLinkHop {
                requests += uri.path to headers
                return object : TorrentLinkHop {
                    override val status = 200
                    override val contentLength = -1L
                    override fun header(name: String): String? = null
                    override fun body() = rss("Witness").byteInputStream()
                    override fun close() = Unit
                }
            }
        }
        val privateFeed = feed.copy(requiresSignIn = true, signIn = DownloadSignIn("https://feeds.example",
            DownloadSignIn.Kind.HEADER, "Authorization", "Bearer feed-only"))
        val publicFeed = other.copy(url = "https://feeds.example/public")
        var current = privateFeed
        fun run(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport, { now }) },
            subscriptions = { listOf(current, publicFeed) }, savedFilters = { emptyList() },
            notifier = { error("A source sign-in edit cannot notify an old listing") })

        DiscoveryRuntime.gate(context).setEnabled(true)
        DiscoveryWatchStore(context).setSettings(DiscoveryWatchStore.Settings(enabled = true, intervalMinutes = 60))
        assertEquals(0, run(0))
        assertEquals(listOf("/rss" to mapOf("Authorization" to "Bearer feed-only"), "/public" to emptyMap()), requests)
        requests.clear()
        current = privateFeed.copy(signIn = null)
        assertEquals(0, run(hour))
        assertEquals(listOf("/public" to emptyMap<String, String>()), requests)
    }

    @Test fun onlySelectedFeedsAreCheckedAndReenabledFeedStartsWithANewBaseline() {
        val store = DiscoveryWatchStore(context)
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()
        var body = rss("Before source selection")
        var current = listOf(feed, other)
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ body }, requests) {}, { now }) },
            subscriptions = { current }, savedFilters = { emptyList() }, notifier = { error("Changes must begin with a baseline") })
        DiscoveryRuntime.gate(context).setEnabled(true)
        assertTrue(store.setWatchSchedule(true, 60))
        assertEquals(0, pass(0))
        assertEquals(listOf(feed.host, other.host), requests.map { it.host })
        val (oldTicket) = store.beginWatch()
        assertTrue(store.setSourceWatched(other.id, current.mapTo(mutableSetOf()) { it.id }, false) { true })
        assertTrue(!store.currentWatch(oldTicket))
        assertTrue(other.id !in store.states())
        val newFeed = FeedSubscription("f3", "New feed", "https://new.example/rss", 0)
        current = listOf(feed, other, newFeed)
        requests.clear()
        assertEquals(0, pass(hour))
        assertEquals(listOf(feed.host), requests.map { it.host })
        assertEquals(setOf(feed.id), DiscoveryWatchStore(context).settings().selectedSources)
        assertTrue(store.setSourceWatched(other.id, current.mapTo(mutableSetOf()) { it.id }, true) { true })
        current = listOf(other, newFeed)
        body = rss("Arrived while the feed was unwatched")
        requests.clear()
        assertEquals(0, pass(2 * hour))
        assertEquals(listOf(other.host), requests.map { it.host })
        assertTrue(DiscoveryResults.states[other.id] is FeedRefreshState.Updated)
    }

    @Test fun aFailedNotificationOptInDoesNotAuthorizeTheNextBackgroundAlert() {
        val key = DiscoveryWatchStore.K_NOTIFY
        val durable = context.getSharedPreferences(DiscoveryWatchStore.PREFS, 0)
        val before = DiscoveryWatchStore(context)
        assertTrue(before.setWatchSchedule(true, 60))
        assertTrue(before.setNotifications(false))
        val failing = FailedBooleanCommit(durable, key)
        val device = withWatchPreferences(failing)
        val store = DiscoveryWatchStore(device)
        assertFalse(store.setNotifications(true))
        assertTrue(failing.getBoolean(key, false))
        assertFalse(durable.getBoolean(key, true))
        assertFalse(DiscoveryWatchStore(device).settings().notifyNewItems)
        assertTrue(store.setWatchSchedule(true, 60))
        assertFalse("A later schedule write must not persist the unconfirmed permission", durable.getBoolean(key, true))
        assertFalse(DiscoveryWatchStore(context).settings().notifyNewItems)

        DiscoveryRuntime.gate(device).setEnabled(true)
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()
        val notifications = mutableListOf<Int>()
        var body = rss("Baseline")
        fun pass(now: Long) = DiscoveryWatch.runOnce(device, now = now,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ body }, requests) {}, { now }) },
            subscriptions = { listOf(feed) }, savedFilters = { emptyList() }, notifier = { notifications.add(it) })
        assertEquals(0, pass(0))
        body = rss("Baseline", "Item while held")
        assertEquals(1, pass(hour))
        assertTrue(notifications.isEmpty())
        assertEquals(hour, store.lastCheckMillis)
        assertTrue(store.setNotifications(true))
        assertEquals(0, pass(2 * hour))
        body = rss("Baseline", "Item while held", "Item after confirmed permission")
        assertEquals(1, pass(3 * hour))
        assertEquals(listOf(1), notifications)
        assertEquals(4, requests.size)
    }

    @Test fun aFailedScheduleOptInCannotStartAWatchOrLeakIntoAnotherSavedEdit() {
        val key = DiscoveryWatchStore.K_ENABLED
        val durable = context.getSharedPreferences(DiscoveryWatchStore.PREFS, 0)
        assertTrue(DiscoveryWatchStore(context).setWatchSchedule(false, 60))
        val failing = FailedBooleanCommit(durable, key)
        val device = withWatchPreferences(failing)
        val store = DiscoveryWatchStore(device)
        DiscoveryRuntime.gate(device).setEnabled(true)
        assertFalse(store.setWatchSchedule(true, 60))
        assertTrue(failing.getBoolean(key, false))
        assertFalse(store.settings().enabled)
        assertEquals(0, DiscoveryWatch.runOnce(device, subscriptions = {
            error("An unconfirmed watch may not read even the selected source roster")
        }))
        assertTrue(store.setSourceWatched(feed.id, setOf(feed.id, other.id), true) { true })
        assertFalse(durable.getBoolean(key, true))
        assertTrue(store.setWatchSchedule(true, 60))
        assertTrue(DiscoveryWatchStore(context).settings().enabled)
    }

    private fun withWatchPreferences(failing: SharedPreferences): ContextWrapper = object : ContextWrapper(context) {
        override fun getApplicationContext() = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == DiscoveryWatchStore.PREFS) failing else context.getSharedPreferences(name, mode)
    }

    /** Models a failed enable in the process cache and a refused corrective write. */
    private class FailedBooleanCommit(private val durable: SharedPreferences, private val key: String) :
        SharedPreferences by durable {
        private var proposedInCache: Boolean? = null
        private var refusals = 2

        override fun getBoolean(name: String?, fallback: Boolean): Boolean =
            if (name == key) proposedInCache ?: durable.getBoolean(name, fallback)
            else durable.getBoolean(name, fallback)

        override fun edit(): SharedPreferences.Editor {
            val writer = durable.edit()
            var proposal: Boolean? = null
            return object : SharedPreferences.Editor by writer {
                override fun putBoolean(name: String?, value: Boolean): SharedPreferences.Editor {
                    if (name == key) proposal = value else writer.putBoolean(name, value)
                    return this
                }

                override fun commit(): Boolean {
                    if (proposal != null && refusals > 0) {
                        if (proposal == true) proposedInCache = true
                        refusals--
                        return false
                    }
                    (proposal ?: proposedInCache)?.let { writer.putBoolean(key, it) }
                    return writer.commit().also { if (it) proposedInCache = null }
                }
            }
        }
    }

    @Test fun revocationWithdrawsAlreadyPostedCountAndPreservesOtherNotices() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val gate = DiscoveryRuntime.gate(context)
        val store = DiscoveryWatchStore(context)
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        var body = rss("Baseline")
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ body }, mutableListOf()) {}, { now }) },
            subscriptions = { listOf(feed) }, savedFilters = { emptyList() })
        fun ids() = manager.activeNotifications.map { it.id }.toSet()
        assertTrue(gate.setEnabled(true))
        assertTrue(store.setWatchSchedule(true, 60))
        assertEquals(0, pass(0))
        for (step in 1..4) {
            body = rss("New release $step")
            assertEquals(1, pass(step * hour))
            assertTrue(DiscoveryWatch.NOTIFICATION_ID in ids())
            if (step == 1) manager.notify(991, android.app.Notification.Builder(context, AppNoticeChannel.DISCOVERY.id)
                .setSmallIcon(android.R.drawable.stat_notify_more).setContentTitle("Other notice").build())
            when (step) {
                1 -> assertTrue(store.setNotifications(false))
                2 -> assertTrue(store.setWatchSchedule(false, 60))
                3 -> assertTrue(gate.setEnabled(false))
                4 -> assertTrue(store.setSourceWatched(feed.id, setOf(feed.id), false) { true })
            }
            assertFalse(DiscoveryWatch.NOTIFICATION_ID in ids())
            assertTrue(991 in ids())
            assertTrue(store.setNotifications(true))
            assertTrue(store.setWatchSchedule(true, 60))
            assertTrue(gate.setEnabled(true))
        }
        manager.cancel(991)
    }

    @Test fun notificationOptOutKeepsCurrentResultsAndDoesNotReplayThemAfterReenable() {
        val store = DiscoveryWatchStore(context)
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()
        val notices = mutableListOf<Int>()
        var body = rss("Before opting in")
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ body }, requests) {}, { now }) },
            subscriptions = { listOf(feed) }, savedFilters = { emptyList() }, notifier = { notices += it })
        DiscoveryRuntime.gate(context).setEnabled(true)
        assertTrue(store.setWatchSchedule(true, 60))
        assertEquals(0, pass(0))
        assertTrue(store.setNotifications(false))
        assertTrue(store.setWatchSchedule(true, 60))
        assertTrue(!DiscoveryWatchStore(context).settings().notifyNewItems)
        body = rss("Previously seen", "Review without notification")
        assertEquals(2, pass(hour))
        val updated = DiscoveryResults.states.getValue(feed.id) as FeedRefreshState.Updated
        assertTrue(updated.entries.any { it.title == "Review without notification" })
        assertTrue(notices.isEmpty())
        assertTrue(store.setNotifications(true))
        assertEquals(0, pass(2 * hour))
        assertTrue(notices.isEmpty())
        body = rss("Previously seen", "Review without notification", "Later notification")
        assertEquals(1, pass(3 * hour))
        assertEquals(listOf(1), notices)
        assertEquals(4, requests.size)
    }

    @Test fun notificationsCountMatchingHashesOnceAndProviderIdsSeparately() {
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val duplicateHash = "a".repeat(40)
        val filteredHash = "b".repeat(40)
        val reviewedHash = "c".repeat(40)
        var newItems = false
        val notices = mutableListOf<Int>()
        val transport = TorrentLinkTransport { uri, _, _ ->
            val source = uri.host
            val release = if (source == "feeds.example") "Excluded copy" else "Distro copy"
            val xml = if (newItems) """
                <rss><channel>
                <item><title>Distro mirror</title><link>magnet:?xt=urn:btih:$duplicateHash</link></item>
                <item><title>$release</title><link>magnet:?xt=urn:btih:$filteredHash</link></item>
                <item><title>Distro GUID at $source</title><guid>234</guid></item>
                <item><title>Distro reviewed</title><link>magnet:?xt=urn:btih:$reviewedHash</link></item>
                </channel></rss>
            """.trimIndent() else rss()
            object : TorrentLinkHop {
                override val status = 200
                override val contentLength = -1L
                override fun header(name: String): String? = null
                override fun body() = ByteArrayInputStream(xml.toByteArray())
                override fun close() {}
            }
        }
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport, { now }) },
            subscriptions = { listOf(feed, other) }, savedFilters = { listOf("distro") }, notifier = { notices += it })

        DiscoveryRuntime.gate(context).setEnabled(true)
        DiscoveryWatchStore(context).setSettings(DiscoveryWatchStore.Settings(enabled = true))
        DiscoveryRuntime.seen(context).markSeen(listOf("btih:$reviewedHash"))
        assertEquals(0, pass(0))
        newItems = true
        assertEquals(4, pass(hour))
        assertEquals(listOf(4), notices)
        assertEquals(0, pass(2 * hour))
        assertEquals(listOf(4), notices)
    }

    @Test fun aPassRevokedWhileLoadingSubscriptionsMakesNoRequest() {
        val gate = DiscoveryRuntime.gate(context)
        gate.setEnabled(true)
        DiscoveryWatchStore(context).setSettings(DiscoveryWatchStore.Settings(enabled = true))
        var requests = 0
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))

        assertEquals(0, DiscoveryWatch.runOnce(context,
            subscriptions = {
                gate.setEnabled(false)
                gate.setEnabled(true)
                listOf(feed)
            },
            savedFilters = { emptyList() },
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, TorrentLinkTransport { _, _, _ ->
                requests++
                throw java.io.IOException("Revoked fixture")
            }, { 0L }) }))

        assertEquals(0, requests)
        assertTrue(DiscoveryWatchStore(context).states().isEmpty())
    }

    @Test fun reenablingDiscoveryCannotResumeAnOlderBackgroundPass() {
        val gate = DiscoveryRuntime.gate(context)
        gate.setEnabled(true)
        val store = DiscoveryWatchStore(context)
        store.setSettings(DiscoveryWatchStore.Settings(enabled = true))
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()
        var revokeOnNextRequest = false
        var body = rss("Distro 1.0")
        val notified = mutableListOf<Int>()
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = {
                DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ body }, requests) {
                    if (revokeOnNextRequest) {
                        revokeOnNextRequest = false
                        gate.setEnabled(false)
                        DiscoveryResults.clear()
                        gate.setEnabled(true)
                    }
                }, { now })
            }, subscriptions = { listOf(feed, other) }, savedFilters = { emptyList() }, notifier = { notified += it })

        assertEquals(0, pass(0))
        assertEquals(2, requests.size)
        val baseline = store.states()
        body = rss("Distro 1.0", "Distro 2.0")
        revokeOnNextRequest = true

        assertEquals(0, pass(hour))
        assertEquals("the revoked pass never reaches its second feed", 3, requests.size)
        assertEquals(baseline, store.states())
        assertEquals(0L, store.lastCheckMillis)
        assertTrue(DiscoveryResults.states.isEmpty())
        assertTrue(notified.isEmpty())

        assertEquals(2, pass(hour))
        assertEquals(5, requests.size)
        assertEquals(listOf(2), notified)
    }

    @Test fun watchOnlyOffAndOnCannotReviveOlderPassWhileDiscoveryStaysOn() {
        val gate = DiscoveryRuntime.gate(context)
        gate.setEnabled(true)
        val store = DiscoveryWatchStore(context)
        val watching = DiscoveryWatchStore.Settings(enabled = true)
        store.setSettings(watching)
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()

        assertEquals(0, DiscoveryWatch.runOnce(context, now = 0,
            fetcher = {
                DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ rss("New") }, requests) {
                    store.setSettings(watching.copy(enabled = false))
                    store.setSettings(watching)
                }, { 0L })
            }, subscriptions = { listOf(feed, other) }, savedFilters = { emptyList() }))

        assertTrue(gate.enabled)
        assertEquals(1, requests.size)
        assertTrue(store.states().isEmpty())
        assertTrue(DiscoveryResults.states.isEmpty())
    }

    @Test fun removalDuringAFeedReadDiscardsThePassAndItsNotification() {
        DiscoveryRuntime.gate(context).setEnabled(true)
        val state = DiscoveryWatchStore(context)
        state.setSettings(DiscoveryWatchStore.Settings(enabled = true))
        val key = javax.crypto.spec.SecretKeySpec(ByteArray(32) { 9 }, "AES")
        val sources = FeedSubscriptionStore(context, object : io.github.gamesbyian.chunks.SealingKeys {
            override fun encryptionKey() = key
            override fun decryptionKey() = key
            override fun erase() = Unit
        })
        val first = (sources.add("First", feed.url) as FeedSubscriptionStore.Saved.Persisted).subscription
        val second = (sources.add("Second", other.url) as FeedSubscriptionStore.Saved.Persisted).subscription
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val requests = mutableListOf<URI>()
        val notified = mutableListOf<Int>()
        var removeAfterDispatch = false
        fun pass(now: Long) = DiscoveryWatch.runOnce(context, now = now,
            fetcher = {
                DiscoveryFeedFetcher(it, { listOf(ip) }, transport({
                    if (removeAfterDispatch) rss("Old", "New") else rss("Old")
                }, requests) {
                    if (removeAfterDispatch) sources.remove(first.id)
                }, { now })
            }, savedFilters = { emptyList() }, notifier = { notified += it }, sourceStore = sources)
        assertEquals(0, pass(0))
        val baseline = state.states()
        assertEquals(setOf(first.id, second.id), baseline.keys)
        assertEquals(2, requests.size)
        DiscoveryResults.clear()
        removeAfterDispatch = true
        assertEquals(0, pass(hour))
        assertEquals(3, requests.size)
        assertEquals(baseline, state.states())
        assertTrue(DiscoveryResults.states.isEmpty())
        assertTrue(notified.isEmpty())
    }

    @Test fun backgroundPublicationPreservesANewerOrPendingForegroundRead() {
        DiscoveryRuntime.gate(context).setEnabled(true)
        DiscoveryWatchStore(context).setSettings(DiscoveryWatchStore.Settings(enabled = true))
        val ip = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val newer = FeedRefreshState.Updated("Foreground", emptyList(), 5, false)
        var publish: (() -> Unit)? = null
        DiscoveryWatch.runOnce(context, now = 0,
            fetcher = { DiscoveryFeedFetcher(it, { listOf(ip) }, transport({ rss("Background") }, mutableListOf()), { 0L }) },
            subscriptions = { listOf(feed, other) }, savedFilters = { emptyList() }, publishRows = { publish = it })

        DiscoveryResults.states[feed.id] = newer
        DiscoveryResults.states[other.id] = FeedRefreshState.Refreshing
        requireNotNull(publish).invoke()

        assertEquals(newer, DiscoveryResults.states[feed.id])
        assertEquals(FeedRefreshState.Refreshing, DiscoveryResults.states[other.id])
    }

    @Test fun theJobIsScheduledOnlyWhileBothSwitchesAreOn() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        DiscoveryWatchStore(context).setSettings(DiscoveryWatchStore.Settings(enabled = true, intervalMinutes = 180))
        DiscoveryWatch.sync(context)
        assertNull("Discovery off: no job", scheduler.getPendingJob(DiscoveryWatch.JOB_ID))
        DiscoveryRuntime.gate(context).setEnabled(true)
        DiscoveryWatch.sync(context)
        assertEquals(180 * 60_000L, scheduler.getPendingJob(DiscoveryWatch.JOB_ID)!!.intervalMillis)
        DiscoveryRuntime.gate(context).setEnabled(false)
        DiscoveryWatch.sync(context)
        assertNull(scheduler.getPendingJob(DiscoveryWatch.JOB_ID))
        DiscoveryRuntime.gate(context).setEnabled(true)
        DiscoveryWatchStore(context).setSettings(DiscoveryWatchStore.Settings(enabled = false))
        DiscoveryWatch.sync(context)
        assertNull(scheduler.getPendingJob(DiscoveryWatch.JOB_ID))
    }
}
