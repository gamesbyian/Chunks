package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.discovery.*
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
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
        var charging: Boolean? = null
        assertTrue(store.setRule(rule.copy(conditions = LocalTransferConditions(requireCharging = true),
            window = requireNotNull(CompletionHours.parse("20:00-05:00"))), feed.id))
        fun entry(n: Int, extra: String = ""): FeedEntry {
            val hash = n.toString().repeat(40)
            return FeedEntry("item-$n", "ubuntu $n", "magnet:?xt=urn:btih:$hash&dn=fixture$extra",
                null, hash, null, null, null)
        }
        var now = 16 * FeedAutoIntake.INTERVAL_MS
        var items = listOf(entry(1))
        val info = "d6:lengthi1e4:name8:feed.bin12:piece lengthi16384e6:pieces20:01234567890123456789e"
        val bytes = "d4:info${info}e".toByteArray()
        val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
        val fileHash = requireNotNull(preview.infoHashV1)
        fun variant(name: String) = "d4:info${info.replace("feed.bin", name)}e".toByteArray()
        fun folder(name: String) = ("d4:infod5:filesld6:lengthi512e4:pathl8:song.mp3ee" +
            "d6:lengthi512e4:pathl8:next.mp3eee4:name5:${name}12:piece lengthi16384e6:pieces20:01234567890123456789ee").toByteArray()
        val album = folder("songs")
        val collision = folder("taken")
        val albumHash = requireNotNull(TorrentMetainfoReader.reviewLocalFile(album).infoHashV1)
        val takenHash = requireNotNull(TorrentMetainfoReader.reviewLocalFile(collision).infoHashV1)
        val opted = variant("live.bin")
        val gated = variant("held.bin")
        val optedHash = requireNotNull(TorrentMetainfoReader.reviewLocalFile(opted).infoHashV1)
        val gatedHash = requireNotNull(TorrentMetainfoReader.reviewLocalFile(gated).infoHashV1)
        val trackerInfo = info.replace("feed.bin", "deny.bin")
        val trackerBytes = "d8:announce16:https://t.test/a4:info${trackerInfo}e".toByteArray()
        val trackerHash = requireNotNull(TorrentMetainfoReader.reviewLocalFile(trackerBytes).infoHashV1)
        var reads = 0
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val controller = UniversalAddAttemptController { owner }
            var feedReads = 0
            var lease: LocalEngineService.Companion.ActiveLease? = null
            suspend fun tick(active: Boolean = true, minimized: Boolean = false, closed: Boolean = false): Int {
                val target = LocalFeedTarget(app, controller, ChunksMedia.get(app).controller, minimized)
                now += FeedAutoIntake.INTERVAL_MS + 1
                val runner = FeedAutoIntake.Runner(FeedAutoIntake.Store(app), gate, { listOf(feed) }, { listOf("ubuntu") },
                    { _, _, _ -> feedReads++; FeedFetch.Fetched(FeedParse.Parsed("Feed", items, false), now) }, clock = { now },
                    device = { DeviceTransferConditions(null, null, charging, null) },
                    fetchLink = { url, _ ->
                        reads++
                        val source = when {
                            url.endsWith("album.torrent") -> album
                            url.endsWith("collision.torrent") -> collision
                            url.endsWith("tracker.torrent") -> trackerBytes
                            url.endsWith("live.torrent") -> opted
                            url.endsWith("held.torrent") -> gated
                            else -> bytes
                        }
                        TorrentLinkResult.Fetched(source, TorrentMetainfoReader.reviewLocalFile(source), "fixture")
                    })
                return runner.tickLocal({ active && (!minimized || lease?.current() == true) }, target, minimized, closed)
            }
            charging = true
            assertEquals(0, tick()) // 17 UTC, outside the authorized window
            assertEquals(0, feedReads)
            now = 19 * FeedAutoIntake.INTERVAL_MS
            charging = null
            assertEquals(0, tick())
            charging = false
            assertEquals(0, tick())
            charging = true
            assertEquals(0, tick(minimized = true))
            assertEquals(0, feedReads)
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
            withTimeout(20000) {
                while (LocalEngineService.activeLease?.current() != true) delay(100)
            }
            lease = requireNotNull(LocalEngineService.activeLease)
            assertEquals(0, tick(minimized = true))
            assertEquals(2, feedReads)
            assertEquals(LocalDownloadPlaces.PUBLIC_FOLDER_NAME, java.io.File(row.savePath).name)
            val receipt = store.journal().single { it.hash == hash }
            assertFalse(receipt.started)
            assertEquals(FeedAutoIntake.State.PENDING, receipt.state)
            assertEquals(0, tick())
            assertEquals(row.nativeReviewToken, engine.status(hash)?.nativeReviewToken)
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            assertTrue(gate.setAutoStart(true))
            assertTrue(gate.autoStartAllowed)
            fun link(name: String, digest: String = fileHash) = FeedEntry(name, "ubuntu $name", null,
                "https://feeds.example/$name.torrent", digest, null, null, null)
            items = items + link("disabled")
            tick()
            assertEquals(0, reads)
            assertTrue(store.setRule(rule.copy(localFiles = true, localBackground = true), feed.id))
            tick()
            items = items + link("wrong", "a".repeat(40))
            tick()
            assertEquals(1, reads)
            assertNull(engine.status(fileHash))
            items = listOf(link("tracker", trackerHash))
            tick()
            assertNull(engine.status(fileHash))
            assertNull(engine.status(trackerHash))
            assertEquals(2, reads)
            items = items + link("valid")
            assertEquals(0, tick(active = false, minimized = true))
            assertNull(engine.status(fileHash))
            assertTrue(lease?.current() == true)
            val denied = feedReads
            tick(minimized = true, closed = true)
            assertEquals(denied, feedReads)
            tick(minimized = true)
            val added = requireNotNull(engine.status(fileHash))
            assertTrue(added.metadataKnown)
            assertTrue(added.stopped)
            assertFalse(store.journal().single { it.hash == fileHash }.started)
            tick()
            assertEquals(added.nativeReviewToken, engine.status(fileHash)?.nativeReviewToken)
            assertTrue(store.setRule(rule.copy(localFiles = true, localFileStart = true, localBackground = true, localClosed = true), feed.id))
            tick()
            assertTrue(gate.setAutoStart(false))
            items = items + link("held", gatedHash)
            tick(minimized = true, closed = true)
            assertTrue(requireNotNull(engine.status(gatedHash)).stopped)
            assertFalse(store.journal().single { it.hash == gatedHash }.started)
            assertTrue(gate.setAutoStart(true))
            items = items + link("live", optedHash)
            tick()
            val running = requireNotNull(engine.status(optedHash))
            assertTrue(store.journal().single { it.hash == optedHash }.started)
            assertEquals(true, LocalUniversalAddAdapter.observedPayloadStarted(running))
            assertTrue(requireNotNull(engine.status(gatedHash)).stopped)
            engine.pause(optedHash)
            tick()
            assertTrue(requireNotNull(engine.status(optedHash)).stopped)
            assertEquals(running.nativeReviewToken, engine.status(optedHash)?.nativeReviewToken)
            items = items + link("album", albumHash)
            tick()
            assertNull(engine.status(albumHash))
            items = emptyList()
            assertTrue(store.setRule(rule.copy(localFiles = true, localFileStart = true, localFolders = true), feed.id))
            tick()
            val existing = java.io.File(row.savePath, "taken")
            assertTrue(existing.mkdir())
            items = listOf(link("album", albumHash), link("collision", takenHash))
            tick()
            val folderRow = requireNotNull(engine.status(albumHash))
            assertTrue(folderRow.stopped)
            assertEquals(2, engine.readFilePriorities(albumHash, 32)?.size)
            assertFalse(store.journal().single { it.hash == albumHash }.started)
            assertNull(engine.status(takenHash))
            assertTrue(existing.delete())
            tick()
            assertEquals(folderRow.nativeReviewToken, engine.status(albumHash)?.nativeReviewToken)
            assertNull(engine.status(takenHash))
            val before = feedReads
            assertTrue(store.setRule(rule, feed.id))
            assertEquals(0, tick(minimized = true))
            assertEquals(before, feedReads)
            engine.pause(hash)
            withTimeout(20000) {
                while (lease?.current() == true) delay(100)
            }
        } finally {
            owner.cancel()
        }
    }
}
