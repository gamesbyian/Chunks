package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.discovery.DiscoveryGate
import io.github.gamesbyian.chunks.discovery.DiscoveryWatchPolicy
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake
import io.github.gamesbyian.chunks.discovery.FeedEntry
import io.github.gamesbyian.chunks.discovery.FeedFetch
import io.github.gamesbyian.chunks.discovery.FeedParse
import io.github.gamesbyian.chunks.discovery.FeedSubscription
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One feed of its own, bound to one saved aria2 or BiglyBT client, checked by hand. */
internal class AdditionalFeedRig(val profile: RememberedRemoteProtocolProfiles.Profile, folder: String? = null) {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val feed = FeedSubscription("feed-additional", "Feed", "https://feed.example/rss", 1)
    private val served = mutableMapOf<String, ByteArray>()
    private var now = 10_000_000_000L
    var entries = listOf<FeedEntry>()
    val store = FeedAutoIntake.Store(context)
    private val gate = DiscoveryGate(object : DiscoveryGate.Store {
        override fun read() = DiscoveryGate.Settings(enabled = true, automaticIntake = true, autoStartAfterIntake = true)
        override fun write(settings: DiscoveryGate.Settings) = true
    })

    init {
        check(store.setRule(FeedAutoIntake.Rule(feed.id, FeedAutoIntake.binding(feed), DiscoveryWatchPolicy.filterIdentity("ubuntu"),
            profile.id, start = true, links = true, folder = folder), feed.id))
    }

    fun magnet(hash: String) = entry(hash, "magnet:?xt=urn:btih:$hash&dn=chunks-feed&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce", null)
    fun document(bytes: ByteArray): FeedEntry {
        val hash = TorrentMetainfoReader.preview(bytes).infoHashV1
        val link = "https://feed.example/$hash.torrent"
        served[link] = bytes
        return entry(hash, null, link)
    }
    private fun entry(hash: String, magnet: String?, link: String?) = FeedEntry("item-$hash", "ubuntu $hash", magnet, link, hash,
        null, null, null, conflictingIdentity = false)

    fun check(owner: () -> Boolean = { true }, bigly: () -> BiglyBtRpc = { BiglyBtRpc(profile.credentials) }): Int = runBlocking {
        now += FeedAutoIntake.INTERVAL_MS + 1
        AdditionalClientFeedIntake.tick(context, profile, owner, runner = {
            FeedAutoIntake.Runner(store, gate, { listOf(feed) }, { listOf("ubuntu") },
                { _, _, _ -> FeedFetch.Fetched(FeedParse.Parsed("Feed", entries, false), now) }, clock = { now },
                fetchLink = { link, _ -> served.getValue(link).let { TorrentLinkResult.Fetched(it, TorrentMetainfoReader.reviewLocalFile(it), link) } })
        }, bigly = bigly)
    }

    fun states() = store.journal().associate { it.hash to it.state }
    fun close() { store.setRule(null, feed.id) }

    companion object {
        fun profile(kind: RemoteBackendKind, credentials: RemoteCredentials) = RememberedRemoteProtocolProfiles.Profile(
            RemoteBackendIdentity.of(kind, credentials.endpoint, credentials.username, null).value, kind, "Live", credentials, null, 1)
    }
}

