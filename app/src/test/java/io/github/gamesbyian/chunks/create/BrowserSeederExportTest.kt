package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.*
import org.junit.Test

class BrowserSeederExportTest {
    private val data = ByteArray(131073) { it.toByte() }
    private val request = TorrentMetainfoBuilder.Request("example.bin",
        listOf(TorrentMetainfoBuilder.Entry(listOf("example.bin"), data.size.toLong()) { data.inputStream() }),
        trackerTiers = listOf(listOf("https://tracker.example/announce?passkey=hidden")),
        comment = "private comment", webSeeds = listOf("https://mirror.example/example.bin"))

    @Test fun supplementaryFormattingCharactersAreRejectedLikeTheBrowser() {
        val exact = javaClass.getResource("/browser-peer-code.txt")!!.readText().trim()
        val bytes = java.util.Base64.getDecoder().decode(exact.substringAfter(':'))
        val start = bytes.toString(Charsets.ISO_8859_1).indexOf("example.bin")
        val name = "bad" + String(Character.toChars(0xE0001)) + ".bin"
        name.encodeToByteArray().copyInto(bytes, start)
        val code = "chunks-peer-v1:" + java.util.Base64.getEncoder().encodeToString(bytes)
        assertNull(io.github.gamesbyian.chunks.browserPeerDraft(code))
    }

    @Test fun preservesExactTopicAndPieceHashesWithoutOriginalDiscoveryRoutes() {
        val created = TorrentMetainfoBuilder.build(request)
        val export = requireNotNull(BrowserSeederExport.prepare(created, request))
        assertEquals(created.infoHashV1, export.hash)
        assertEquals("59143c73fbc669c18bdeb36c7cfa13888c03a2d935b18d939c628692360c16ff", export.fileSha256)
        assertFalse(export.bytes.decodeToString().contains(requireNotNull(export.fileSha256)))
        val code = requireNotNull(export.peerCode())
        assertEquals(javaClass.getResource("/browser-peer-code.txt")!!.readText().trim(), code)
        assertArrayEquals(export.bytes, java.util.Base64.getDecoder().decode(code.substringAfter(':')))
        assertArrayEquals(TorrentMetainfoReader.v1PieceHashes(created.torrent),
            TorrentMetainfoReader.v1PieceHashes(export.bytes))
        assertTrue(TorrentMetainfoReader.infoOnlyCopy(export.bytes).droppedKeys.isEmpty())
        assertFalse(export.bytes.decodeToString().contains("hidden"))
        assertFalse(export.bytes.decodeToString().contains("mirror.example"))
        assertFalse(export.bytes.decodeToString().contains("private comment"))
    }

    @Test fun refusesPrivateHybridRelatedOrChangedMetadata() {
        for (variant in listOf(request.copy(private = true, webSeeds = emptyList()), request.copy(hybrid = true),
            request.copy(collectionNames = listOf("Personal")))) {
            val built = TorrentMetainfoBuilder.build(variant)
            if (variant.private || variant.hybrid) assertNull(built.browserFileSha256)
            assertNull(BrowserSeederExport.prepare(built, variant))
        }
        val changed = TorrentMetainfoBuilder.build(request)
        changed.torrent[0] = 0
        assertNull(BrowserSeederExport.prepare(changed, request))
    }
}
