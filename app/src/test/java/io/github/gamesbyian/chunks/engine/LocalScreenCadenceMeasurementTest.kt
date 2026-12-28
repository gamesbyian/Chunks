package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalScreenObservationPump
import io.github.gamesbyian.chunks.LocalScreenPollOutcome
import io.github.gamesbyian.chunks.LocalScreenReadPace
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.libtorrent4j.TorrentBuilder

/** A real throttled loopback download read the way the device's screen reads it, in real time. */
class LocalScreenCadenceMeasurementTest {
    @Test fun aLocalDownloadReachesTheScreenAboutOnceASecond() {
        DesktopLibtorrent.ensureLoaded()
        val root = Files.createTempDirectory("chunks-cadence-").toFile()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)
        val seeder = LocalTorrentEngine(config)
        val local = LocalTorrentEngine(config.copy(stateDirectory = File(root, "state")))
        val worker = Executors.newSingleThreadExecutor()
        try {
            val source = File(root, "source").apply { mkdirs() }
            File(source, "fixture.bin").writeBytes(ByteArray(2 * 1024 * 1024) { (it * 37 % 251).toByte() })
            val torrent = TorrentBuilder().path(File(source, "fixture.bin")).pieceSize(16 * 1024)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            seeder.start(); local.start()
            seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 160 * 1024))
            val seed = (seeder.addStopped(torrent, source) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
            await { seeder.status(seed)?.state == LocalTransferState.SEEDING }
            val hash = (local.addStoppedChecked(torrent, File(root, "destination").apply { mkdirs() })
                as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, local.resume(hash).outcome)
            assertTrue(local.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
            await { (local.status(hash)?.doneBytes ?: 0L) > 0L }

            val pump = LocalScreenObservationPump<Pair<Long, Int>>(worker)
            val pace = LocalScreenReadPace()
            val shown = mutableListOf<Triple<Long, Long, Int>>()
            fun now() = System.nanoTime() / 1_000_000
            runBlocking {
                val end = now() + 8_000
                while (now() < end) {
                    (pump.takeCompleted() as? LocalScreenPollOutcome.Fresh)?.value?.let { (readAt, ppm) -> shown += Triple(now(), readAt, ppm) }
                    if (pace.begin()) pump.tryObserve { val status = local.list().single(); now() to status.progressPpm }
                    pace.rest(pump::hasCompleted)
                }
            }
            val gaps = shown.zipWithNext { a, b -> b.first - a.first }.sorted()
            val ages = shown.map { it.first - it.second }.sorted()
            println("CHUNKS_LOCAL_PROGRESS: updates=${shown.size} different_values=${shown.map { it.third }.distinct().size} " +
                "gap_ms_median=${gaps[gaps.size / 2]} gap_ms_max=${gaps.last()} read_to_screen_ms_median=${ages[ages.size / 2]} read_to_screen_ms_max=${ages.last()}")
            assertTrue("$gaps", shown.size >= 6 && gaps[gaps.size / 2] in 900..1_300)
            assertTrue("shown when ready, not at the next read: $ages", ages[ages.size / 2] < 200)
            assertTrue("$shown", shown.map { it.third }.distinct().size >= 5)
        } finally {
            worker.shutdownNow()
            seeder.close(); local.close()
            root.deleteRecursively()
        }
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000L
        while (!condition()) { check(System.nanoTime() < end) { "The fixture did not get ready" }; Thread.sleep(20) }
    }
}
