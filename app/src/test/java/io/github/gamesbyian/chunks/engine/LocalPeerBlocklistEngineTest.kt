package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalPeerBlocklists
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F04.12 with real libtorrent: a chosen P2P blocklist covering 127.0.0.2 disconnects that seeder and keeps it out,
 * the seeder on 127.0.0.3 keeps delivering, an exact-address block of 127.0.0.3 adds to the list rather than
 * replacing it, and removing the list readmits 127.0.0.2 while the exact block stays.
 */
class LocalPeerBlocklistEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1))
        .also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, what: () -> String = { "" }, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out ${what()}")
    }

    @Test fun aChosenListBlocksItsRangesAndComposesWithExactBlocks() {
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "payload.bin").writeBytes(ByteArray(8 * 1024 * 1024).also { Random(7).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val a = engine("127.0.0.2"); val b = engine("127.0.0.3")
        listOf(a, b).forEach { s ->
            s.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 128 * 1024))
            val h = (s.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
            s.resume(h)
            wait(30_000) { s.status(h)?.state == LocalTransferState.SEEDING }
        }
        val device = engine("127.0.0.1")
        val peers = listOf(InetSocketAddress("127.0.0.2", a.listenPort()), InetSocketAddress("127.0.0.3", b.listenPort()))
        val hash = (device.addStopped(torrent, temp.newFolder("dl"), peers) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        fun connected() = device.connectedPeers(hash)!!.map { it.address }.toSet()
        wait(30_000, { "peers=${connected()}" }) { connected() == setOf("127.0.0.2", "127.0.0.3") }

        val review = LocalPeerBlocklists.review("fixture.p2p",
            "Fixture range:127.0.0.2-127.0.0.2\n".byteInputStream(), 1L) as LocalPeerBlocklists.Review.Ready
        assertTrue("loopback is reported as private space", review.provenance.coversPrivate)
        assertTrue(device.setPeerBlocklist(review.list))
        wait(20_000, { "peers=${connected()}" }) { "127.0.0.2" !in connected() }
        val before = device.status(hash)!!.doneBytes
        device.connectPeer(hash, peers[0])
        Thread.sleep(3_000)
        assertFalse("the listed address stays out: ${connected()}", "127.0.0.2" in connected())
        assertTrue("the other seeder is unaffected: ${connected()}", "127.0.0.3" in connected())
        wait(20_000) { device.status(hash)!!.doneBytes > before }

        assertTrue("an exact block is added to the list", device.setBlockedPeerAddresses(setOf("127.0.0.3")))
        assertTrue(device.peerBlocklist() === review.list)
        wait(20_000, { "peers=${connected()}" }) { connected().isEmpty() }

        assertTrue("removing the list keeps the exact block", device.setPeerBlocklist(null))
        assertEquals(setOf("127.0.0.3"), device.blockedPeerAddresses())
        device.connectPeer(hash, peers[0]); device.connectPeer(hash, peers[1])
        wait(20_000, { "peers=${connected()}" }) { "127.0.0.2" in connected() }
        Thread.sleep(2_000)
        assertFalse("127.0.0.3 is still blocked exactly: ${connected()}", "127.0.0.3" in connected())
        println("CHUNKS_LOCAL_BLOCKLIST: listed=127.0.0.2 kept=127.0.0.3 composed_with_exact=true removed_readmits=true " +
            "verified_delta=${device.status(hash)!!.doneBytes - before}")
    }

    @Test fun startupAppliesTogetherAndAnExactBlockWinsOverAStoredOverride() {
        val list = (LocalPeerBlocklists.review("startup.txt", "192.0.2.1-192.0.2.9\n".byteInputStream(), 1L)
            as LocalPeerBlocklists.Review.Ready).list
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { device ->
            device.startWithPeerFilter(InitialLocalPeerFilter(
                blocked = setOf("192.0.2.2"),
                allowed = setOf("192.0.2.2", "192.0.2.3"),
                blocklist = list
            ))
            assertEquals(true, device.peerFilterBlocks("192.0.2.2"))
            assertEquals(false, device.peerFilterBlocks("192.0.2.3"))
            assertEquals(true, device.peerFilterBlocks("192.0.2.4"))
            assertEquals(false, device.peerFilterBlocks("192.0.2.10"))
        }
    }

    /**
     * F13.09: a list covering both seeders keeps them out; allowing 127.0.0.2 readmits only that seeder and its
     * bytes arrive, the live filter reads back what the overrides say, an exact block still wins over an
     * override, and removing the override puts the list back for that address.
     */
    @Test fun anAllowOverrideLiftsTheListForOneAddressButNeverAnExactBlock() {
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "payload.bin").writeBytes(ByteArray(8 * 1024 * 1024).also { Random(8).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val a = engine("127.0.0.2"); val b = engine("127.0.0.3")
        listOf(a, b).forEach { s ->
            s.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 128 * 1024))
            val h = (s.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
            s.resume(h)
            wait(30_000) { s.status(h)?.state == LocalTransferState.SEEDING }
        }
        val device = engine("127.0.0.1")
        val peers = listOf(InetSocketAddress("127.0.0.2", a.listenPort()), InetSocketAddress("127.0.0.3", b.listenPort()))
        val list = (LocalPeerBlocklists.review("both.txt", "127.0.0.2-127.0.0.3\n".byteInputStream(), 1L)
            as LocalPeerBlocklists.Review.Ready).list
        assertTrue(device.setPeerBlocklist(list))
        assertEquals(true, device.peerFilterBlocks("127.0.0.2"))
        val hash = (device.addStopped(torrent, temp.newFolder("dl"), peers) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        fun connected() = device.connectedPeers(hash)!!.map { it.address }.toSet()
        Thread.sleep(3_000)
        assertEquals("the list keeps both seeders out", emptySet<String>(), connected())
        assertEquals(0L, device.status(hash)!!.doneBytes)

        assertTrue("the override reads back", device.setAllowedPeerAddresses(setOf("127.0.0.2")))
        assertEquals(false, device.peerFilterBlocks("127.0.0.2"))
        assertEquals("the rest of the range stays listed", true, device.peerFilterBlocks("127.0.0.3"))
        assertTrue(device.peerBlocklist() === list)
        device.connectPeer(hash, peers[0]); device.connectPeer(hash, peers[1])
        wait(20_000, { "peers=${connected()}" }) { "127.0.0.2" in connected() }
        wait(20_000) { device.status(hash)!!.doneBytes > 0 }
        assertFalse("127.0.0.3 is still refused: ${connected()}", "127.0.0.3" in connected())
        val delivered = device.status(hash)!!.doneBytes

        assertTrue("an exact block wins over the override", device.setBlockedPeerAddresses(setOf("127.0.0.2")))
        assertEquals(true, device.peerFilterBlocks("127.0.0.2"))
        wait(20_000, { "peers=${connected()}" }) { connected().isEmpty() }
        assertTrue(device.setBlockedPeerAddresses(emptySet()))
        assertEquals("released from the exact block, the override applies again", false, device.peerFilterBlocks("127.0.0.2"))

        assertTrue("removing the override puts the list back", device.setAllowedPeerAddresses(emptySet()))
        assertEquals(true, device.peerFilterBlocks("127.0.0.2"))
        println("CHUNKS_LOCAL_PEER_OVERRIDE: listed=127.0.0.2-127.0.0.3 allowed=127.0.0.2 kept_out=127.0.0.3 " +
            "exact_wins=true removed_relists=true verified_delta=$delivered")
    }
}