/** O027: feed rules of a saved aria2 client register each new item once and start it when the rule allows it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdditionalClientFeedIntakeTest {
    /** aria2 1.37.0 from CHUNKS_INTEROP_ARIA2_URL/SECRET. */
    @Test fun aLiveAria2GetsAndStartsEachNewMagnetAndTorrentFileOnce() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val secret = System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty()
        val rpc = Aria2Rpc(url, secret)
        suspend fun jobs() = rpc.inspectForCatalog().snapshot.torrents
        val before = jobs().map { it.gid }.toSet()
        val folder = "/tmp/chunks-feed-" + System.nanoTime().toString(36)
        val rig = AdditionalFeedRig(AdditionalFeedRig.profile(RemoteBackendKind.ARIA2, RemoteCredentials(url, "", secret)), folder)
        val random = java.security.SecureRandom()
        val magnets = List(2) { ByteArray(20).also(random::nextBytes).joinToString("") { b -> "%02x".format(b) } }
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("chunks-feed-" + System.nanoTime().toString(36),
            listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), 20_000) { ByteArray(20_000).inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        try {
            rig.entries = listOf(rig.magnet(magnets[0]))
            assertEquals("the first check only records the feed", 0, rig.check())
            rig.entries += listOf(rig.magnet(magnets[1]), rig.document(built.torrent))
            assertEquals(0, rig.check(owner = { false }))
            assertEquals(2, rig.check())
            assertEquals(mapOf(magnets[1] to FeedAutoIntake.State.ADDED, built.infoHashV1 to FeedAutoIntake.State.ADDED), rig.states())
            assertEquals(0, rig.check())
            val added = jobs().filter { it.gid !in before }
            assertEquals(setOf(magnets[1], built.infoHashV1), added.map { it.infoHash }.toSet())
            assertTrue(added.all { it.reportedDirectory == folder })
            assertEquals(mapOf(magnets[1] to Aria2Rpc.State.ACTIVE, built.infoHashV1 to Aria2Rpc.State.ACTIVE), added.associate { it.infoHash to it.state })
            // A lost confirmation is settled by one later read of the client, never by another Add.
            val record = rig.store.journal().single { it.hash == built.infoHashV1 }
            assertTrue(rig.store.settle(record.key, FeedAutoIntake.State.SUBMITTING, record.atMillis))
            assertEquals(0, rig.check())
            assertEquals(FeedAutoIntake.State.OBSERVED, rig.states()[built.infoHashV1])
            assertEquals(added.size, jobs().count { it.gid !in before })
            println("CHUNKS_ARIA2_FEED_INTAKE: magnet=started file=started repeated=false observed=true")
        } finally {
            rig.close()
            jobs().filter { it.gid !in before }.forEach { row ->
                val body = """{"jsonrpc":"2.0","id":"t","method":"aria2.forceRemove","params":["token:$secret","${row.gid}"]}"""
                (java.net.URL(url).openConnection() as java.net.HttpURLConnection).run {
                    requestMethod = "POST"; doOutput = true
                    outputStream.use { it.write(body.toByteArray()) }
                    responseCode
                }
            }
        }
    }

    /**
     * O130: Start in Add goes on from a magnet's metadata to its files on a real aria2, under the same hash.
     * CHUNKS_INTEROP_ARIA2_MAGNET names a magnet that has a seed, CHUNKS_INTEROP_ARIA2_DIR an empty folder.
     */
    @Test fun aMagnetStartedInAddDownloadsItsFilesOnALiveAria2() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        val magnet = System.getenv("CHUNKS_INTEROP_ARIA2_MAGNET").orEmpty()
        assumeTrue("Only with an explicitly configured real client", url.isNotBlank() && magnet.isNotBlank())
        val rpc = Aria2Rpc(url, System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty())
        val operations = io.github.gamesbyian.chunks.rpc.ClientOperations(rpc.AddClient("a".repeat(64)) { true })
        val outcome = operations.add(io.github.gamesbyian.chunks.rpc.ClientAddRequest(
            io.github.gamesbyian.chunks.rpc.ClientAddSource.Magnet(magnet), System.getenv("CHUNKS_INTEROP_ARIA2_DIR"), startNow = true))
        assertTrue("$outcome", outcome is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified)
        val row = kotlinx.coroutines.withTimeout(30_000) {
            var found: Aria2Rpc.Torrent?
            do {
                kotlinx.coroutines.delay(300)
                found = runCatching { rpc.inspectForCatalog().snapshot.torrents }.getOrNull()?.singleOrNull {
                    it.infoHash == outcome.hash && !it.metadataPending && (it.totalBytes ?: 0) > 0 && it.completedBytes == it.totalBytes }
            } while (found == null)
            found
        }
        // Its finished record is still listed. Neither job loses its everyday controls because of it.
        suspend fun act(work: suspend () -> io.github.gamesbyian.chunks.rpc.ClientOperationOutcome) = kotlinx.coroutines.withContext(
            io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence { true } + io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary {}) { work() }
        val other = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("chunks-other-" + System.nanoTime().toString(36),
            listOf(TorrentMetainfoBuilder.Entry(listOf("b.bin"), 20_000) { ByteArray(20_000).inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val beside = io.github.gamesbyian.chunks.rpc.ClientOperations(rpc.AddClient("a".repeat(64)) { true }).add(
            io.github.gamesbyian.chunks.rpc.ClientAddRequest(io.github.gamesbyian.chunks.rpc.ClientAddSource.TorrentFile(other.torrent),
                System.getenv("CHUNKS_INTEROP_ARIA2_DIR"), startNow = true))
        assertTrue("$beside", beside is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified)
        for (hash in listOf(outcome.hash, beside.hash)) {
            val stopped = act { rpc.inspectForLifecycle().operations(hash).setStarted(hash, false) }
            assertTrue("$stopped", stopped is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified)
        }
        for (hash in listOf(outcome.hash, beside.hash)) {
            val removed = act { rpc.inspectForLifecycle().operations(hash).remove(hash, deleteData = false) }
            assertTrue("$removed", removed is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified)
        }
        (java.net.URL(url).openConnection() as java.net.HttpURLConnection).run {
            requestMethod = "POST"; doOutput = true
            outputStream.use { it.write(("""{"jsonrpc":"2.0","id":"t","method":"aria2.removeDownloadResult","params":["token:""" +
                System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty() + "\",\"" + row.magnetGid + "\"]}").toByteArray()) }
            assertEquals(200, responseCode)
        }
        // A magnet that never found metadata can be taken off the list too.
        val lost = "magnet:?xt=urn:btih:" + ByteArray(20).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val pending = io.github.gamesbyian.chunks.rpc.ClientOperations(rpc.AddClient("a".repeat(64)) { true }).add(
            io.github.gamesbyian.chunks.rpc.ClientAddRequest(io.github.gamesbyian.chunks.rpc.ClientAddSource.Magnet(lost),
                System.getenv("CHUNKS_INTEROP_ARIA2_DIR"), startNow = false))
        val gone = act { rpc.inspectForLifecycle().operations(pending.hash).remove(pending.hash, deleteData = false) }
        assertTrue("$gone", gone is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified)
        println("CHUNKS_ARIA2_MAGNET_START: started=true payload=${row.completedBytes} sameHash=true controls=kept removed=true")
    }
}
