package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import java.io.File
import org.junit.Assert.fail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class LocalLibraryCopySelectionTest {
    private fun file(index: Int, complete: Boolean = true, wanted: Boolean = true) =
        LocalTransferFile(index, "Series/file-$index.bin", 128L,
            if (complete) 128L else 64L, wanted)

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
