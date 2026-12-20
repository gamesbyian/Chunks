package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.discovery.*
import io.github.gamesbyian.chunks.media.ChunksMedia
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class InstalledLocalIntakeTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun onlyNewAuthorizedTrackerlessMagnetsReachTheLocalEngineOnce() = runBlocking(Dispatchers.IO) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val store = FeedAutoIntake.Store(app)
        val feed = FeedSubscription("feed-1", "Releases", "https://feeds.example/rss", 1000L)
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true, automaticIntake = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val rule = FeedAutoIntake.Rule(feed.id, FeedAutoIntake.binding(feed),
            DiscoveryWatchPolicy.filterIdentity("ubuntu"), "local", start = true, localDownloads = true)
        assertTrue(store.setRule(rule, feed.id))
        fun entry(n: Int, extra: String = ""): FeedEntry {
            val hash = n.toString().repeat(40)
            return FeedEntry("item-$n", "ubuntu $n", "magnet:?xt=urn:btih:$hash&dn=fixture$extra",
                null, hash, null, null, null)
        }
        var now = System.currentTimeMillis()
        var items = listOf(entry(1))
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val target = LocalFeedTarget(app, UniversalAddAttemptController { owner }, ChunksMedia.get(app).controller)
            suspend fun tick(active: Boolean = true): Int {
                now += FeedAutoIntake.INTERVAL_MS + 1
                val runner = FeedAutoIntake.Runner(FeedAutoIntake.Store(app), gate, { listOf(feed) }, { listOf("ubuntu") },
                    { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", items, false), now) }, clock = { now })
                return runner.tickLocal({ active }, target)
            }
            assertEquals(0, tick())
            items = items + listOf(entry(2, "&tr=https%3A%2F%2Ftracker.example"), entry(3))
            assertEquals(0, tick(false))
            assertTrue(store.journal().isEmpty())
            tick()
            val engine = requireNotNull(LocalEngineHolder.current())
            val hash = "3".repeat(40)
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            val row = requireNotNull(engine.status(hash))
            assertFalse(row.metadataKnown)
            assertEquals(LocalDownloadPlaces.PUBLIC_FOLDER_NAME, java.io.File(row.savePath).name)
            val receipt = store.journal().single { it.hash == hash }
            assertFalse(receipt.started)
            assertEquals(FeedAutoIntake.State.PENDING, receipt.state)
            assertEquals(0, tick())
            assertEquals(row.nativeReviewToken, engine.status(hash)?.nativeReviewToken)
            assertEquals(listOf(hash), engine.completeIdentityInventory())
        } finally {
            owner.cancel()
        }
    }
}
