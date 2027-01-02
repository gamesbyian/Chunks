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
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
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

    @Test fun copiesOnlySupplyTheBytesTheyVerified() {
        val real = kotlin.random.Random(5).nextBytes(60_001)
        // 20,000-byte v1 pieces do not start on block boundaries. Everything a copy did not verify is junk.
        fun copy(vararg held: IntRange) = io.github.gamesbyian.chunks.engine.PieceBytes.Memory(
            ByteArray(real.size) { if (held.any { range -> it in range }) real[it] else (real[it] + 1).toByte() })
        val first = copy(0 until 20_000, 40_000 until 60_001)
        // A partly downloaded file can also be shorter than the finished one.
        val second = io.github.gamesbyian.chunks.engine.PieceBytes.Memory(
            ByteArray(40_000) { if (it >= 20_000) real[it] else (real[it] + 1).toByte() })
        val output = io.github.gamesbyian.chunks.engine.StoppedPieceComparison.Combined(real.size.toLong())
        assertTrue(output.add(first, 40_000, 60_001) && output.add(first, 0, 20_000))
        assertFalse(output.complete)
        assertFalse("junk against a verified range", output.add(second, 10_000, 40_000))
        assertTrue(output.add(second, 20_000, 40_000) && output.complete)
        assertTrue(output.add(copy(0 until 60_001), 0, 60_001))
        assertTrue(real.contentEquals(ByteArray(real.size).also { output.read(0, it, 0, it.size) }))
    }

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

    private fun large(file: File, seed: Int, size: Int): File {
        val block = kotlin.random.Random(seed).nextBytes(1024 * 1024)
        file.outputStream().buffered().use { out ->
            var left = size
            while (left > 0) {
                java.nio.ByteBuffer.wrap(block).putInt(0, left)
                out.write(block, 0, minOf(left, block.size))
                left -= minOf(left, block.size)
            }
        }
        return file
    }

    private fun erase(file: File, from: Int, to: Int) = java.io.RandomAccessFile(file, "rw").use {
        it.seek(from.toLong())
        val zeros = ByteArray(1024 * 1024)
        var left = to - from
        while (left > 0) { it.write(zeros, 0, minOf(left, zeros.size)); left -= minOf(left, zeros.size) }
    }

    /** [seeds] gives the wanted files, all of [size]. Each gets two v1 copies holding one half each. */
    private fun halves(seeds: List<Int>, size: Int, sibling: Boolean) {
        DesktopLibtorrent.ensureLoaded()
        val folder = temp.newFolder("wanted")
        seeds.forEach { large(File(folder, "$it.bin"), it, size) }
        val wanted = TorrentBuilder().path(folder).pieceSize(65536).generate().entry().bencode()
        val identity = TorrentMetainfoReader.inspectV2(wanted).identity
        val withoutLayers = "d4:info".toByteArray() + TorrentMetainfoReader.layerInput(wanted).raw + "e".toByteArray()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val donors = seeds.flatMap { seed ->
                listOf(0, 1).map { half ->
                    val place = temp.newFolder("donor-$seed-$half")
                    val set = File(place, "set-$seed-$half").apply { check(mkdir()) }
                    val file = File(set, "a.bin").also { File(folder, "$seed.bin").copyTo(it) }
                    if (sibling) File(set, "b.bin").writeText("other $half")
                    val meta = if (sibling) v1FolderDefinition(set, 16384) else TorrentBuilder().path(file).pieceSize(16384)
                        .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                    if (half == 0) erase(file, size / 2, size) else erase(file, 0, size / 2)
                    // The two single-file definitions would otherwise be one torrent.
                    val own = if (sibling) meta else definitionNamed(meta, "$half.bin").also { check(file.renameTo(File(set, "$half.bin"))) }
                    val row = (engine.addStoppedChecked(own, if (sibling) place else set) as LocalAddResult.AddedStopped).status
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                    LocalStoppedSwarmReview.layerSources(engine, null, row.infoHash) { true }.single { it.job.readSize == size.toLong() }
                }
            }
            val request = requireNotNull(LocalPeerDefinition.forLocalDraft(
                "magnet:?xt=urn:btih:${identity.v1}&xt=urn:btmh:1220${identity.v2}&so=0"))
            fun rebuild(sources: List<LocalStoppedSwarmReview.Sample>) =
                LocalStoppedSwarmReview.documentLayers(engine, request, withoutLayers, sources, emptyList()) { true }
            assertNull(rebuild(donors.dropLast(1)))
            assertEquals(identity, TorrentMetainfoReader.inspectV2(requireNotNull(rebuild(donors))).identity)
        }
    }

    private fun definitionNamed(meta: ByteArray, name: String): ByteArray {
        val text = meta.toString(Charsets.ISO_8859_1)
        require(text.split("4:name5:a.bin").size == 2)
        return text.replace("4:name5:a.bin", "4:name${name.length}:$name").toByteArray(Charsets.ISO_8859_1)
    }

    /** Two files of one size past 8 MiB: only their v1 pieces tell which partial copies belong together. */
    @Test fun equallyLargeFilesKeepTheirOwnPartialCopies() = halves(listOf(1, 2), 9 * 1024 * 1024, sibling = false)

    /** 8,320 pieces: more than a recovery journal takes, but reading needs no journal. */
    @Test fun aSourceWithManySmallPiecesStillSuppliesItsHalf() = halves(listOf(3), 130 * 1024 * 1024, sibling = true)
}
