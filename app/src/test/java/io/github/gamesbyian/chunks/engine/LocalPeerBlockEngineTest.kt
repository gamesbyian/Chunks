package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalPeerBlockJournal
import io.github.gamesbyian.chunks.LocalPeerBlockStore
import io.github.gamesbyian.chunks.LocalPeerBlocks
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F04.11 against real libtorrent: two seeders on distinct loopback addresses serve one
 * downloader. Blocking one exact address disconnects only that peer and keeps it out, the
 * other keeps delivering verified bytes, and unblocking lets the first connect again.
 */
class LocalPeerBlockEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1))
        .also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    @Test fun blockingOneExactAddressDisconnectsOnlyThatPeerAndUnblockingReadmitsIt() {
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "payload.bin").writeBytes(ByteArray(8 * 1024 * 1024).also { Random(5).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val a = engine("127.0.0.2"); val b = engine("127.0.0.3")
        listOf(a, b).forEach { s ->
            s.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 128 * 1024))
            val h = (s.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
            s.resume(h)
            wait(30_000) { s.status(h)?.state == LocalTransferState.SEEDING }
        }
        val device = engine("127.0.0.1")
        val hash = (device.addStopped(torrent, temp.newFolder("dl"), listOf(
            InetSocketAddress("127.0.0.2", a.listenPort()), InetSocketAddress("127.0.0.3", b.listenPort())))
            as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        try { wait(30_000) { device.connectedPeers(hash)!!.map { it.address }.toSet() == setOf("127.0.0.2", "127.0.0.3") } }
        catch (e: AssertionError) { throw AssertionError("peers=" + device.connectedPeers(hash) + " raw=" +
            device.status(hash)) }

        val row = requireNotNull(device.status(hash))
        val owner = LocalFolderOwner(io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null),
            row.nativeReviewToken, row.savePath)
        val store = object : LocalPeerBlockJournal {
            var saved = emptyMap<String, Long>()
            override fun read() = saved
            override fun write(blocks: Map<String, Long>): Boolean { saved = blocks; return true }
        }
        fun block(review: LocalFolderOwner, address: String, current: Boolean = true) =
            LocalPeerBlocks.blockReviewed(device, review, store, address, 0, 1000) { current }
        assertTrue(block(owner.copy(token = "retired"), "127.0.0.2") is LocalPeerBlocks.Result.Refused)
        assertTrue(block(owner.copy(place = "/other"), "127.0.0.2") is LocalPeerBlocks.Result.Refused)
        assertTrue(block(owner, "127.0.0.4") is LocalPeerBlocks.Result.Refused)
        assertTrue(block(owner, "127.0.0.2", false) is LocalPeerBlocks.Result.Refused)
        assertTrue(store.saved.isEmpty())
        assertTrue(device.blockedPeerAddresses().isEmpty())
        assertEquals(LocalPeerBlocks.Result.Applied, block(owner, "127.0.0.2"))
        assertEquals(setOf("127.0.0.2"), store.saved.keys)
        assertEquals(setOf("127.0.0.2"), device.blockedPeerAddresses())
        wait(20_000) { device.connectedPeers(hash)!!.none { it.address == "127.0.0.2" } }
        val before = device.status(hash)!!.doneBytes
        // Ask libtorrent to try the blocked seeder again: the filter keeps it out.
        device.connectPeer(hash, InetSocketAddress("127.0.0.2", a.listenPort()))
        Thread.sleep(3_000)
        val peers = device.connectedPeers(hash)!!.map { it.address }
        assertFalse("the blocked address stays out: $peers", "127.0.0.2" in peers)
        assertTrue("the other seeder is unaffected: $peers", "127.0.0.3" in peers)
        wait(30_000) { device.status(hash)!!.doneBytes > before }

        assertTrue(device.setBlockedPeerAddresses(emptySet()))
        device.connectPeer(hash, InetSocketAddress("127.0.0.2", a.listenPort()))
        wait(30_000) { device.connectedPeers(hash)!!.any { it.address == "127.0.0.2" } }
        println("CHUNKS_LOCAL_PEER_BLOCK: blocked=127.0.0.2 kept=127.0.0.3 verified_delta=${device.status(hash)!!.doneBytes - before}")
    }

    @Test fun onlyExactLiteralAddressesAreAccepted() {
        listOf("", "example.com", "10.0.0.0/8", "0.0.0.0", "::", "255.255.255.255", "224.0.0.1", "1.2.3", "300.1.1.1",
            "10.0.0.*").forEach { assertNull(it, LocalPeerAddress.canonical(it)) }
        assertEquals("203.0.113.7", LocalPeerAddress.canonical(" 203.0.113.7 "))
        assertEquals("2001:db8:0:0:0:0:0:1", LocalPeerAddress.canonical("2001:DB8::1"))
        assertEquals("203.0.113.7" to 6881, LocalPeerAddress.split("203.0.113.7:6881"))
        assertEquals("2001:db8:0:0:0:0:0:1" to 51413, LocalPeerAddress.split("[2001:db8::1]:51413"))
        assertEquals("203.0.113.7" to 6881, LocalPeerAddress.split("tcp://203.0.113.7:6881"))
        assertEquals("2001:db8:0:0:0:0:0:1" to 51413, LocalPeerAddress.split("tcp://[2001:db8::1]:51413"))
        val device = engine("127.0.0.1")
        assertFalse("a range is refused whole", device.setBlockedPeerAddresses(setOf("127.0.0.2", "10.0.0.0/8")))
        assertTrue(device.blockedPeerAddresses().isEmpty())
    }

    @Test fun savedBlocksExpireAndAreDroppedFromTheEngine() {
        val store = object : LocalPeerBlockJournal {
            var saved: Map<String, Long> = emptyMap()
            override fun read() = saved
            override fun write(blocks: Map<String, Long>): Boolean { saved = blocks; return true }
        }
        val device = engine("127.0.0.1")
        val now = 1_000_000L
        assertEquals(LocalPeerBlocks.Result.Applied, LocalPeerBlocks.block(device, store, "198.51.100.4", now + 1_000, now))
        assertEquals(LocalPeerBlocks.Result.Applied, LocalPeerBlocks.block(device, store, "198.51.100.5", LocalPeerBlockStore.FOREVER, now))
        assertEquals(setOf("198.51.100.4", "198.51.100.5"), device.blockedPeerAddresses())
        LocalPeerBlocks.refresh(device, store, now + 2_000)
        assertEquals(setOf("198.51.100.5"), device.blockedPeerAddresses())
        assertEquals(setOf("198.51.100.5"), store.read().keys)
        assertTrue(LocalPeerBlocks.block(device, store, "198.51.0.0/16", 0, now) is LocalPeerBlocks.Result.Refused)
        assertEquals(LocalPeerBlocks.Result.SavedNotConfirmed, LocalPeerBlocks.block(null, store, "198.51.100.6", 0, now))
        assertEquals(LocalPeerBlocks.Result.Applied, LocalPeerBlocks.unblock(device, store, "198.51.100.5", now))
        assertEquals(setOf("198.51.100.6"), device.blockedPeerAddresses())
    }

    @Test fun expiryAndNewBlockShareOneSavedAndNativeOrder() {
        val expired = "198.51.100.4"
        val added = "198.51.100.5"
        val readExpiry = CountDownLatch(1)
        val releaseExpiry = CountDownLatch(1)
        val readNewBlock = CountDownLatch(1)
        val reads = AtomicInteger()
        val store = object : LocalPeerBlockJournal {
            @Volatile var saved = mapOf(expired to 10L)
            override fun read(): Map<String, Long> {
                val observed = saved
                if (reads.incrementAndGet() == 1) {
                    readExpiry.countDown()
                    check(releaseExpiry.await(5, TimeUnit.SECONDS))
                } else readNewBlock.countDown()
                return observed
            }
            override fun write(blocks: Map<String, Long>): Boolean {
                saved = blocks
                return true
            }
        }
        val device = engine("127.0.0.1")
        assertTrue(device.setBlockedPeerAddresses(setOf(expired)))
        val workers = Executors.newFixedThreadPool(2)
        try {
            val prune = workers.submit { LocalPeerBlocks.refresh(device, store, 20L) }
            assertTrue(readExpiry.await(5, TimeUnit.SECONDS))
            val submitted = CountDownLatch(1)
            val block = workers.submit<LocalPeerBlocks.Result> {
                submitted.countDown()
                LocalPeerBlocks.block(device, store, added, LocalPeerBlockStore.FOREVER, 20L)
            }
            assertTrue(submitted.await(5, TimeUnit.SECONDS))
            assertFalse("A new block must read after the in-progress expiry settles",
                readNewBlock.await(500, TimeUnit.MILLISECONDS))
            releaseExpiry.countDown()
            prune.get(5, TimeUnit.SECONDS)
            assertEquals(LocalPeerBlocks.Result.Applied, block.get(5, TimeUnit.SECONDS))
            assertEquals(setOf(added), store.saved.keys)
            assertEquals(false, device.peerFilterBlocks(expired))
            assertEquals(true, device.peerFilterBlocks(added))
        } finally {
            releaseExpiry.countDown()
            workers.shutdownNow()
        }
    }
}
