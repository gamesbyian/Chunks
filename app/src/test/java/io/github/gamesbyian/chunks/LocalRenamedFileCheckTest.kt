package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalRenamedFileCheckTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun aStoppedJobsLaterFileUsesItsOwnHashesAndExcludesFilesThatShareRealBytes() {
        DesktopLibtorrent.ensureLoaded()
        val members = linkedMapOf("first" to ByteArray(17_777) { it.toByte() },
            "shared" to ByteArray(14_991) { (it * 3).toByte() },
            "episode" to ByteArray(18_017) { (it * 17).toByte() })
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Series",
            members.map { (path, bytes) ->
                TorrentMetainfoBuilder.Entry(listOf(path), bytes.size.toLong()) { bytes.inputStream() }
            }, pieceLength = 16_384))
        val place = temp.newFolder("place")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val hash = (engine.addStoppedChecked(torrent.torrent, place) as LocalAddResult.AddedStopped).status.infoHash
            val port = EngineLocalDetailsPort(engine)
            val review = requireNotNull(LocalRenamedFileCheck.capture(port, hash)).single()
            assertEquals("Series/episode", review.window.path)
            assertEquals(2, review.window.firstPiece)
            assertEquals(4, review.window.endPiece)
            assertTrue(review.current(port))
            val bytes = members.getValue("episode")
            fun verify(input: ByteArray) = LocalRenamedFileCheck.verify(input.inputStream(), review.window,
                review.pieceLength, review.pieceHashes, sha256(input), ByteArray(4_093)) { false }
            assertEquals(LocalCrossSeedComparison.Verification.MATCH, verify(bytes))
            val corrupt = bytes.copyOf().apply { this[lastIndex] = this[lastIndex].inc() }
            assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, verify(corrupt))
            assertTrue(port.status(hash)!!.stopped)
            assertFalse(place.resolve("Series").exists())
        }
    }

    @Test fun onlyDeclaredZerosCanFillBothEdgesOfTheSelectedFilesPieces() {
        val pieceLength = 16_384L
        val files = listOf(TorrentMetainfoFile("Series/first", pieceLength, false),
            TorrentMetainfoFile("Series/prefix", 2_000, true),
            TorrentMetainfoFile("Series/selected", 16_777, false),
            TorrentMetainfoFile("Series/suffix", 13_991, true),
            TorrentMetainfoFile("Series/last", 93, false))
        fun windows(layout: List<TorrentMetainfoFile>) = LocalRenamedFileCheck.windows(
            TorrentMetainfoPreview("Series", "a".repeat(40), layout.size,
                layout.sumOf { it.sizeBytes }, pieceLength, files = layout))
        val selected = windows(files).single { it.index == 2 }
        assertEquals(2_000L, selected.prefixZeros)
        assertEquals(13_991L, selected.suffixZeros)
        assertEquals(1, selected.firstPiece)
        assertEquals(3, selected.endPiece)
        val content = ByteArray(selected.length.toInt()) { (it * 13).toByte() }
        val pieces = ByteArray(selected.prefixZeros.toInt()) + content + ByteArray(selected.suffixZeros.toInt())
        val sha1 = MessageDigest.getInstance("SHA-1")
        val hashes = sha1.digest(pieces.copyOfRange(0, pieceLength.toInt())) +
            sha1.digest(pieces.copyOfRange(pieceLength.toInt(), pieces.size))
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, LocalRenamedFileCheck.verify(
            content.inputStream(), selected, pieceLength.toInt(), hashes, sha256(content), ByteArray(4_093)) { false })
        for (edge in listOf(1, 3)) {
            val withRealSibling = files.mapIndexed { index, row ->
                if (index == edge) row.copy(padding = false) else row
            }
            assertFalse(windows(withRealSibling).any { it.index == selected.index })
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
