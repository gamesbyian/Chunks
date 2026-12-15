package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.reviewSuperSeed
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O215 (NATIVE-ENGINE-CAPABILITIES): per-transfer super-seeding on the real native engine.
 * Refused for anything but a verified complete seed; applied only on fresh readback; the
 * effect is observed independently from a separate leecher engine (it never sees the
 * super-seeder as a complete seed, unlike the ordinary control), payload bytes stay exact,
 * and the flag survives a restart through the saved resume state.
 */
class LocalSuperSeedingEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for engine state")
            Thread.sleep(20)
        }
    }

    private class Payload(val root: File, val torrent: ByteArray, val bytes: ByteArray)

    private fun payload(name: String): Payload {
        val root = File(temp.newFolder("seed-$name"), name).apply { mkdirs() }
        val bytes = ByteArray(2 * 1024 * 1024).also { Random(name.hashCode().toLong()).nextBytes(it) }
        File(root, "video.bin").writeBytes(bytes)
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        return Payload(root, torrent, bytes)
    }

    private fun seed(engine: LocalTorrentEngine, payload: Payload): String {
        val hash = (engine.addStopped(payload.torrent, payload.root.parentFile) as LocalAddResult.AddedStopped)
            .status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
        waitFor { engine.status(hash)?.state == LocalTransferState.SEEDING }
        return hash
    }

    /** Progress at which the last [leech] first saw a complete seed, or null if it never did. */
    private var firstSeedSeenAtPpm: Int? = null

    /**
     * Download [payload] from [seeder]; returns the most connected seeds the leecher reported while under
     * 90% complete. With one leecher a super-seeder reveals each next piece once the leecher has the
     * previous one, so only at the very end has it revealed every piece and legitimately looks complete;
     * before that an ordinary seed is seen as one and a super-seeder never is.
     */
    private fun leech(seeder: LocalTorrentEngine, payload: Payload): Int {
        val leecher = engine()
        val destination = temp.newFolder("leech-${payload.root.name}")
        val hash = (leecher.addStopped(payload.torrent, destination) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        var maxSeeds = -1
        var midDownloadSamples = 0
        firstSeedSeenAtPpm = null
        waitFor(120_000) {
            val status = leecher.status(hash) ?: return@waitFor false
            val seeds = status.swarm?.connectedSeeds ?: -1
            if (seeds > 0 && firstSeedSeenAtPpm == null) firstSeedSeenAtPpm = status.progressPpm
            if (status.progressPpm in 1 until 900_000 && (status.swarm?.connectedPeers ?: 0) > 0) {
                midDownloadSamples++
                maxSeeds = maxOf(maxSeeds, seeds)
            }
            status.progressPpm == 1_000_000
        }
        assertTrue("observed the leecher mid-download", midDownloadSamples > 0)
        assertTrue(leecher.flushCompletedForLibraryRead(hash, timeoutMs = 30_000L))
        assertArrayEquals(payload.bytes, File(destination, "${payload.root.name}/video.bin").readBytes())
        return maxSeeds
    }

    @Test fun pureV2UsesTheReviewedSeedAndRejectsReplacedOwners() {
        val engine = engine(temp.newFolder("state"))
        val port = EngineLocalDetailsPort(engine)
        val dir = temp.newFolder("source")
        val bytes = ByteArray(65536).also { Random(55).nextBytes(it) }
        val file = File(dir, "seed.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
        val row = requireNotNull(engine.exactStatus(id))
        val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val hash = requireNotNull(id.v2)
        assertEquals(null, port.reviewSuperSeed(hash, expected.copy(localRegistration = "stale")))
        assertEquals(null, port.reviewSuperSeed(hash, expected.copy(reportedSaveFolder = "/wrong")))
        val view = requireNotNull(port.reviewSuperSeed(hash, expected))
        assertTrue(view.verifiedSeed)
        val reviewed = requireNotNull(view.reviewed)
        val other = id.copy(v2 = hash.take(40) + if (hash.endsWith("0".repeat(24))) "1".repeat(24) else "0".repeat(24))
        for (wrong in listOf(reviewed.copy(nativeReviewToken = "stale"), reviewed.copy(verifiedV2Identity = other))) {
            assertEquals(LocalSuperSeedingOutcome.UNCONFIRMED, port.setSuperSeeding(wrong, true))
            assertEquals(false, engine.superSeeding(row.infoHash))
        }
        assertEquals(LocalSuperSeedingOutcome.APPLIED, port.setSuperSeeding(reviewed, true))
        assertEquals(true, port.reviewSuperSeed(hash, expected)?.on)
        assertEquals(LocalSuperSeedingOutcome.APPLIED, port.setSuperSeeding(reviewed, false))
        assertEquals(false, port.reviewSuperSeed(hash, expected)?.on)
        assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun refusedForAnIncompleteTransferAndAnUnknownOne() {
        val payload = payload("Incomplete")
        val leecher = engine()
        val hash = (leecher.addStopped(payload.torrent, temp.newFolder("empty")) as LocalAddResult.AddedStopped)
            .status.infoHash
        assertEquals(LocalSuperSeedingOutcome.NOT_VERIFIED_SEED, leecher.setSuperSeeding(hash, true))
        assertEquals(false, leecher.superSeeding(hash))
        assertEquals(LocalSuperSeedingOutcome.NOT_FOUND, leecher.setSuperSeeding("c".repeat(40), true))
        // Turning it off is always allowed and confirmed by readback.
        assertEquals(LocalSuperSeedingOutcome.APPLIED, leecher.setSuperSeeding(hash, false))
    }

    @Test fun aSuperSeederIsNeverSeenAsACompleteSeedButStillDeliversExactBytes() {
        val control = payload("Ordinary")
        val ordinary = engine()
        val ordinaryHash = seed(ordinary, control)
        assertTrue(ordinary.setUploadLimit(ordinaryHash, 512L * 1024))
        assertEquals("the ordinary seeder is seen as a seed", 1, leech(ordinary, control))

        val shared = payload("Super")
        val seeder = engine()
        val hash = seed(seeder, shared)
        assertTrue(seeder.setUploadLimit(hash, 512L * 1024))
        assertEquals(LocalSuperSeedingOutcome.APPLIED, seeder.setSuperSeeding(hash, true))
        assertEquals(true, seeder.superSeeding(hash))
        assertEquals("a super-seeder only ever reveals single pieces\n" +
            "CHUNKS_SAFE_DIAG super_seed first_seed_seen_ppm=$firstSeedSeenAtPpm", 0, leech(seeder, shared))
        assertEquals("the seed's own payload is untouched", shared.bytes.toList(),
            File(shared.root, "video.bin").readBytes().toList())

        assertEquals(LocalSuperSeedingOutcome.APPLIED, seeder.setSuperSeeding(hash, false))
        assertEquals(false, seeder.superSeeding(hash))
        assertEquals(LocalTransferState.SEEDING, seeder.status(hash)?.state)
    }

    @Test fun theFlagIsSavedAndRestoredAcrossARestart() {
        val state = temp.newFolder("state")
        val payload = payload("Restart")
        val first = engine(state)
        val hash = seed(first, payload)
        assertEquals(LocalSuperSeedingOutcome.APPLIED, first.setSuperSeeding(hash, true))
        first.close()
        engines.remove(first)

        val second = engine(state)
        waitFor { second.status(hash) != null }
        assertEquals(true, second.superSeeding(hash))
        assertEquals(LocalSuperSeedingOutcome.APPLIED, second.setSuperSeeding(hash, false))
        second.close()
        engines.remove(second)

        val third = engine(state)
        waitFor { third.status(hash) != null }
        assertEquals(false, third.superSeeding(hash))
    }
}
