package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.ByteArrayOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A definition of several MiB with 20,000 files is added, saved and restored like any other. */
class LocalLargeDefinitionTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun close() = engines.close()

    @Test fun aLargePackSurvivesARestart() {
        val files = TorrentMetainfoBuilder.MAX_FILES
        val pieces = 400_000
        val bytes = ByteArrayOutputStream().apply {
            fun text(value: String) = write(value.toByteArray())
            text("d4:infod5:filesl")
            repeat(files) { text("d6:lengthi${pieces / files * 16_384L}e4:pathl2:d${it % 10}10:f%05d.binee".format(it)) }
            text("e4:name4:pack12:piece lengthi16384e6:pieces${pieces * 20}:")
            write(kotlin.random.Random(7).nextBytes(pieces * 20))
            text("ee")
        }.toByteArray()
        assertTrue(bytes.size in 8_000_000..TorrentMetainfoReader.MAX_BYTES)
        val state = temp.newFolder()
        fun engine() = engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state))
        val first = engine()
        val row = (first.addStopped(bytes, temp.newFolder()) as LocalAddResult.AddedStopped).status
        assertEquals(files, first.files(row.infoHash)?.size)
        first.close()
        val second = engine()
        val restored = requireNotNull(second.status(row.infoHash))
        assertTrue(restored.stopped)
        assertEquals(row.name, restored.name)
        assertEquals(files, second.files(row.infoHash)?.size)
        assertEquals(pieces.toLong() * 16_384, second.files(row.infoHash)?.sumOf { it.sizeBytes })
    }
}
