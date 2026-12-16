package io.github.gamesbyian.chunks.engine

import java.io.File
import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.reviewedTrackerRequest
import io.github.gamesbyian.chunks.verifiedTrackerList
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Use the actual verified resume database required for pure v2 registration. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalV2TrackerTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }


    @Test fun stoppedTierReviewBindsBothFamiliesAndCannotFollowAReopenedRegistration() {
        for (pure in listOf(true, false)) {
            val state = temp.newFolder("tiers-$pure")
            val first = engine(state)
            val file = temp.newFile("source-$pure.bin").apply { writeBytes(ByteArray(65536) { 42 }) }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.addTracker("https://first.example/secret/announce", 0)
                .addTracker("https://second.example/announce", 1).generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            assertEquals(pure, id.v1 == null)
            val added = first.addStoppedChecked(torrent, temp.newFolder("tier-down-$pure"), id)
                as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, first.recheckRegistration(added.status).outcome)
            val key = id.legacyLocator()
            assertNull(first.trackerEntries(key, 1)?.single()?.tierReview)
            val shown = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(first.exactStatus(id)))
            val port = EngineLocalDetailsPort(first)
            assertNull(port.verifiedTrackerList(shown.copy(localRegistration = "expired")))
            assertNull(port.verifiedTrackerList(shown.copy(reportedSaveFolder = "/other")))
            val witness = requireNotNull(port.verifiedTrackerList(shown)?.first()?.tierReview)
            assertEquals(LocalTrackerEditOutcome.APPLIED, first.promoteTrackerTier(key, witness, 1))
            assertEquals(LocalTrackerEditOutcome.CHANGED, first.promoteTrackerTier(key, witness, 1))
            val entries = requireNotNull(port.verifiedTrackerList(shown))
            val after = requireNotNull(entries.first().tierReview)
            fun review(registration: String = requireNotNull(shown.localRegistration),
                       place: String = requireNotNull(shown.reportedSaveFolder), current: () -> Boolean = { true }) =
                LocalTrackerEditReview(id, registration, place, entries.map { it.token }, current)
            val backup = "https://backup.example/announce"
            val original = review()
            assertEquals(LocalTrackerEditOutcome.CHANGED, port.editReviewedTracker(review("old"), backup, false))
            assertEquals(LocalTrackerEditOutcome.CHANGED, port.editReviewedTracker(review(place = "/other"), backup, false))
            var calls = 0
            assertEquals(LocalTrackerEditOutcome.CHANGED, port.editReviewedTracker(review { ++calls == 1 }, backup, false))
            assertEquals(LocalTrackerEditOutcome.APPLIED, port.editReviewedTracker(original, backup, false))
            assertEquals(LocalTrackerEditOutcome.CHANGED, port.editReviewedTracker(original, entries.first().token, true))
            val live = requireNotNull(port.verifiedTrackerList(shown))
            val refreshed = LocalTrackerEditReview(id, original.registration, original.place, live.map { it.token }) { true }
            assertEquals(LocalTrackerEditOutcome.APPLIED, port.editReviewedTracker(refreshed, entries.last().token, true))
            val saved = listOf("second.example" to 0, "backup.example" to 1)
            assertEquals(saved, first.trackerEntries(key)?.map { it.host to it.tier })
            first.close()
            engines.remove(first)
            val second = engine(state)
            assertEquals(true, second.exactStatus(id)?.stopped)
            assertEquals(LocalTrackerEditOutcome.CHANGED, second.promoteTrackerTier(key, after, 1))
            assertEquals(saved, second.trackerEntries(key)?.map { it.host to it.tier })
        }
    }

    @Test fun explicitRequestsRequireSameRegistrationAndTrackerListAndUseTheV2WireHash() = requests(true)

    @Test fun explicitHybridRequestsRequireBothTopicsAndUseOnlyRegisteredWireHashes() = requests(false)

    private fun requests(pure: Boolean) {
        // The native SSRF policy disallows /scrape on loopback. Use this host's own interface.
        val address = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.first { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        val tracker = ServerSocket(0, 8, address)
        val announces = AtomicInteger()
        val scrapes = AtomicInteger()
        val wrong = AtomicInteger()
        val replies = AtomicInteger()
        val engine = engine(temp.newFolder("requests"))
        val file = temp.newFile("topic.bin").apply { writeBytes(ByteArray(65536).also { Random(56).nextBytes(it) }) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).apply { if (pure) flags(TorrentBuilder.V2_ONLY) }
            .addTracker("http://${address.hostAddress}:${tracker.localPort}/announce?passkey=secret", 0)
            .generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        assertEquals(pure, id.v1 == null)
        val topics = setOfNotNull(id.v1, id.v2?.take(40))
        val failure = AtomicReference<Throwable>()
        val worker = thread(isDaemon = true) {
            try {
                while (!tracker.isClosed) tracker.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val path = input.readLine()?.substringAfter("GET ")?.substringBefore(' ') ?: return@use
                    check(path.startsWith("/")) { "Expected HTTP GET" }
                    val raw = path.substringAfter('?').split('&').first { it.startsWith("info_hash=") }
                        .substringAfter('=').replace("+", "%2B")
                    val hash = URLDecoder.decode(raw, "ISO-8859-1").toByteArray(Charsets.ISO_8859_1)
                    if (hash.toHexString() !in topics) wrong.incrementAndGet()
                    val body = if (path.substringBefore('?') == "/scrape") {
                        scrapes.incrementAndGet()
                        "d5:filesd20:".toByteArray() + hash + "d8:completei5e10:downloadedi7e10:incompletei3eeee".toByteArray()
                    } else {
                        announces.incrementAndGet()
                        "d8:completei2e10:incompletei1e8:intervali1800e12:min intervali1e5:peers0:e".toByteArray()
                    }
                    val header = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n"
                    socket.getOutputStream().apply { write(header.toByteArray()); write(body); flush() }
                    replies.incrementAndGet()
                }
            } catch (error: Throwable) {
                if (!tracker.isClosed) failure.set(error)
            }
        }
        fun await(stage: String, checkReply: () -> Boolean) {
            val until = System.nanoTime() + 30_000_000_000L
            while (!checkReply()) {
                failure.get()?.let { throw it }
                check(System.nanoTime() < until) { "$stage missing. Scrapes $scrapes announces $announces replies $replies mismatches $wrong. Native ${engine.trackerEntries(id.legacyLocator())?.single()?.state}" }
                Thread.sleep(50)
            }
        }
        try {
            val row = (engine.addStoppedChecked(torrent, temp.newFolder("target"), id) as LocalAddResult.AddedStopped).status
            val tokens = requireNotNull(engine.trackerEntries(row.infoHash)).map { it.token }
            assertNull(engine.requestReviewedTrackers(row.copy(nativeReviewToken = "old"), tokens, false) { true })
            assertNull(engine.requestReviewedTrackers(row.copy(savePath = "/other"), tokens, false) { true })
            assertNull(engine.requestReviewedTrackers(row, listOf("replaced"), false) { true })
            var checks = 0
            assertNull(engine.requestReviewedTrackers(row, tokens, false) { ++checks == 1 })
            assertEquals(LocalTrackerRequestOutcome.STOPPED, engine.requestReviewedTrackers(row, tokens, true) { true })
            val port = EngineLocalDetailsPort(engine)
            val shown = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
            assertNull(port.reviewedTrackerRequest(shown.copy(localRegistration = "expired"), tokens, false) { true })
            assertNull(port.reviewedTrackerRequest(shown.copy(reportedSaveFolder = "/other"), tokens, false) { true })
            assertEquals(LocalTrackerRequestOutcome.REQUESTED, port.reviewedTrackerRequest(shown, tokens, false) { true })
            await("stopped scrape readback") { engine.trackerEntries(row.infoHash)?.single()?.seeders == 5 }
            assertEquals(LocalTrackerRequestOutcome.TOO_SOON, engine.requestReviewedTrackers(row, tokens, false) { true })
            assertTrue(scrapes.get() in 1..topics.size)
            assertEquals(0, announces.get())
            assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(row).outcome)
            await("first announce readback") { announces.get() in 1..topics.size && engine.trackerEntries(row.infoHash)?.single()?.seeders == 2 }
            Thread.sleep(1500) // Allow the tracker’s one-second minimum interval.
            val before = announces.get()
            val running = requireNotNull(engine.exactStatus(id))
            assertEquals(LocalTrackerRequestOutcome.REQUESTED, engine.requestReviewedTrackers(running, tokens, true) { true })
            await("requested announce") { announces.get() > before }
            assertEquals(LocalTrackerRequestOutcome.TOO_SOON, engine.requestReviewedTrackers(running, tokens, true) { true })
            assertEquals(0, wrong.get())
        } finally { tracker.close(); worker.join(5000) }
    }

    @Test fun unusedV1SlotCannotHideFailedV2Announce() {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
        val engine = engine(temp.newFolder("state"))
        val file = temp.newFile("payload.bin").apply { writeBytes(ByteArray(65536).also { Random(55).nextBytes(it) }) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .addTracker("http://127.0.0.1:$port/announce", 0).generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        val row = (engine.addStoppedChecked(torrent, temp.newFolder("destination"), id) as LocalAddResult.AddedStopped).status
        assertEquals(LocalTrackerSummary(1, 0, 0, 0), engine.exactStatus(id)?.trackers)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(row).outcome)
        val end = System.nanoTime() + 30_000_000_000L
        while (engine.exactStatus(id)?.trackers?.failing != 1) {
            check(System.nanoTime() < end) { "No failed announce recorded" }
            Thread.sleep(100)
        }
        assertEquals(LocalTrackerState.FAILING, engine.trackerEntries(row.infoHash)?.single()?.state)
        assertEquals(LocalTrackerSummary(1, 0, 0, 1), engine.exactStatus(id)?.trackers)
    }
}
