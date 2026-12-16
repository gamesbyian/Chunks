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

    @Test fun compactCreationMatchesBrowserQrAndNativeReader() {
        val name = "shared.bin"
        val bytes = ByteArray(1_048_577) { 37 }
        val file = TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }
        val entries = listOf(file)
        val size = requireNotNull(BrowserSeederExport.compactPieceLength(name, entries))
        assertEquals(65_536, size)
        val draft = TorrentMetainfoBuilder.Request(name, entries, pieceLength = size)
        val created = TorrentMetainfoBuilder.build(draft)
        val code = requireNotNull(BrowserSeederExport.prepare(created, draft)?.peerCode())
        assertEquals("2cf63544fc8343fb2e175ef1b45a9d9787984883", created.infoHashV1)
        assertEquals(575, code.length)
        assertNotNull(peerCodeModules(code))
        assertEquals(created.infoHashV1, io.github.gamesbyian.chunks.browserPeerDraft(code)?.preview?.expectedHash)
        io.github.gamesbyian.chunks.engine.DesktopLibtorrent.ensureLoaded()
        assertEquals(created.infoHashV1, org.libtorrent4j.TorrentInfo.bdecode(created.torrent).infoHash().toHex())
        assertNull(BrowserSeederExport.compactPieceLength(name, entries + file))
        assertNull(BrowserSeederExport.compactPieceLength(name, listOf(TorrentMetainfoBuilder.Entry(file.path, 67_108_865L, file.open))))
        assertNull(BrowserSeederExport.compactPieceLength(name, listOf(TorrentMetainfoBuilder.Entry(file.path, 16_384L, file.open))))
        assertNull(BrowserSeederExport.compactPieceLength("folder", entries))
    }

    @Test fun compactQrAllowsRoomForTheFullUtf8Name() {
        val name = "雪".repeat(85)
        val bytes = ByteArray(16 * 16_384 + 1)
        val entries = listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() })
        val size = requireNotNull(BrowserSeederExport.compactPieceLength(name, entries))
        assertEquals(32_768, size)
        val draft = TorrentMetainfoBuilder.Request(name, entries, pieceLength = size)
        val created = TorrentMetainfoBuilder.build(draft)
        val code = requireNotNull(BrowserSeederExport.prepare(created, draft)?.peerCode())
        assertNotNull(peerCodeModules(code))
        assertEquals(name, io.github.gamesbyian.chunks.browserPeerDraft(code)?.preview?.name)
    }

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
