package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.reviewedTrackerRequest
import io.github.gamesbyian.chunks.verifiedTrackerList
import io.github.gamesbyian.chunks.verifiedWebSeeds
import io.github.gamesbyian.chunks.verifiedDiscovery
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.URLDecoder
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runners.model.MultipleFailureException
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O219 (NATIVE-ENGINE-CAPABILITIES): the redacted per-tracker readback and the person's own
 * announce and scrape requests, observed at a real HTTP tracker on this machine: what is actually
 * sent, that a stopped transfer is never announced, that minimum intervals are kept, that repeated
 * requests are spaced, and that a passkey in the tracker URL never reaches the readback.
 *
 * The tracker listens on this machine's own non-loopback IPv4 address: libtorrent's SSRF mitigation
 * (kept on) refuses loopback trackers on any path but `/announce`, which includes every scrape.
 */
class LocalTrackerRequestsEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()
    private var tracker: HttpServer? = null
    private val announces = AtomicInteger()
    private val scrapes = AtomicInteger()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() {
        val nativeFailure = runCatching { engines.close() }.exceptionOrNull()
        val httpFailure = runCatching { tracker?.stop(0) }.exceptionOrNull()
        MultipleFailureException.assertEmpty(listOfNotNull(nativeFailure, httpFailure))
    }

    private fun engine(state: File? = null) = engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        stateDirectory = state))

    private fun waitFor(timeoutMs: Long = 30_000, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline)
                fail("Timed out waiting for $what; announces=${announces.get()} scrapes=${scrapes.get()}")
            Thread.sleep(50)
        }
    }

    private fun hostAddress(): InetAddress = requireNotNull(NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }) {
        "this witness needs a non-loopback IPv4 address on the test machine"
    }

    /** The raw 20-byte info_hash a request carried (BEP 3 percent-encoding; '+' is literal). */
    private fun infoHash(rawQuery: String): ByteArray = rawQuery.split('&')
        .first { it.startsWith("info_hash=") }.removePrefix("info_hash=").replace("+", "%2B")
        .let { URLDecoder.decode(it, "ISO-8859-1").toByteArray(Charsets.ISO_8859_1) }

    private fun startTracker(passkey: String, loopback: Boolean = false, minInterval: Int = 1, unavailable: Boolean = false): String {
        val address = if (loopback) InetAddress.getLoopbackAddress() else hostAddress()
        val server = HttpServer.create(InetSocketAddress(address, 0), 0).also { tracker = it }
        fun reply(exchange: HttpExchange, body: ByteArray) {
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/announce") { exchange ->
            announces.incrementAndGet()
            if (unavailable) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
                return@createContext
            }
            reply(exchange, "d8:completei2e10:incompletei1e8:intervali1800e12:min intervali${minInterval}e5:peers0:e".toByteArray())
        }
        server.createContext("/scrape") { exchange ->
            scrapes.incrementAndGet()
            val body = ByteArrayOutputStream()
            body.write("d5:filesd20:".toByteArray())
            body.write(infoHash(exchange.requestURI.rawQuery))
            body.write("d8:completei5e10:downloadedi7e10:incompletei3eeee".toByteArray())
            reply(exchange, body.toByteArray())
        }
        server.start()
        return "http://${address.hostAddress}:${server.address.port}/announce?passkey=$passkey"
    }

    private fun added(engine: LocalTorrentEngine, url: String?, seed: Long = 3, private: Boolean = false): String {
        val root = File(temp.newFolder(), "Tracked").apply { mkdirs() }
        File(root, "data.bin").writeBytes(ByteArray(32 * 1024).also { Random(seed).nextBytes(it) })
        val builder = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).setPrivate(private)
        if (url != null) builder.addTracker(url)
        return (engine.addStopped(builder.generate().entry().bencode(), root.parentFile) as LocalAddResult.AddedStopped)
            .status.infoHash
    }

    @Test fun savedTrackerProofAllowsOnlyEmptyTierCompression() {
        val one = "https://host.example/first" to 1
        val two = "https://host.example/second" to 1
        val backup = "https://backup.example/path" to 3
        val reviewed = listOf(one, two, backup)
        assertTrue(sameTrackerGroups(reviewed, listOf(one.copy(second = 0), two.copy(second = 0), backup.copy(second = 1))))
        assertFalse(sameTrackerGroups(reviewed, listOf(one, two, backup.copy(second = 1))))
        assertFalse(sameTrackerGroups(reviewed, listOf(two, one, backup)))
        assertFalse(sameTrackerGroups(reviewed, listOf(one, one, backup)))
        assertFalse(sameTrackerGroups(reviewed, listOf(one, two)))
    }

    @Test fun bootstrapListIsBoundToThisSessionAndDoesNotOptIntoDht() {
        val policy = LocalAnnouncePolicy(bootstrap = "93.184.216.34:6881,93.184.216.35:6881")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", announcePolicy = policy)).use { local ->
            local.start()
            assertFalse(local.isDhtEnabled())
            assertEquals(policy, local.announcePolicy())
            assertFalse(local.setAnnouncePolicy(LocalAnnouncePolicy()))
            val live = policy.copy(dhtReadOnly = true)
            assertTrue(local.setAnnouncePolicy(live))
            assertEquals(live, local.announcePolicy())
            assertFalse(local.isDhtEnabled())
        }
    }

    @Test fun sameHostUdpPromotionCannotSilentlyRewriteAnExplicitOrder() {
        val engine = engine()
        val hash = added(engine, "https://tracker.example.org/announce")
        val udp = "udp://tracker.example.org:6969/announce"
        assertEquals(LocalAnnouncePolicy(), engine.announcePolicy())
        assertEquals(LocalTrackerEditOutcome.UDP_ORDER, engine.addTracker(hash, udp))
        assertEquals("https", requireNotNull(engine.trackerEntries(hash)).single().scheme)
        val chosen = LocalAnnouncePolicy(allTiers = true, allTrackers = true, preferUdp = false)
        assertTrue(engine.setAnnouncePolicy(chosen))
        assertEquals(chosen, engine.announcePolicy())
        assertEquals(LocalTrackerEditOutcome.APPLIED, engine.addTracker(hash, udp))
        fun order() = requireNotNull(engine.trackerEntries(hash)).map { it.scheme to it.tier }
        assertEquals(listOf("https" to 0, "udp" to 1), order())
        assertTrue(engine.setAnnouncePolicy(LocalAnnouncePolicy()))
        assertEquals("Preference changes do not replace current lists", listOf("https" to 0, "udp" to 1), order())
    }

    @Test fun readbackNamesOnlySchemeAndHostNeverThePasskey() {
        val passkey = "SECRETPASSKEY0123456789"
        val engine = engine()
        val hash = added(engine, startTracker(passkey, loopback = true))
        val entry = requireNotNull(engine.trackerEntries(hash)).single()
        assertEquals("http" to "127.0.0.1", entry.scheme to entry.host)
        assertFalse(entry.toString().contains(passkey))
        assertEquals("a stopped transfer's tracker is not reported as responding",
            LocalTrackerState.NOT_CONTACTED, entry.state)
        assertEquals("" to "unreadable address", engine.redactedTracker("ftp://user:$passkey@example.org/x"))
        assertEquals("udp" to "tracker.example.org", engine.redactedTracker("udp://Tracker.Example.org:1337/$passkey"))
    }

    @Test fun v1DiscoveryAndWebSeedReviewsCannotFollowAReplacementAtAnotherPlace() {
        val local = engine(temp.newFolder("state"))
        val hash = added(local, null)
        val port = EngineLocalDetailsPort(local)
        val row = requireNotNull(local.status(hash))
        val shown = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val owner = LocalFolderOwner(shown.key.identity, row.nativeReviewToken, row.savePath)
        val discovery = requireNotNull(port.verifiedDiscovery(owner))
        val roster = requireNotNull(port.verifiedWebSeeds(shown)?.editWitness)
        assertEquals(null, port.verifiedDiscovery(owner.copy(place = "/other")))
        assertEquals(null, port.verifiedWebSeeds(shown.copy(reportedSaveFolder = "/other")))
        assertTrue(local.removeKeepingData(hash))
        assertEquals(hash, added(local, null))
        assertEquals(null, port.verifiedDiscovery(owner))
        assertEquals(null, port.verifiedWebSeeds(shown))
        assertEquals(LocalDiscoveryOutcome.UNCONFIRMED, port.setDiscovery(hash, false, false, false, discovery))
        assertEquals(LocalWebSeedEditOutcome.CHANGED, local.addWebSeed(hash, roster, "https://seed.example/files/"))
        assertTrue(requireNotNull(local.webSeedView(hash)).seeds.isEmpty())
    }

    @Test fun v1DetailsChecksOwnerAndRosterBeforeContactOrBackupEdit() {
        val local = engine(temp.newFolder("state"))
        val hash = added(local, startTracker("reviewed"))
        val port = EngineLocalDetailsPort(local)
        val row = requireNotNull(local.status(hash))
        val shown = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val tokens = requireNotNull(port.verifiedTrackerList(shown)).map { it.token }
        assertEquals(null, port.reviewedTrackerRequest(shown.copy(localRegistration = "other"), tokens, false) { true })
        assertEquals(null, port.reviewedTrackerRequest(shown.copy(reportedSaveFolder = "/other"), tokens, false) { true })
        assertEquals(null, port.reviewedTrackerRequest(shown, listOf("other"), false) { true })
        assertEquals(null, port.reviewedTrackerRequest(shown, tokens, false) { false })
        assertEquals(LocalTrackerRequestOutcome.REQUESTED, port.reviewedTrackerRequest(shown, tokens, false) { true })
        waitFor(what = "reviewed scrape") { local.trackerEntries(hash)?.single()?.seeders == 5 }
        assertEquals(1, scrapes.get())
        assertEquals(0, announces.get())
        fun add(token: String) = port.editReviewedTracker(
            LocalTrackerEditReview(shown.key.identity, token, row.savePath, tokens) { true },
            "https://backup.example/announce", false)
        assertEquals(LocalTrackerEditOutcome.CHANGED, add("expired"))
        assertEquals(LocalTrackerEditOutcome.APPLIED, add(row.nativeReviewToken))
        assertEquals(null, port.reviewedTrackerRequest(shown, tokens, false) { true })
        assertEquals(2, requireNotNull(port.verifiedTrackerList(shown)).size)
    }

    @Test fun aStoppedTransferIsNeverAnnouncedButCanBeScrapedOnceAMinute() {
        val engine = engine()
        val hash = added(engine, startTracker("k1"))
        assertEquals(LocalTrackerRequestOutcome.STOPPED, engine.requestReannounce(hash))
        val now = System.currentTimeMillis()
        assertEquals(LocalTrackerRequestOutcome.REQUESTED, engine.requestScrape(hash, now))
        waitFor(what = "the scrape reply") { engine.trackerEntries(hash)?.single()?.seeders == 5 }
        val entry = requireNotNull(engine.trackerEntries(hash)).single()
        assertEquals(Triple(5, 3, 7), Triple(entry.seeders, entry.leechers, entry.completed))
        assertEquals(LocalTrackerRequestOutcome.TOO_SOON, engine.requestScrape(hash, now + 59_000))
        Thread.sleep(1_500)
        assertEquals("a refused request sends nothing", 1, scrapes.get())
        assertEquals("a scrape never announces this device", 0, announces.get())
    }

    private fun runningAndAnnounced(engine: LocalTorrentEngine, url: String): String {
        val hash = added(engine, url)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
        waitFor(what = "the first announce") { engine.trackerEntries(hash)?.single()?.state == LocalTrackerState.WORKING }
        assertEquals(1, announces.get())
        return hash
    }

    @Test fun aRequestedAnnounceIsSentOnceTheTrackersMinimumIntervalAllowsAndRepeatsAreSpaced() {
        val engine = engine()
        val hash = runningAndAnnounced(engine, startTracker("k2", minInterval = 1))
        Thread.sleep(1_500)
        val now = System.currentTimeMillis()
        assertEquals(LocalTrackerRequestOutcome.REQUESTED, engine.requestReannounce(hash, now))
        waitFor(what = "the requested announce") { announces.get() == 2 }
        assertEquals(LocalTrackerRequestOutcome.TOO_SOON, engine.requestReannounce(hash, now + 59_000))
        Thread.sleep(2_500)
        assertEquals("a refused request sends nothing", 2, announces.get())
        assertEquals(LocalTrackerRequestOutcome.REQUESTED, engine.requestReannounce(hash, now + 60_000))
        waitFor(what = "the later requested announce") { announces.get() == 3 }
        assertEquals(LocalTrackerRequestOutcome.NOT_FOUND, engine.requestReannounce("0".repeat(40)))
    }

    @Test fun aRequestedAnnounceWaitsForTheTrackersMinimumIntervalAndIsReadBackAsRequested() {
        val engine = engine()
        val hash = runningAndAnnounced(engine, startTracker("k3", minInterval = 120))
        val initial = engine.trackerEntries(hash)!!.single()
        assertFalse(initial.announceRequested)
        val timing = requireNotNull(initial.schedule)
        assertTrue(timing.nextSeconds in 1750L..1801L)
        assertTrue(requireNotNull(timing.minimumSeconds) in 70L..121L)
        assertEquals(LocalTrackerRequestOutcome.REQUESTED, engine.requestReannounce(hash))
        waitFor(what = "the request readback") { engine.trackerEntries(hash)?.single()?.announceRequested == true }
        Thread.sleep(3_000)
        assertEquals("the request does not bypass the tracker's minimum interval", 1, announces.get())
        assertTrue(engine.trackerEntries(hash)!!.single().announceRequested)
    }

    @Test fun unavailableTrackerKeepsItsRetryDelayForBothManualActions() {
        val engine = engine()
        val hash = added(engine, startTracker("unpublished-key", unavailable = true))
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
        waitFor(what = "native failure backoff") {
            val entry = engine.trackerEntries(hash)?.single()
            entry?.state == LocalTrackerState.FAILING && (entry.schedule?.nextSeconds ?: 0) > 0
        }
        val initial = requireNotNull(engine.trackerEntries(hash)).single()
        assertFalse(initial.toString().contains("unpublished-key"))
        assertEquals(LocalTrackerRequestOutcome.BACKOFF, engine.requestReannounce(hash))
        assertEquals(LocalTrackerRequestOutcome.BACKOFF, engine.requestScrape(hash))
        Thread.sleep(1500)
        assertEquals(1, announces.get())
        assertEquals(0, scrapes.get())
        assertFalse(requireNotNull(engine.trackerEntries(hash)).single().announceRequested)
    }

    @Test fun aTransferWithoutTrackersSendsNothing() {
        val engine = engine()
        val hash = added(engine, url = null, seed = 4)
        assertTrue(engine.trackerEntries(hash)!!.isEmpty())
        assertEquals(LocalTrackerRequestOutcome.NO_TRACKERS, engine.requestScrape(hash))
        assertEquals(LocalTrackerRequestOutcome.NO_TRACKERS, engine.requestReannounce(hash))
    }

    @Test fun promotingAnAdjacentTierRequiresTheWholeCurrentRosterAndSurvivesRestart() {
        val state = temp.newFolder("tiers")
        val first = engine(state)
        val hash = added(first, "https://first.example/secret/announce")
        assertEquals(LocalTrackerEditOutcome.APPLIED, first.addTracker(hash, "https://second.example/announce"))
        val stale = requireNotNull(first.trackerEntries(hash)!!.first().tierReview)
        assertEquals(LocalTrackerEditOutcome.APPLIED, first.addTracker(hash, "https://last.example/announce"))
        assertEquals(LocalTrackerEditOutcome.CHANGED, first.promoteTrackerTier(hash, stale, 1))
        assertTrue(first.trackerEntries(hash, 2)!!.all { it.tierReview == null })
        val review = requireNotNull(first.trackerEntries(hash))
        assertFalse("secret" in review.toString())
        val witness = requireNotNull(review.first().tierReview)
        assertEquals(LocalTrackerEditOutcome.CHANGED, first.promoteTrackerTier(hash, witness, 0))
        assertEquals(LocalTrackerEditOutcome.APPLIED, first.promoteTrackerTier(hash, witness, 1))
        assertEquals(LocalTrackerEditOutcome.CHANGED, first.promoteTrackerTier(hash, witness, 1))
        val expected = listOf("second.example" to 0, "first.example" to 1, "last.example" to 2)
        assertEquals(expected, first.trackerEntries(hash)!!.map { it.host to it.tier })
        assertTrue(requireNotNull(first.status(hash)).stopped)
        val after = requireNotNull(first.trackerEntries(hash)!!.first().tierReview)
        engines.retire(first)
        val restored = engine(state)
        waitFor(what = "restored promoted tiers") { restored.status(hash) != null }
        assertEquals(expected, restored.trackerEntries(hash)!!.map { it.host to it.tier })
        assertTrue(requireNotNull(restored.status(hash)).stopped)
        assertEquals(LocalTrackerEditOutcome.CHANGED, restored.promoteTrackerTier(hash, after, 1))
        assertEquals(hash, io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(
            requireNotNull(restored.exportTorrentFile(hash))).infoHashV1)
    }

    @Test fun aReviewedAddAndRemoveAreReadBackSavedKeptAfterRestartAndKeepTheIdentity() {
        val state = temp.newFolder("state")
        val first = engine(state)
        val original = "udp://tracker.one.example:6969/announce"
        val hash = added(first, original)
        val backup = "https://tracker.two.example/KEY123/announce"
        assertEquals(LocalTrackerEditOutcome.APPLIED, first.addTracker(hash, "  $backup "))
        val two = requireNotNull(first.trackerEntries(hash))
        assertEquals(listOf("tracker.one.example" to 0, "tracker.two.example" to 1), two.map { it.host to it.tier })
        assertFalse(two.toString().contains("KEY123"))
        assertEquals(LocalTrackerEditOutcome.DUPLICATE, first.addTracker(hash, backup))
        assertEquals(LocalTrackerEditOutcome.INVALID, first.addTracker(hash, "ftp://tracker.example/announce"))
        assertEquals(LocalTrackerEditOutcome.INVALID, first.addTracker(hash, "http:///announce"))
        val exported = requireNotNull(first.exportTorrentFile(hash))
        val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(exported)
        assertEquals("the identity does not change", hash, preview.infoHashV1)
        assertEquals("a shared .torrent carries the current list", 2, preview.trackerCount)
        engines.retire(first)

        val second = engine(state)
        waitFor(what = "restore") { second.status(hash) != null }
        val restored = requireNotNull(second.trackerEntries(hash))
        assertEquals(listOf("tracker.one.example" to 0, "tracker.two.example" to 1), restored.map { it.host to it.tier })
        val stale = two.first().token
        assertEquals("a token from before the restart no longer names an entry",
            LocalTrackerEditOutcome.CHANGED, second.removeTracker(hash, stale))
        assertEquals(LocalTrackerEditOutcome.APPLIED, second.removeTracker(hash, restored.first().token))
        assertEquals(listOf("tracker.two.example" to 1), second.trackerEntries(hash)!!.map { it.host to it.tier })
        assertEquals("the same review cannot remove twice",
            LocalTrackerEditOutcome.CHANGED, second.removeTracker(hash, restored.first().token))
        engines.retire(second)

        val third = engine(state)
        waitFor(what = "restore") { third.status(hash) != null }
        assertEquals(listOf("tracker.two.example"), third.trackerEntries(hash)!!.map { it.host })
    }

    @Test fun anAddedTrackerIsActuallyAnnouncedToWhileRunning() {
        val engine = engine()
        val hash = added(engine, url = null, seed = 6)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
        assertEquals(LocalTrackerEditOutcome.APPLIED, engine.addTracker(hash, startTracker("k4")))
        waitFor(what = "an announce to the added tracker") { announces.get() >= 1 }
        waitFor(what = "the added tracker to read back as responding") {
            engine.trackerEntries(hash)?.single()?.state == LocalTrackerState.WORKING
        }
    }

    @Test fun aPrivateTorrentsTrackerListIsNotChanged() {
        val engine = engine()
        val hash = added(engine, "udp://private.example:6969/announce", seed = 7, private = true)
        val before = requireNotNull(engine.trackerEntries(hash))
        assertEquals(LocalTrackerEditOutcome.PRIVATE, engine.addTracker(hash, "udp://public.example:6969/announce"))
        assertEquals(LocalTrackerEditOutcome.PRIVATE, engine.removeTracker(hash, before.single().token))
        assertEquals(before.map { it.host }, engine.trackerEntries(hash)!!.map { it.host })
        assertEquals(LocalTrackerEditOutcome.NOT_FOUND, engine.addTracker("0".repeat(40), "udp://public.example:6969/announce"))
    }
}
