package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.observeCompletion
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalCompletionNoticeEngineTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "$address:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1,
        peerTuning = LocalPeerTuning(minimumKiB = 4, maximumKiB = 16, bufferFactor = 1)
    )).also { it.start() }

    @Test fun verifiedPeerBytesTriggerOneNoticeForTheCurrentNativeSelection() {
        val bytes = Random(42).nextBytes(512 * 1024)
        val source = temp.newFile("notice.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val output = temp.newFolder("download")
        engine("127.0.0.2").use { seed ->
            engine("127.0.0.1").use { device ->
                val seedHash = (seed.addStopped(torrent, source.parentFile!!) as LocalAddResult.AddedStopped).status.infoHash
                seed.resume(seedHash)
                await("verified seeder") { seed.status(seedHash)?.state == LocalTransferState.SEEDING }
                val added = (device.addStopped(torrent, output) as LocalAddResult.AddedStopped).status
                assertEquals(seedHash, added.infoHash)
                assertEquals(LocalCommandOutcome.VERIFIED, device.resume(seedHash).outcome)
                await("running download before peer connect") {
                    device.status(seedHash)?.let { LocalCompletionWatches.canWatch(it) } == true
                }
                val initial = device.observeCompletion(seedHash, added.nativeReviewToken)
                assertNotNull(initial)
                requireNotNull(initial)
                assertFalse(initial.verifiedFilesComplete)
                val watches = LocalCompletionWatches()
                assertTrue(watches.watch(initial.status, initial.selectedFiles))
                val calls = ArrayList<Int>()
                fun poll() = watches.observe(device.list(), { device.observeCompletion(it.hash, it.generation) }) {
                    calls += it
                    true
                }
                poll()
                assertTrue(calls.isEmpty())
                device.connectPeer(seedHash, InetSocketAddress("127.0.0.2", seed.listenPort()))
                await("piece-verified completion") { poll(); calls.isNotEmpty() }
                poll()
                assertEquals(listOf(1), calls)
                assertArrayEquals(bytes, File(output, source.name).readBytes())
                println("CHUNKS_LOCAL_COMPLETION_NOTICE: notices=1 verified_bytes=${bytes.size}")
            }
        }
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        error("Timed out waiting for $label")
    }
}
