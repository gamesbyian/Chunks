package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalConnectionPreset
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F05.09 with real libtorrent: Standard is exactly what a fresh session reports, every preset reads back, and the
 * connection limit really caps peers (three seeders, a limit of two, never more than two connected).
 */
class LocalConnectionLimitsEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() = engines.close()

    private fun engine(address: String) = engines.start(LocalEngineConfig(listenInterfaces = "$address:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1))

    private fun wait(timeoutMs: Long, what: () -> String = { "" }, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out ${what()}")
    }

    @Test fun explicitListeningPortBindsExactlyAndNeverFallsBackIfOccupied() {
        val address = java.net.InetAddress.getByName("127.0.0.1")
        val requested = ServerSocket(0, 8, address).use { occupied ->
            val port = occupied.localPort
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:" + port,
                allowListenPortFallback = false)).use { engine ->
                engine.start()
                // Allow the native bind and any fallback to reach the observable socket state.
                repeat(20) {
                    assertEquals("An occupied fixed port cannot silently bind another port", 0, engine.listenPort())
                    Thread.sleep(50)
                }
            }
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1_000) }
            occupied.soTimeout = 1_000
            occupied.accept().close()
            port
        }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:" + requested,
            allowListenPortFallback = false)).use { engine ->
            engine.start()
            wait(5_000) { engine.listenPort() == requested }
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", requested), 1_000) }
        }
    }

    @Test fun presetsReadBackAndTheConnectionLimitCapsPeers() {
        val device = engine("127.0.0.1")
        assertEquals("Standard is libtorrent's own default", LocalConnectionPreset.STANDARD.limits, device.connectionLimits())
        LocalConnectionPreset.entries.forEach { assertEquals(it.limits, device.setConnectionLimits(it.limits)) }

        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(8 * 1024 * 1024).also { Random(31).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val seeders = listOf("127.0.0.2", "127.0.0.3", "127.0.0.4").map { address ->
            engine(address).also { s ->
                s.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 64 * 1024))
                val h = (s.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
                s.resume(h)
                wait(30_000) { s.status(h)?.state == LocalTransferState.SEEDING }
            }
        }
        val peers = seeders.mapIndexed { i, s -> InetSocketAddress("127.0.0.${i + 2}", s.listenPort()) }
        assertEquals(LocalConnectionLimits(2, 4), device.setConnectionLimits(LocalConnectionLimits(2, 4)))
        val hash = (device.addStopped(torrent, temp.newFolder("dl"), peers) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalPayloadRates(0, 0), device.payloadRates())
        device.resume(hash)
        fun connected() = device.connectedPeers(hash)!!.size
        wait(20_000, { "peers=${connected()}" }) { connected() >= 1 }
        wait(20_000) { (device.payloadRates()?.downloadBytesPerSecond ?: 0) > 0 }
        var most = 0
        repeat(40) { peers.forEach { device.connectPeer(hash, it) }; most = maxOf(most, connected()); Thread.sleep(100) }
        assertTrue("at most two peers under a limit of two, saw $most", most in 1..2)

        assertEquals(LocalConnectionPreset.STANDARD.limits, device.setConnectionLimits(LocalConnectionPreset.STANDARD.limits))
        wait(20_000, { "peers=${connected()}" }) { peers.forEach { device.connectPeer(hash, it) }; connected() == 3 }
        println("CHUNKS_LOCAL_CONNECTION_PRESET: standard=200/8 capped_at_2_saw=$most standard_readmits=3")
    }
}
