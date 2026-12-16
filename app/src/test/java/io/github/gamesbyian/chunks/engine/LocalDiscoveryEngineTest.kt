package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O218 (NATIVE-ENGINE-CAPABILITIES): per-transfer DHT and peer-exchange allowance on the real
 * native engine. Peer exchange is witnessed independently: a newcomer that only knows the seed
 * learns a second peer from it when allowed, and never does when its transfer stops PEX. Private
 * torrents refuse any allowance; readback and restart persistence are exact.
 */
class LocalDiscoveryEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null, block: Boolean = false) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state, blockPeerExchange = block)).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for engine state")
            Thread.sleep(50)
        }
    }

    private class Payload(val root: File, val torrent: ByteArray)

    private fun payload(name: String, private: Boolean = false): Payload {
        val root = File(temp.newFolder("seed-$name"), name).apply { mkdirs() }
        File(root, "video.bin").writeBytes(ByteArray(4 * 1024 * 1024).also { Random(name.hashCode().toLong()).nextBytes(it) })
        val builder = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
        if (private) builder.setPrivate(true)
        return Payload(root, builder.generate().entry().bencode())
    }

    private fun add(engine: LocalTorrentEngine, payload: Payload, folder: File) =
        (engine.addStopped(payload.torrent, folder) as LocalAddResult.AddedStopped).status.infoHash

    private fun connected(engine: LocalTorrentEngine, hash: String) = engine.status(hash)?.swarm?.connectedPeers ?: 0

    /**
     * Seed S; slow leecher B (its own PEX stopped) joins S; newcomer C knows only S. Returns the most peers C held
     * over [windowMs] once connected to S. With PEX, S introduces B to C.
     */
    private fun newcomerPeers(shared: Payload, newcomerPex: Boolean, windowMs: Long): Int {
        val seeder = engine()
        val s = add(seeder, shared, shared.root.parentFile)
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(s).outcome)
        waitFor { seeder.status(s)?.state == LocalTransferState.SEEDING }
        assertTrue(seeder.setUploadLimit(s, 32L * 1024))
        val b = engine()
        val bHash = add(b, shared, temp.newFolder())
        // B never exchanges peers in either arm: otherwise B learns C from the seed and dials C,
        // which per-transfer PEX on C rightly does not prevent. Only C's own setting varies.
        assertEquals(LocalDiscoveryOutcome.APPLIED, b.setDiscovery(bHash, dht = true, pex = false))
        assertEquals(LocalCommandOutcome.VERIFIED, b.resume(bHash).outcome)
        assertTrue(b.connectPeer(bHash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor { connected(seeder, s) >= 1 }

        val c = engine()
        val cHash = add(c, shared, temp.newFolder())
        assertEquals(LocalDiscoveryOutcome.APPLIED, c.setDiscovery(cHash, dht = true, pex = newcomerPex))
        assertEquals(LocalCommandOutcome.VERIFIED, c.resume(cHash).outcome)
        assertTrue(c.connectPeer(cHash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor { connected(c, cHash) >= 1 }
        var most = 0
        val until = System.currentTimeMillis() + windowMs
        while (System.currentTimeMillis() < until) {
            most = maxOf(most, connected(c, cHash))
            if (newcomerPex && most >= 2) break
            Thread.sleep(100)
        }
        return most
    }

    @Test fun peerExchangeIntroducesAPeerOnlyWhenTheTransferAllowsIt() {
        assertTrue("allowed PEX learns the second peer from the seed",
            newcomerPeers(payload("Allowed"), newcomerPex = true, windowMs = 90_000) >= 2)
        assertEquals("stopped PEX keeps the newcomer with only the peer it was given",
            1, newcomerPeers(payload("Stopped"), newcomerPex = false, windowMs = 75_000))
    }

    @Test fun reviewedLocalAnnouncementsFailClosedOnChangedSiblingsAndReplacedRegistration() {
        val instance = engine()
        val shared = payload("Scoped")
        val folder = temp.newFolder()
        val hash = add(instance, shared, folder)
        val first = requireNotNull(instance.discovery(hash))
        assertEquals(LocalDiscoveryOutcome.UNCONFIRMED,
            instance.setDiscovery(hash, false, false, expected = first.copy(place = "/different")))
        assertEquals(LocalDiscoveryOutcome.UNCONFIRMED,
            instance.setDiscovery(hash, false, false, expected = first.copy(identity = null)))
        assertEquals(first, instance.discovery(hash))
        assertEquals(false, first.engineLsd)
        assertEquals(true, first.lsdAllowed)
        assertEquals(LocalDiscoveryOutcome.APPLIED,
            instance.setDiscovery(hash, false, true, expected = first))
        assertEquals(LocalDiscoveryOutcome.UNCONFIRMED,
            instance.setDiscovery(hash, true, true, lsd = false, expected = first))
        val current = requireNotNull(instance.discovery(hash))
        assertEquals(first.copy(dhtAllowed = false), current)
        assertEquals(LocalDiscoveryOutcome.APPLIED,
            instance.setDiscovery(hash, false, true, lsd = false, expected = current))
        assertEquals(current.copy(lsdAllowed = false), instance.discovery(hash))
        assertTrue(instance.removeKeepingData(hash))
        assertEquals(hash, add(instance, shared, folder))
        assertEquals(LocalDiscoveryOutcome.UNCONFIRMED,
            instance.setDiscovery(hash, true, true, lsd = false, expected = first))
        assertEquals(true, instance.discovery(hash)?.lsdAllowed)
        assertTrue(requireNotNull(instance.status(hash)).stopped)
    }

    @Test fun readbackReportsEngineAndPrivateLimitsAndAPrivateTorrentRefusesAllowance() {
        val engine = engine()
        assertEquals(LocalDiscoveryOutcome.NOT_FOUND, engine.setDiscovery("d".repeat(40), dht = false, pex = false))
        val public = add(engine, payload("Public"), temp.newFolder())
        val fresh = engine.discovery(public)!!
        assertEquals(true, fresh.dhtAllowed); assertEquals(true, fresh.pexAllowed)
        assertEquals(false, fresh.privateTorrent)
        assertEquals("DHT is off for this test engine, so not in force", false, fresh.dhtInForce)
        assertEquals(true, fresh.pexInForce)
        assertEquals(LocalDiscoveryOutcome.APPLIED, engine.setDiscovery(public, dht = false, pex = false))
        assertEquals(false, engine.discovery(public)!!.pexInForce)

        val private = add(engine, payload("Private", private = true), temp.newFolder())
        val closed = engine.discovery(private)!!
        assertEquals(true, closed.privateTorrent)
        assertEquals(false, closed.pexInForce)
        assertEquals(LocalDiscoveryOutcome.APPLIED, engine.setDiscovery(private, closed.dhtAllowed,
            closed.pexAllowed, lsd = false, expected = closed))
        val narrowed = requireNotNull(engine.discovery(private))
        assertEquals(closed.copy(lsdAllowed = false), narrowed)
        assertEquals(LocalDiscoveryOutcome.PRIVATE, engine.setDiscovery(private, narrowed.dhtAllowed,
            narrowed.pexAllowed, lsd = true, expected = narrowed))
        assertEquals(LocalDiscoveryOutcome.PRIVATE, engine.setDiscovery(private, dht = false, pex = true))
        assertEquals(LocalDiscoveryOutcome.APPLIED, engine.setDiscovery(private, dht = false, pex = false))
    }

    @Test fun globalExchangeBlockCoversExistingDownloadsNewAddsAndPendingMagnets() {
        val state = temp.newFolder("exchange-state")
        val prior = engine(state)
        val old = add(prior, payload("Existing"), temp.newFolder())
        assertEquals(true, prior.discovery(old)?.pexAllowed)
        assertEquals(LocalDiscoveryOutcome.APPLIED, prior.setDiscovery(old, dht = false, pex = true))
        prior.close()
        engines.remove(prior)
        val limited = engine(state, block = true)
        waitFor { limited.discovery(old) != null }
        val fresh = add(limited, payload("Fresh"), temp.newFolder())
        val pending = "3d".repeat(20)
        assertTrue(limited.addMagnet("magnet:?xt=urn:btih:$pending", temp.newFolder()) is LocalAddResult.FetchingMetadata)
        for (hash in listOf(old, fresh, pending)) {
            val reviewed = requireNotNull(limited.discovery(hash))
            assertTrue(reviewed.engineBlocksPex && !reviewed.pexAllowed && !reviewed.pexInForce)
            assertEquals(LocalDiscoveryOutcome.ENGINE_BLOCK,
                limited.setDiscovery(hash, reviewed.dhtAllowed, true, expected = reviewed))
            assertEquals(reviewed, limited.discovery(hash))
        }
        assertEquals(false, limited.discovery(old)?.dhtAllowed)
        assertEquals(true, limited.discovery(fresh)?.dhtAllowed)
        assertEquals(LocalDiscoveryOutcome.APPLIED, limited.setDiscovery(fresh, dht = false, pex = false))
        limited.close()
        engines.remove(limited)
        val restarted = engine(state, block = true)
        waitFor { restarted.discovery(pending) != null && restarted.discovery(fresh) != null }
        assertEquals(false, restarted.discovery(pending)?.pexAllowed)
        assertEquals(true, restarted.status(pending)?.stopped)
        assertEquals(false, restarted.discovery(fresh)?.pexAllowed)
        assertEquals(false, restarted.discovery(fresh)?.dhtAllowed)
    }

    @Test fun theAllowanceIsSavedAndRestoredAcrossARestart() {
        val state = temp.newFolder("state")
        val shared = payload("Restart")
        val first = engine(state)
        val hash = add(first, shared, temp.newFolder())
        assertEquals(LocalDiscoveryOutcome.APPLIED, first.setDiscovery(hash, dht = false, pex = false, lsd = false, expected = first.discovery(hash)))
        first.close(); engines.remove(first)
        val second = engine(state)
        waitFor { second.discovery(hash) != null }
        assertEquals(false, second.discovery(hash)?.lsdAllowed)
        assertEquals(false to false, second.discovery(hash)!!.let { it.dhtAllowed to it.pexAllowed })
        assertEquals(LocalDiscoveryOutcome.APPLIED, second.setDiscovery(hash, dht = true, pex = true, lsd = true, expected = second.discovery(hash)))
        second.close(); engines.remove(second)
        val third = engine(state)
        waitFor { third.discovery(hash) != null }
        assertEquals(true, third.discovery(hash)?.lsdAllowed)
        assertEquals(true to true, third.discovery(hash)!!.let { it.dhtAllowed to it.pexAllowed })
    }
}
