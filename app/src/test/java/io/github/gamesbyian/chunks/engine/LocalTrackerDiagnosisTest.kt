package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.TrackerFacts
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import java.net.ServerSocket
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F08.12 tracker stage against real libtorrent: a started Local transfer whose only tracker is a closed loopback
 * port reports that tracker as FAILING, and the shared observation carries exactly those counts (no URL). Nothing
 * leaves this host: the tracker address is 127.0.0.1 on a port that was just released.
 */
class LocalTrackerDiagnosisTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    @Test fun aClosedLoopbackTrackerIsReportedAsFailingInTheSharedObservation() {
        val closed = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
        val root = File(temp.newFolder("seed"), "one.bin").apply { writeBytes(ByteArray(64 * 1024).also { Random(77).nextBytes(it) }) }
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker("http://127.0.0.1:$closed/announce", 0).generate().entry().bencode()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(torrent, temp.newFolder("leech")) as LocalAddResult.AddedStopped).status.infoHash
        engine.resume(hash)
        val end = System.currentTimeMillis() + 60_000
        var status = engine.status(hash)
        while ((status?.trackers?.failing ?: 0) < 1) {
            check(System.currentTimeMillis() < end) { "Timed out waiting for a failed announce: trackers=${status?.trackers}" }
            Thread.sleep(200)
            status = engine.status(hash)
        }
        val observation = UnifiedTransferObservations.fromLocal(EnvironmentId("local"), requireNotNull(status))
        assertEquals(TrackerFacts(1, 0, 0, 1), observation.trackers)
        println("CHUNKS_LOCAL_TRACKER_DIAGNOSIS: trackers=${observation.trackers}")
    }
}
