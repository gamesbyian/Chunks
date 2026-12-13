package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentInfo

class SelectiveMagnetTest {
    private fun file(name: String, bytes: Int = 500) =
        Entry(listOf(name), bytes.toLong()) { ByteArray(bytes).inputStream() }

    private val request = Request("Series", listOf(file("a"), file("empty", 0), file("b"), file("c")),
        trackerTiers = listOf(listOf("https://tracker.example/path")), alignFiles = true)

    @Test fun nativeFileIndicesSurvivePaddingAndEmptyFilesWithoutSharingTrackers() {
        DesktopLibtorrent.ensureLoaded()
        val result = TorrentMetainfoBuilder.build(request)
        val info = TorrentInfo.bdecode(result.torrent)
        assertEquals(listOf(0, 3, 5), result.choices.map { it.index })
        for (file in result.choices) {
            assertFalse(info.files().padFileAt(file.index))
            assertEquals("Series/" + file.path, info.files().filePath(file.index).replace('\\', '/'))
        }
        val link = requireNotNull(result.selectiveMagnet(setOf(5, 0)))
        assertEquals("magnet:?xt=urn:btih:${info.infoHash().toHex()}&so=0,5", link)
        val parsed = AddTorrentParams.parseMagnetUri(link)
        assertEquals(info.infoHash().toHex(), parsed.infoHashes.v1.toHex())
        assertEquals(listOf(true, false, false, false, false, true), parsed.filePriorities().map { it != Priority.IGNORE })
        for (set in listOf(emptySet(), setOf(0, 1), setOf(2), setOf(6), setOf(0, 3, 5)))
            assertNull(result.selectiveMagnet(set))
    }

    @Test fun onlyBoundedPublicV1DefinitionsOfferSelection() {
        for (input in listOf(request.copy(private = true), request.copy(hybrid = true),
            request.copy(entries = List(257) { file("entry$it") }))) {
            val result = TorrentMetainfoBuilder.build(input)
            assertTrue(result.choices.isEmpty())
            assertNull(result.selectiveMagnet(setOf(0)))
        }
    }
}
