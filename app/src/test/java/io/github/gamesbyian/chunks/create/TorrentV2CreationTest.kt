package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo

class TorrentV2CreationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pureV2MatchesIndependentNativeCreationAndVerifiesEveryPiece() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("Album")
        val files = listOf(1, 16384, 16385, 0, 131077).mapIndexed { i, size ->
            File(root, "$i.bin").apply { writeBytes(ByteArray(size) { (it * 31 + i).toByte() }) }
        }
        for (piece in listOf(16384, 65536)) {
            val entries = files.reversed().map { Entry(listOf(it.name), it.length(), it::inputStream) }
            val result = TorrentMetainfoBuilder.buildForShare(Request(root.name, entries, pieceLength = piece), true)
            assertTrue(result is TorrentMetainfoBuilder.V2Only)
            val reference = TorrentInfo.bdecode(TorrentBuilder().path(root).pieceSize(piece)
                .flags(TorrentBuilder.V2_ONLY).generate().entry().bencode())
            val native = TorrentInfo.bdecode(result.torrent)
            assertFalse(native.infoHashes().hasV1())
            assertEquals(reference.infoHashes().swig().getV2().to_hex(), result.infoHashV2)
            assertEquals(result.infoHashV2, native.infoHashes().swig().getV2().to_hex())
            assertEquals(native.numPieces(), result.pieceCount)
            val definition = TorrentMetainfoReader.inspectV2(result.torrent)
            assertNull(definition.identity.v1)
            val topics = TorrentMagnetTopics.parse(requireNotNull(result.magnet))
            assertNull(topics.btih)
            assertTrue(topics.matches(definition.identity))
            var checked = 0
            definition.files.forEachIndexed { index, file ->
                val bytes = File(root, file.path).readBytes()
                for (offset in bytes.indices step piece) {
                    val expected = requireNotNull(definition.piece(index, (offset / piece).toLong()))
                    val part = bytes.copyOfRange(offset, minOf(offset + piece, bytes.size))
                    assertTrue(expected.matches(part))
                    part[0] = part[0].inc()
                    assertFalse(expected.matches(part))
                    checked++
                }
            }
            assertEquals(result.pieceCount, checked)
        }
    }

    @Test fun identicalMultiPieceFilesShareOneCanonicalLayerInBothFormats() {
        DesktopLibtorrent.ensureLoaded()
        val entries = listOf("a", "b").map { Entry(listOf(it), 45000) { ByteArray(45000).inputStream() } }
        for (pure in listOf(true, false)) {
            val result = TorrentMetainfoBuilder.buildForShare(Request("Pair", entries, hybrid = !pure), pure)
            val definition = TorrentMetainfoReader.inspectV2(result.torrent)
            assertEquals(2, definition.files.size)
            assertEquals(1, definition.files.map { it.piecesRoot }.distinct().size)
            assertEquals(!pure, TorrentInfo.bdecode(result.torrent).infoHashes().hasV1())
        }
    }

    @Test fun privateSingleFileWithholdsMagnetAndPublicLinkUsesExactLength() {
        val entry = Entry(listOf("a b"), 3) { byteArrayOf(1, 2, 3).inputStream() }
        for (private in listOf(true, false)) {
            val result = TorrentMetainfoBuilder.buildForShare(Request("a b", listOf(entry),
                trackerTiers = listOf(listOf("https://example.org/announce")), private = private), true)
            val definition = TorrentMetainfoReader.inspectV2(result.torrent)
            assertEquals("a b", definition.declaredBackingPath(definition.files.single()))
            if (private) assertNull(result.magnet)
            else assertEquals("magnet:?xt=urn:btmh:1220${definition.identity.v2}&dn=a%20b&xl=3" +
                "&tr=https%3A%2F%2Fexample.org%2Fannounce", result.magnet)
        }
    }
}
