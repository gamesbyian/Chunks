package io.github.gamesbyian.chunks.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.int_string_map
import org.libtorrent4j.swig.libtorrent

@RunWith(AndroidJUnit4::class)
class LocalNativeResumeLayoutInstrumentedTest {
    @Test fun androidStartupPreservesMappedResumeAndBothPayloadNames() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath()
        val fixture = Files.createTempDirectory(cache, "chunks-mapped-resume-").toFile()
        val state = File(fixture, "state").apply { check(mkdir()) }
        val place = File(fixture, "place").apply { check(mkdir()) }
        val payload = ByteArray(16_401) { (it * 31).toByte() }
        val original = File(place, "original.bin").apply { writeBytes(payload) }
        val renamed = File(place, "renamed.bin")
        val definition = TorrentBuilder().path(original).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        val saved = LocalTorrentEngine(config).use { engine ->
            engine.start()
            (engine.addStopped(definition, place) as LocalAddResult.AddedStopped).status
        }
        fun reopenStore() = LocalResumeStore.open(state, LocalResumeDirectoryInventory.prepare(state))
        val mappedBytes = reopenStore().use { store ->
            assertTrue(store is LocalResumeDatabase)
            val error = error_code()
            val raw = requireNotNull(libtorrent.read_resume_data_ex(
                Vectors.bytes2byte_vector(requireNotNull(store.current(saved.infoHash))), error))
            assertEquals(0, error.value())
            raw.set_renamed_files(int_string_map().apply { put(0, renamed.name) })
            Vectors.byte_vector2bytes(libtorrent.write_resume_data_buf_ex(raw)).also {
                store.save(saved.infoHash, it)
            }
        }
        Files.move(original.toPath(), renamed.toPath())
        val unrelated = ByteArray(payload.size) { 3 }
        original.writeBytes(unrelated)

        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertEquals(emptyList<String>(), engine.completeIdentityInventory())
            assertTrue(engine.restoreProblems.single().endsWith("(native file layout is unsupported)"))
            assertEquals(LocalDeleteDataDispatch.NOT_FOUND, engine.removeWithDataIfMatching(
                saved.infoHash, saved.name, saved.savePath, saved.nativeReviewToken).dispatch)
            assertTrue(engine.addStoppedChecked(definition, place) is LocalAddResult.Refused)
        }
        reopenStore().use { store ->
            assertArrayEquals(mappedBytes, store.current(saved.infoHash))
        }
        assertArrayEquals(unrelated, original.readBytes())
        assertArrayEquals(payload, renamed.readBytes())
    }
}
