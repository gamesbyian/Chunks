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

    @Test fun compareUntrustedBrowserReportAgainstTheOriginalFileAndDefinition() {
        val plan = requireNotNull(BrowserSeederExport.prepare(TorrentMetainfoBuilder.build(request), request))
        val report = """{
            "format":"chunks-browser-connection-v1", "transport":"WebRTC",
            "verifiedAt":"2026-12-20T12:00:00.000Z", "infoHashV1":"${plan.hash}",
            "fileSha256":"${plan.fileSha256}", "verifiedBytes":131073,
            "previouslyCheckedBytes":16384, "expectedChecksumMatched":null
        }"""
        fun compare(text: String) = BrowserReceiptCheck.compare(plan, text)
        val match = requireNotNull(compare(report))
        assertTrue(match.sameTopic && match.sameDigest && match.sameLength)
        assertFalse(match.expected)
        assertTrue(requireNotNull(compare(report.replace("null", "true"))).expected)
        assertFalse(requireNotNull(compare(report.replace(plan.hash, "0".repeat(40)))).sameTopic)
        assertFalse(requireNotNull(compare(report.replace(plan.fileSha256!!, "0".repeat(64)))).sameDigest)
        assertFalse(requireNotNull(compare(report.replace("131073", "131072"))).sameLength)
        assertNull(compare(report.replace("16384", "131073")))
        assertNull(compare(report.replace("WebRTC", "TCP")))
        assertNull(compare(report.replace("null", "false")))
        assertNull(compare(report.replace("{", """{"verifiedBytes":131073,""")))
        assertNull(compare(report.replace("{", """{"extra":1,""")))
        assertNull(compare(report + " ".repeat(2048)))
    }

    @Test fun setupLinkUsesOnlyTheTrustedRootAndStrippedCode() {
        val plan = requireNotNull(BrowserSeederExport.prepare(TorrentMetainfoBuilder.build(request), request))
        val root = "https://peer.example/"
        assertEquals(root + "#" + plan.peerCode(), plan.receiverLink(root))
        val link = requireNotNull(plan.receiverLink(root))
        val matrix = requireNotNull(publicLinkModules(link))
        val margin = matrix.topLeftOnBit[0]
        val width = matrix.width - 2 * margin
        val modules = com.google.zxing.common.BitMatrix(width)
        for (y in 0 until width) for (x in 0 until width) {
            if (matrix[x + margin, y + margin]) modules.set(x, y)
        }
        val text = com.google.zxing.qrcode.decoder.Decoder().decode(modules).text
        assertEquals(link, text)
        val draft = requireNotNull(io.github.gamesbyian.chunks.browserPeerDraft(text))
        assertArrayEquals(plan.bytes, draft.bytes)
        assertNull(draft.originalDocument)
        assertNull(io.github.gamesbyian.chunks.browserPeerDraft(text.replace(root, root + "redirect/")))
        for (bad in listOf("http://peer.example/", "https://user@peer.example/", "https://peer.example:443/",
            "https://PEER.example/", root + "#other/", root + "?token/", root + "peer/", root + "/",
            "https://127.0.0.1/", "https://xn--peer.example/", "https://peer.example", root + "\n/"))
            assertNull(bad, plan.receiverLink(bad))
    }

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
        assertArrayEquals(TorrentMetainfoReader.v1PieceLayout(created.torrent).digests,
            TorrentMetainfoReader.v1PieceLayout(export.bytes).digests)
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
