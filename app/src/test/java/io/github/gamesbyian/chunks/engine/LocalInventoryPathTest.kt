package io.github.gamesbyian.chunks.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** The list reads each transfer's folder in the same native query as the rest of its row. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalInventoryPathTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun everyKindOfReadGivesTheSameFolder() {
        DesktopLibtorrent.ensureLoaded()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", enableDht = false, enableLsd = false,
            enablePortMapping = false, stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val places = listOf("one", "zwei \u00fc").associate { name ->
                val place = temp.newFolder(name).canonicalFile
                val file = File(place, "file.bin").apply { writeBytes(ByteArray(20_000) { (it * name.length).toByte() }) }
                val torrent = TorrentBuilder().path(file).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                (engine.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped).status.infoHash to place.path
            }
            val everything = LocalInventoryDetailDemand(allTrackers = true, allAvailability = true)
            for (rows in listOf(engine.baseInventory(), engine.screenInventory(everything), places.keys.map { requireNotNull(engine.status(it)) }))
                assertEquals(places, rows.associate { it.infoHash to it.savePath.trimEnd('/') })
            assertTrue(places.size == 2)
        }
    }
}
