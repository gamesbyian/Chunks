package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalPeerDefinition
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O178: missing piece layers rebuilt from two partial copies past the former 8 MiB limit. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalLargeLayerSourcesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun twoPartialCopiesRebuildALargeFilesLayers() {
        DesktopLibtorrent.ensureLoaded()
        val bytes = kotlin.random.Random(178).nextBytes(20 * 1024 * 1024 + 5)
        val half = 10 * 1024 * 1024
        fun definition(file: File, piece: Int, flags: org.libtorrent4j.swig.create_flags_t? = null) =
            TorrentBuilder().path(file).pieceSize(piece).apply { if (flags != null) flags(flags) }.generate().entry().bencode()
        val wanted = definition(File(temp.newFolder("wanted"), "film.bin").apply { writeBytes(bytes) }, 65536)
        val identity = TorrentMetainfoReader.inspectV2(wanted).identity
        val withoutLayers = "d4:info".toByteArray() + TorrentMetainfoReader.layerInput(wanted).raw + "e".toByteArray()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            fun donor(name: String, pure: Boolean, from: Int, to: Int): Pair<File, LocalStoppedSwarmReview.Sample> {
                val file = File(temp.newFolder(name), "$name.bin").apply { writeBytes(bytes) }
                val meta = definition(file, 32768, if (pure) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY)
                file.writeBytes(ByteArray(bytes.size).also { bytes.copyInto(it, from, from, to) })
                val id = TorrentMetainfoReader.reviewLocalFile(meta).identity
                val row = ((if (pure) engine.addStoppedChecked(meta, file.parentFile, id)
                    else engine.addStoppedChecked(meta, file.parentFile)) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                return file to LocalStoppedSwarmReview.layerSources(engine, null, id.v2 ?: requireNotNull(id.v1)) { true }.single()
            }
            // The ranges overlap, on different pieces of information about the same bytes.
            val (_, left) = donor("left", false, 0, half + 3 * 32768)
            val (second, right) = donor("right", true, half, bytes.size)
            val request = requireNotNull(LocalPeerDefinition.forLocalDraft(
                "magnet:?xt=urn:btih:${identity.v1}&xt=urn:btmh:1220${identity.v2}&so=0"))
            fun rebuild(sources: List<LocalStoppedSwarmReview.Sample>, current: () -> Boolean = { true }) =
                LocalStoppedSwarmReview.documentLayers(engine, request, withoutLayers, sources, emptyList(), current)
            assertNull("half a file", rebuild(listOf(left)))
            var checks = 0
            assertNull("stopped while reading", rebuild(listOf(left, right)) { ++checks < 400 })
            val filled = requireNotNull(rebuild(listOf(right, left)))
            assertEquals(identity, TorrentMetainfoReader.inspectV2(filled).identity)
            assertEquals(TorrentMetainfoReader.layerInput(wanted).layers.keys, TorrentMetainfoReader.layerInput(filled).layers.keys)
            TorrentMetainfoReader.layerInput(wanted).layers.forEach { (root, layer) ->
                assertArrayEquals(layer, TorrentMetainfoReader.layerInput(filled).layers[root])
            }
            // A source changed since it was chosen is refused.
            java.io.RandomAccessFile(second, "rw").use { it.seek(half + 5L * 65536); it.write(ByteArray(64)); it.setLength(it.length() - 1) }
            assertNull(rebuild(listOf(left, right)))
            assertNotNull(engine.status(left.job.key.identity.legacyLocator()))
        }
    }
}
