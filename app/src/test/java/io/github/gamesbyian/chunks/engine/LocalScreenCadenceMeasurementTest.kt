package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalScreenObservationPump
import io.github.gamesbyian.chunks.LocalScreenPollOutcome
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
            val shown = mutableListOf<Triple<Long, Long, Int>>()
            fun now() = System.nanoTime() / 1_000_000
            runBlocking {
                withTimeoutOrNull(8_000) {
                    pump.observe(
                        consume = { outcome ->
                            val (readAt, ppm) = (outcome as LocalScreenPollOutcome.Fresh).value
                            shown += Triple(now(), readAt, ppm)
                        },
                        overdue = { error("The native read stalled") },
                        prepareRead = { { val status = local.list().single(); now() to status.progressPpm } }
                    )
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

    @Test fun serviceActivityEvidenceMatchesInventoryWithoutBuildingTransferRows() {
        DesktopLibtorrent.ensureLoaded()
        val root = Files.createTempDirectory("chunks-service-activity-").toFile()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0")
        try {
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val hashes = List(96) { index ->
                    val file = File(root, "fixture-$index.bin").apply { writeText(index.toString()) }
                    val torrent = TorrentBuilder().path(file).pieceSize(16 * 1024)
                        .flags(TorrentBuilder.V1_ONLY).addTracker("http://127.0.0.1:1/announce").generate().entry().bencode()
                    (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status.infoHash
                }
                val fullInventory = engine.list()
                val policyInventory = engine.baseInventory()
                assertEquals(hashes.size, fullInventory.size)
                assertTrue(fullInventory.all { it.trackers?.total == 1 })
                assertTrue(policyInventory.all { it.trackers == null })
                assertEquals(fullInventory.map { it.copy(trackers = null, swarm = null) },
                    policyInventory.map { it.copy(swarm = null) })
                val complete = requireNotNull(engine.completePolicyInventory())
                assertEquals(complete.map { it.infoHash }, engine.completeIdentityInventory())
                assertEquals(complete.map { it.savePath }, engine.completeSavePathInventory())
                val completeSamples = List(25) {
                    val start = System.nanoTime()
                    assertEquals(hashes.size, engine.completePolicyInventory()?.size)
                    val projected = System.nanoTime()
                    assertEquals(hashes.size, engine.completeIdentityInventory()?.size)
                    val identities = System.nanoTime()
                    assertEquals(hashes.size, engine.completeSavePathInventory()?.size)
                    val paths = System.nanoTime()
                    Triple(projected - start, identities - projected, paths - identities)
                }
                val fullUs = completeSamples.map { it.first }.sorted()[completeSamples.size / 2] / 1_000
                val identityUs = completeSamples.map { it.second }.sorted()[completeSamples.size / 2] / 1_000
                val pathUs = completeSamples.map { it.third }.sorted()[completeSamples.size / 2] / 1_000
                println("CHUNKS_LOCAL_COMPLETE_REGISTRY jobs=${hashes.size} full_us=$fullUs identity_us=$identityUs paths_us=$pathUs")
                fun sameAnswer(expected: Boolean) {
                    assertEquals(expected, engine.list().any { !it.stopped })
                    assertEquals(expected, engine.hasRunningOrQueuedTransfers())
                }
                val counts = engine.diagnosticCounts()
                assertEquals(policyInventory.groupingBy { it.state }.eachCount(), counts.states.filterValues { it > 0 })
                assertEquals(policyInventory.count { it.stopped }, counts.stopped)
                assertEquals(policyInventory.count { it.error != null }, counts.errors)
                val diagnosticSamples = List(25) {
                    val start = System.nanoTime()
                    assertEquals(hashes.size, engine.baseInventory().size)
                    val listed = System.nanoTime()
                    assertEquals(hashes.size, engine.diagnosticCounts().states.values.sum())
                    val counted = System.nanoTime()
                    (listed - start) to (counted - listed)
                }
                val baseUs = diagnosticSamples.map { it.first }.sorted()[diagnosticSamples.size / 2] / 1_000
                val leanUs = diagnosticSamples.map { it.second }.sorted()[diagnosticSamples.size / 2] / 1_000
                println("CHUNKS_LOCAL_DIAGNOSTIC_COUNTS jobs=${hashes.size} base_us=$baseUs counts_us=$leanUs")
                sameAnswer(false)
                repeat(4) { sameAnswer(false) }
                val paired = List(25) {
                    val start = System.nanoTime()
                    assertTrue(engine.list().none { !it.stopped })
                    val listed = System.nanoTime()
                    assertTrue(!engine.hasRunningOrQueuedTransfers())
                    val checked = System.nanoTime()
                    (listed - start) to (checked - listed)
                }
                val inventoryUs = paired.map { it.first }.sorted()[paired.size / 2] / 1_000
                val activityUs = paired.map { it.second }.sorted()[paired.size / 2] / 1_000
                println("CHUNKS_LOCAL_SERVICE_ACTIVITY jobs=${hashes.size} list_us=$inventoryUs status_us=$activityUs")
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hashes.last()).outcome)
                sameAnswer(true)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(hashes.last()).outcome)
                sameAnswer(false)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000L
        while (!condition()) { check(System.nanoTime() < end) { "The fixture did not get ready" }; Thread.sleep(20) }
    }
}
