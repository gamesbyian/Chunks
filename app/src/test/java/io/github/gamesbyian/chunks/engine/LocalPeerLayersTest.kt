package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo

class LocalPeerLayersTest {
    @Test fun boundedSelection() {
        val limit = LocalPeerLayers.LIMIT
        assertTrue(LocalPeerLayers.validSizes(listOf(1, limit - 1)))
        assertFalse(LocalPeerLayers.validSizes(listOf(1, limit)))
        assertFalse(LocalPeerLayers.validSizes(listOf(0)))
        assertFalse(LocalPeerLayers.validSizes(emptyList()))
        assertFalse(LocalPeerLayers.validSizes(List(33) { 1 }))
    }

    @Test fun nativeMultiFileDefinitionsRequireExactCoverageAndEveryHybridPiece() {
        DesktopLibtorrent.ensureLoaded()
        val folder = Files.createTempDirectory("layers").toFile()
        try {
            fun member(name: String, length: Int, seed: Long) =
                ByteArray(length).also { java.util.Random(seed).nextBytes(it); File(folder, name).writeBytes(it) }
            val a = member("a.bin", 65_539, 1)
            val b = member("b.bin", a.size, 2)
            val small = member("c.bin", 17, 3)
            for (hybrid in listOf(false, true)) {
                val bytes = TorrentBuilder().path(folder).pieceSize(32_768).apply {
                    if (!hybrid) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val owner = TorrentMetainfoReader.inspectV2(bytes).identity
                fun rebuild(vararg copies: ByteArray, input: ByteArray = bytes): ByteArray? {
                    val info = TorrentInfo.bdecode(input)
                    return LocalPeerLayers.capture(info, requireNotNull(TorrentMetainfoReader.inspectV2(input).identity.v2), copies.map { it.size.toLong() })
                        ?.rebuild(copies.map { PieceBytes.Memory(it) })
                }
                val rebuilt = requireNotNull(rebuild(b, a))
                assertEquals(owner, TorrentMetainfoReader.inspectV2(rebuilt).identity)
                assertArrayEquals(rebuilt, rebuild(a, small, b))
                assertNull(rebuild(a))
                assertNull(rebuild(b, b))
                assertNull(rebuild(a, b, ByteArray(small.size)))
                assertNull(rebuild(a, b.copyOf().apply { this[lastIndex]++ }))
                assertNull(LocalPeerLayers.capture(TorrentInfo.bdecode(bytes), "0".repeat(64), listOf(a.size.toLong())))
                if (hybrid) {
                    // Preserve every v2 root but corrupt the v1 hash of b's padded tail.
                    val marker = "6:pieces140:"
                    val start = bytes.toString(Charsets.ISO_8859_1).indexOf(marker)
                    assertTrue(start >= 0)
                    val damaged = bytes.copyOf().apply { this[start + marker.length + 119]++ }
                    assertNull(rebuild(b, a, input = damaged))
                }
            }
            assertArrayEquals(a, File(folder, "a.bin").readBytes())
            assertArrayEquals(b, File(folder, "b.bin").readBytes())
        } finally { check(folder.deleteRecursively()) }
    }
}
