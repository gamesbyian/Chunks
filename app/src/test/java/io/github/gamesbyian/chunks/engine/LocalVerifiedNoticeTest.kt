package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.observeCompletion
import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
class LocalVerifiedNoticeTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }


    @Test fun currentV2DownloadDeliversOnceAfterPeerVerification() {
        val source = temp.newFolder("source")
        val file = File(source, "notice.bin").apply { writeBytes(ByteArray(262144).also { Random(13).nextBytes(it) }) }
        val bytes = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
        val seed = engine(temp.newFolder("seed-state"))
        val device = engine(temp.newFolder("device-state"))
        val destination = temp.newFolder("destination")
        fun await(what: String, ready: () -> Boolean) {
            val deadline = System.nanoTime() + 30_000_000_000L
            while (!ready()) {
                check(System.nanoTime() < deadline) { what }
                Thread.sleep(50)
            }
        }
        fun start(local: LocalTorrentEngine, folder: File) {
            val added = local.addStoppedChecked(bytes, folder, id) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, local.recheckRegistration(added.status).outcome)
            val checked = requireNotNull(local.exactStatus(id))
            assertEquals(LocalCommandOutcome.VERIFIED, local.toggleReviewed(checked).outcome)
        }
        start(seed, source)
        await("Seeding") { seed.exactStatus(id)?.state == LocalTransferState.SEEDING }
        start(device, destination)
        await("Watchable") { device.exactStatus(id)?.let { LocalCompletionWatches.canWatch(it) } == true }
        val row = requireNotNull(device.exactStatus(id))
        val before = requireNotNull(device.observeCompletion(row.infoHash, row.nativeReviewToken))
        val watches = LocalCompletionWatches()
        assertTrue(watches.watch(row, before.selectedFiles))
        var delivered = 0
        fun poll() = watches.observe(device.list(), { device.observeCompletion(it.hash, it.generation) }) {
            delivered += it
            true
        }
        poll()
        assertEquals(0, delivered)
        assertTrue(device.connectPeer(row.infoHash, java.net.InetSocketAddress("127.0.0.1", seed.listenPort())))
        await("Verified completion") { poll(); delivered > 0 }
        poll()
        assertEquals(1, delivered)
        assertArrayEquals(file.readBytes(), File(destination, file.name).readBytes())
    }
}
