package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.discovery.DiscoveryGate
import io.github.gamesbyian.chunks.discovery.DiscoveryWatchPolicy
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake
import io.github.gamesbyian.chunks.discovery.FeedEntry
import io.github.gamesbyian.chunks.discovery.FeedFetch
import io.github.gamesbyian.chunks.discovery.FeedParse
import io.github.gamesbyian.chunks.discovery.FeedSubscription
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O027: feed rules add to a saved rTorrent, one admitted write at a time, never twice, and only under their own consents. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RTorrentFeedIntakeTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private class Host(override val currentServer: RTorrentRemote) : RemotePolicyHost {
        var refreshes = 0
        override val currentAliasScope = ""
        override val isLoading = false
        override var isStale = false
        override val currentTransfers: List<RemoteTransfer> = emptyList()
        override val connectInFlight = false
        override val mutationGate = RemoteMutationReadbackGate()
        override fun mayRun() = true
        override fun requestReadback() {}
        /** As a finished refresh leaves it. */
        override fun refresh() {
            refreshes++
            isStale = false
            mutationGate.reset()
        }
    }

    @Test fun aWriteIsAdmittedOnlyWhileNothingElseWritesAndIsAlwaysFollowedByAFreshRead() = runBlocking {
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:9/RPC2", "", ""))
        val host = Host(remote)
        val lane = RTorrentFeedIntake.exclusive(host, remote, Dispatchers.Unconfined) { true }
        assertTrue(host.mutationGate.tryStart())
        assertNull("the person's own action comes first", lane.run { error("must not run") })
        assertEquals(0, host.refreshes)
        host.mutationGate.reset()
        assertEquals("sent", lane.run { assertFalse(host.mutationGate.canStart); "sent" })
        assertEquals(1, host.refreshes)
        assertTrue(runCatching { lane.run<String> { throw java.io.IOException("lost") } }.isFailure)
        assertEquals(2, host.refreshes)
        host.isStale = true
        assertNull(lane.run { error("must not run") })
        host.isStale = false
        assertNull(RTorrentFeedIntake.exclusive(host, remote, Dispatchers.Unconfined) { false }.run { error("must not run") })
        assertTrue(host.mutationGate.canStart)
    }

    @Test fun anOlderBackgroundConsentDoesNotCoverFeeds() {
        val store = RemoteBackgroundMonitor.Store(context)
        assertTrue(store.reset())
        assertTrue(store.set("seedbox", "binding"))
        assertTrue(store.setAutomation("seedbox", true))
        assertTrue(store.entriesOrNull()!!.single().feeds)
        val prefs = context.getSharedPreferences("chunks_remote_background_monitor_v1", 0)
        val older = org.json.JSONArray(prefs.getString("entries", null)).apply { getJSONObject(0).remove("feeds") }
        prefs.edit().putString("entries", older.toString()).commit()
        val entry = store.entriesOrNull()!!.single()
        assertTrue(entry.automation)
        assertFalse(entry.feeds)
        assertTrue(store.reset())
    }

    /** rTorrent from CHUNKS_INTEROP_RTORRENT_URL/USER/PASS. */
    @Test fun aLiveRTorrentGetsEachNewFeedItemOnceWithItsLabel() = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()
        assumeTrue(env("URL").isNotEmpty())
        val credentials = RemoteCredentials(env("URL"), env("USER"), env("PASS"))
        val remote = RTorrentRemote(credentials).also { it.version() }
        val id = requireNotNull(RTorrentStallClient.idOf(remote))
        val profile = RememberedRemoteProtocolProfiles.Profile(id, RemoteBackendKind.RTORRENT, "Live", credentials, null, 1)
        val adapter = RTorrentClientAdapter(remote)
        val random = java.security.SecureRandom()
        val hashes = List(3) { ByteArray(20).also(random::nextBytes).joinToString("") { b -> "%02x".format(b) } }
        fun entry(n: Int) = FeedEntry("item-$n", "ubuntu $n", "magnet:?xt=urn:btih:${hashes[n]}&dn=chunks-feed-$n" +
            "&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce", null, hashes[n],
            null, null, null, conflictingIdentity = false)
        val feed = FeedSubscription("feed-live", "Feed", "https://feed.example/rss", 1)
        var now = 10_000_000_000L
        var entries = listOf(entry(0))
        val store = FeedAutoIntake.Store(context)
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true, automaticIntake = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val folder = remote.defaultDirectory().orEmpty().trimEnd('/') + "/chunks-feed"
        val rule = FeedAutoIntake.Rule(feed.id, FeedAutoIntake.binding(feed), DiscoveryWatchPolicy.filterIdentity("ubuntu"), id,
            start = false, label = "chunks feed/ä", folder = folder)
        assertTrue(store.setRule(rule, feed.id))
        val host = Host(remote)
        fun pass(owner: () -> Boolean = { true }, clients: List<RememberedRemoteProtocolProfiles.Profile> = listOf(profile)) = runBlocking {
            now += FeedAutoIntake.INTERVAL_MS + 1
            RTorrentFeedIntake.foreground(context, remote, owner, RTorrentFeedIntake.exclusive(host, remote, Dispatchers.Unconfined, owner),
                runner = { FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf("ubuntu") },
                    { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now }) }) { clients }
        }
        try {
            pass(clients = emptyList())
            assertNull("a client that is no longer saved is not touched", store.rules().getValue(feed.id).baseline)
            pass()
            entries = entries + entry(1)
            pass(owner = { false })
            assertNull(adapter.torrent(hashes[1]))
            pass()
            val added = store.journal().single()
            assertEquals(FeedAutoIntake.State.ADDED, added.state)
            assertEquals(true, added.labelled)
            assertNotNull(adapter.torrent(hashes[1]))
            assertEquals(folder, adapter.torrent(hashes[1])!!.downloadDirectory)
            assertEquals(listOf("chunks feed/ä"), adapter.labels(hashes[1])!!.single().values)
            assertNull("the item that was there first is not added", adapter.torrent(hashes[0]))
            pass()
            assertEquals(1, store.journal().size)
            // The background check signs in by itself and keeps the same record.
            entries = entries + entry(2)
            now += FeedAutoIntake.INTERVAL_MS + 1
            val signedIn = RTorrentFeedIntake.background(profile)
            FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf("ubuntu") },
                { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now })
                .tick(id, { true }) { signedIn }
            assertEquals(setOf(hashes[1], hashes[2]), store.journal().map { it.hash }.toSet())
            assertNotNull(adapter.torrent(hashes[2]))
            println("CHUNKS_RTORRENT_FEED_INTAKE: foreground=added background=added label=read_back folder=read_back repeated=false")
        } finally {
            store.setRule(null, feed.id)
            for (hash in hashes) runCatching { adapter.remove(hash, deleteData = false) }
        }
    }
}
