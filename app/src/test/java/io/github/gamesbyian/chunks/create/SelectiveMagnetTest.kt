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
        val selection = requireNotNull(CreatedFileSelection.prepare(result))
        assertEquals(listOf(0, 3, 5), selection.choices.map { it.index })
        for (file in selection.choices) {
            assertFalse(info.files().padFileAt(file.index))
            assertEquals("Series/" + file.path, info.files().filePath(file.index).replace('\\', '/'))
        }
        val link = requireNotNull(selection.selectiveMagnet(setOf(5, 0)))
        assertEquals("magnet:?xt=urn:btih:${info.infoHash().toHex()}&so=0,5", link)
        val parsed = AddTorrentParams.parseMagnetUri(link)
        assertEquals(info.infoHash().toHex(), parsed.infoHashes.v1.toHex())
        assertEquals(listOf(true, false, false, false, false, true), parsed.filePriorities().map { it != Priority.IGNORE })
        for (set in listOf(emptySet(), setOf(0, 1), setOf(2), setOf(6), setOf(0, 3, 5)))
            assertNull(selection.selectiveMagnet(set))
    }

    @Test fun publicBep52LinksRoundTripBothTopicsAndExactNativeIndicesThroughLocalAdd() {
        DesktopLibtorrent.ensureLoaded()
        for (pure in listOf(true, false)) {
            val input = request.copy(alignFiles = false, hybrid = !pure,
                entries = listOf(file("z"), file("middle", 0), file("a", 17000), file("b", 500)))
            val created = TorrentMetainfoBuilder.buildForShare(input, pure)
            val selection = requireNotNull(CreatedFileSelection.prepare(created))
            val files = TorrentInfo.bdecode(created.torrent).files()
            assertEquals(3, selection.choices.size)
            for (file in selection.choices) {
                assertFalse(files.padFileAt(file.index))
                assertEquals(file.path, files.filePath(file.index))
                assertEquals(file.bytes, files.fileSize(file.index))
            }
            val indices = setOf(selection.choices.last().index, selection.choices.first().index)
            val link = requireNotNull(selection.selectiveMagnet(indices))
            assertFalse(link.contains("tracker"))
            assertFalse(link.contains("Series"))
            val parsed = requireNotNull(io.github.gamesbyian.chunks.engine.LocalPeerDefinition.forLocalDraft(link))
            assertEquals(created.infoHashV2, parsed.digest)
            assertEquals((created as? TorrentMetainfoBuilder.Result)?.infoHashV1, parsed.requiredV1)
            assertEquals(indices, parsed.selected)
            assertNotNull(parsed.matchDocument(created.torrent))
            val gap = (0 until files.numFiles()).first { files.padFileAt(it) }
            assertNull(selection.selectiveMagnet(setOf(gap)))
            assertNull(selection.selectiveMagnet(emptySet()))
            assertNull(selection.selectiveMagnet(selection.choices.map { it.index }.toSet()))
            assertNull(CreatedFileSelection.prepare(TorrentMetainfoBuilder.buildForShare(input.copy(private = true), pure)))
        }
    }

    @Test fun onlyBoundedPublicV1DefinitionsOfferSelection() {
        for (input in listOf(request.copy(private = true),
            request.copy(entries = List(257) { file("entry$it") }))) {
            val result = TorrentMetainfoBuilder.build(input)
            assertTrue(result.choices.isEmpty())
            assertNull(CreatedFileSelection.prepare(result))
        }
    }
}
