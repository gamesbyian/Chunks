package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class LocalLibraryCopySelectionTest {
    private fun file(index: Int, complete: Boolean = true, wanted: Boolean = true) =
        LocalTransferFile(index, "Series/file-$index.bin", 128L,
            if (complete) 128L else 64L, wanted)

    @Test fun pinnedCopyProvesSelectedPayloadOrdinalsAgainstPureAndHybridDefinitions() {
        val root = File("/owned")
        val data = listOf(ByteArray(33_000) { 3 }, ByteArray(65_537) { (it % 239).toByte() })
        for (hybrid in listOf(false, true)) {
            val entries = data.mapIndexed { i, bytes ->
                TorrentMetainfoBuilder.Entry(listOf("$i.bin"), bytes.size.toLong()) { bytes.inputStream() }
            }
            val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(
                "Series", entries, pieceLength = 32_768, hybrid = hybrid), v2Only = !hybrid).torrent
            val definition = TorrentMetainfoReader.inspectV2(bytes)
            val roster = definition.files.mapIndexed { i, member ->
                LocalTransferFile(i * 2, definition.declaredBackingPath(member), member.length, member.length, i == 1)
            }
            fun bind(input: ByteArray) = requireNotNull(LocalLibraryPieceProof.bind(
                input, TorrentMetainfoReader.inspectV2(input).identity, root, roster))
            val proof = bind(bytes)
            assertNull(LocalLibraryPieceProof.bind(bytes, definition.identity, root, roster.reversed()))
            val source = File(root, roster.last().path)
            fun verify(plan: LocalLibraryPieceProof, content: ByteArray, cancelled: Boolean = false) {
                val sha = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
                plan.verify(source, content.size.toLong(), sha, { cancelled }) { offset, block, count ->
                    content.copyInto(block, 0, offset.toInt(), offset.toInt() + count)
                }
            }
            verify(proof, data.last())
            val changed = data.last().copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            assertThrows(IOException::class.java) { verify(proof, changed) }
            assertThrows(IOException::class.java) { verify(proof, data.last(), true) }
            if (hybrid) {
                // Alter only the last v1 signature. Every Merkle root and all file bytes still match.
                val encoded = bytes.toString(Charsets.ISO_8859_1)
                val marker = "6:pieces100:"
                val start = encoded.indexOf(marker)
                check(start >= 0)
                val bad = bytes.copyOf()
                val index = start + marker.length + 99
                bad[index] = (bad[index].toInt() xor 1).toByte()
                assertThrows(IOException::class.java) { verify(bind(bad), data.last()) }
            }
        }
    }

    @Test fun refusesAnExtraRowRatherThanPublishingOnlyTheFirstTenThousand() {
        val inventory = (0 until LocalLibraryCopySelection.PROBE_LIMIT).map(::file)
        assertNull(LocalLibraryCopySelection.completeWanted(inventory))
    }

    @Test fun acceptsExactlyTheBoundWhenEveryWantedFileIsFinished() {
        val inventory = (0 until LocalLibraryCopySelection.MAX_FILES).map(::file)
        val wanted = LocalLibraryCopySelection.completeWanted(inventory)
        assertNotNull(wanted)
        assertEquals(LocalLibraryCopySelection.MAX_FILES, wanted!!.size)
    }

    @Test fun selectedIncompleteFilesBlockCopyButUnselectedFilesDoNot() {
        assertNull(LocalLibraryCopySelection.completeWanted(
            listOf(file(0), file(1, complete = false))))
        val wanted = LocalLibraryCopySelection.completeWanted(
            listOf(file(0), file(1, complete = false, wanted = false)))
        assertEquals(listOf(0), wanted!!.map { it.index })
    }

    @Test fun independentCopyReviewRejectsUnrepresentableSum() {
        val source = File("not-opened")
        try {
            LocalLibraryCopySource(source, listOf(
                LibraryCopyFile(File(source, "one"), "one", Long.MAX_VALUE),
                LibraryCopyFile(File(source, "two"), "two", 1L)
            ))
            fail("An overflowing copy total cannot be shown in the review")
        } catch (_: IllegalArgumentException) {
            // Fail closed before the chooser or destination creation.
        }
    }

    @Test fun skipPreservesReviewedOrderAndRejectsMissingOrAmbiguousNames() {
        val root = File("not-opened")
        val files = listOf("c.txt", "a.bin", "b.json").mapIndexed { index, name ->
            LibraryCopyFile(File(root, name), name, index + 1L)
        }
        val source = LocalLibraryCopySource(root, files)
        val selected = requireNotNull(source.excluding(setOf("a.bin")))
        assertEquals(root, selected.sourceRoot)
        assertEquals(listOf(files.first(), files.last()), selected.files)
        assertEquals(4L, selected.bytes)
        assertEquals(files, source.excluding(emptySet())?.files)
        assertEquals(listOf(files.last()), source.excluding(setOf("a.bin", "c.txt"))?.files)
        assertNull(source.excluding(setOf("A.bin")))
        assertNull(source.excluding(files.map { it.outputPath }.toSet()))
        assertNull(LocalLibraryCopySource(root, files + files.first()).excluding(setOf("c.txt")))
    }

    @Test fun emptyOrAllSkippedSelectionCannotBePublished() {
        assertNull(LocalLibraryCopySelection.completeWanted(emptyList()))
        assertNull(LocalLibraryCopySelection.completeWanted(listOf(file(0, wanted = false))))
    }
}
