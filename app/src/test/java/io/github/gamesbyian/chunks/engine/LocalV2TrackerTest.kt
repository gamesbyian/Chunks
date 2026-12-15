package io.github.gamesbyian.chunks.engine

import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Use the actual verified resume database required for pure v2 registration. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalV2TrackerTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }


    @Test fun unusedV1SlotCannotHideFailedV2Announce() {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
        val engine = engine(temp.newFolder("state"))
        val file = temp.newFile("payload.bin").apply { writeBytes(ByteArray(65536).also { Random(55).nextBytes(it) }) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .addTracker("http://127.0.0.1:$port/announce", 0).generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        val row = (engine.addStoppedChecked(torrent, temp.newFolder("destination"), id) as LocalAddResult.AddedStopped).status
        assertEquals(LocalTrackerSummary(1, 0, 0, 0), engine.exactStatus(id)?.trackers)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(row).outcome)
        val end = System.nanoTime() + 30_000_000_000L
        while (engine.exactStatus(id)?.trackers?.failing != 1) {
            check(System.nanoTime() < end) { "No failed announce recorded" }
            Thread.sleep(100)
        }
        assertEquals(LocalTrackerState.FAILING, engine.trackerEntries(row.infoHash)?.single()?.state)
        assertEquals(LocalTrackerSummary(1, 0, 0, 1), engine.exactStatus(id)?.trackers)
    }
}
