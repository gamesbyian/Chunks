package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F08.11 against real libtorrent on loopback: a leecher given one seeder's address reports that seeder as a
 * CONNECTED seed, the address as KNOWN, and no tracker-reported totals (there is no tracker), with availability
 * computed from the connected seed. Nothing is inferred from the absence of a scrape.
 */
class LocalSwarmHealthTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun engine(rateLimitLocal: Boolean) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = rateLimitLocal)).also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    @Test fun aLeecherReportsItsConnectedSeedSeparatelyFromTrackerTotals() {
        val root = File(temp.newFolder("seed"), "payload").apply { mkdirs() }
        File(root, "a.bin").writeBytes(ByteArray(2 * 1024 * 1024).also { Random(811).nextBytes(it) })
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val seeder = engine(rateLimitLocal = true)
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 128 * 1024))
        val hash = (seeder.addStopped(torrent, requireNotNull(root.parentFile)) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(hash)
        wait(30_000) { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        val seeded = UnifiedTransferObservations.fromLocal(EnvironmentId("local"), requireNotNull(seeder.status(hash)))
        val initial = requireNotNull(seeded.localPayloadTraffic)
        assertEquals(2L * 1024 * 1024, seeded.completedPayloadBytes)
        assertEquals(0L, initial.downloaded)
        assertEquals(0L, initial.uploaded)

        val leecher = engine(rateLimitLocal = true)
        leecher.addStopped(torrent, temp.newFolder("leech"), listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())))
        leecher.resume(hash)
        wait(30_000) {
            val swarm = leecher.status(hash)?.swarm
            swarm?.connectedSeeds == 1 && (leecher.status(hash)?.doneBytes ?: 0) > 0 &&
                (seeder.status(hash)?.payloadUploadedBytes ?: 0) > 0
        }
        val swarm = requireNotNull(leecher.status(hash)?.swarm)
        assertEquals("Local engine", swarm.source)
        assertEquals(1, swarm.connectedPeers)
        assertEquals(1, swarm.connectedSeeds)
        assertTrue("the supplied address is known", (swarm.knownPeerAddresses ?: 0) >= 1)
        assertNull("no tracker, so no tracker-reported seeds", swarm.trackerReportedSeeds)
        assertNull(swarm.trackerReportedLeechers)
        val availability = swarm.availabilityThousandths
        assertNotNull("availability is computed while downloading", availability)
        availability!!
        assertTrue("one complete connected seed is at least one full copy: $availability", availability >= 1_000)

        val ordinary = leecher.screenInventory(LocalInventoryDetailDemand()).single()
        assertEquals(1, ordinary.swarm?.connectedSeeds)
        assertNull(ordinary.swarm?.availabilityThousandths)
        val unrelated = leecher.screenInventory(LocalInventoryDetailDemand(
            availabilityLocators = setOf("0".repeat(40)))).single()
        assertNull(unrelated.swarm?.availabilityThousandths)
        val focused = leecher.screenInventory(LocalInventoryDetailDemand(
            availabilityLocators = setOf(hash))).single()
        assertEquals(ordinary.nativeReviewToken, focused.nativeReviewToken)
        assertTrue("The focused transfer reads native availability",
            (focused.swarm?.availabilityThousandths ?: 0) >= 1_000)
        val sorted = leecher.screenInventory(LocalInventoryDetailDemand(allAvailability = true)).single()
        assertTrue("Availability ordering reads native availability",
            (sorted.swarm?.availabilityThousandths ?: 0) >= 1_000)
        val sender = requireNotNull(UnifiedTransferObservations.fromLocal(EnvironmentId("local"),
            requireNotNull(seeder.status(hash))).localPayloadTraffic)
        val receiver = requireNotNull(UnifiedTransferObservations.fromLocal(EnvironmentId("local"),
            requireNotNull(leecher.status(hash))).localPayloadTraffic)
        assertEquals(initial.nativeGeneration, sender.nativeGeneration)
        assertEquals(0L, sender.downloaded)
        assertTrue(sender.uploaded >= 16 * 1024)
        assertTrue(receiver.downloaded >= 16 * 1024)
        assertEquals(0L, receiver.uploaded)
        println("CHUNKS_LOCAL_PAYLOAD_COUNTERS: initial verified disk=2097152, received=${receiver.downloaded}, " +
            "sent=${sender.uploaded}, seed downloaded=0")
        println("CHUNKS_SWARM_HEALTH: connected=${swarm.connectedPeers} seeds=${swarm.connectedSeeds} " +
            "known=${swarm.knownPeerAddresses} availability=$availability tracker=none")
    }
}
