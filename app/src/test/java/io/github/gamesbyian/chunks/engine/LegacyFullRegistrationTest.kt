package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LegacyFullRegistrationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun legacyEventStoreCannotCommitFullRegistrations() {
        DesktopLibtorrent.ensureLoaded()
        val payload = File(temp.newFolder(), "file.bin").apply { writeBytes(ByteArray(33_000) { it.toByte() }) }
        val place = temp.newFolder()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder())
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            for (pure in listOf(true, false)) {
                val bytes = TorrentBuilder().path(payload).pieceSize(16_384)
                    .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
                val owner = TorrentMetainfoReader.inspectV2(bytes).identity
                assertEquals(LocalAddResult.Refused("Verified resume storage is unavailable"),
                    engine.addStoppedChecked(bytes, place, owner))
                assertTrue(engine.list().isEmpty())
            }
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            assertTrue(cold.list().isEmpty())
            assertTrue(place.listFiles()!!.isEmpty())
        }
    }
}
