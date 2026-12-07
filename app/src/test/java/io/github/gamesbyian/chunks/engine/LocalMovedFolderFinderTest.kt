package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder.Entry
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder.Result
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalMovedFolderFinderTest {
    @get:Rule val temp = TemporaryFolder()
    private val entries = listOf(Entry("Album/01.flac", 10), Entry("Album/02.flac", 20))

    private fun write(root: File, path: String, size: Int) =
        File(root, path).apply { parentFile.mkdirs(); writeBytes(ByteArray(size)) }

    @Test fun filesStillAtTheOriginalFolderAreNotAMovedFolder() {
        val places = temp.newFolder("places")
        write(places, "Album/02.flac", 20)
        write(places, "Copy/Album/01.flac", 10)
        assertEquals(Result.NotMoved(1, 2), LocalMovedFolderFinder.find(places, entries, listOf(places)))
    }

    @Test fun partialAndCompleteMovesAreFoundButLargerOrWrongKindFilesAreNot() {
        val places = temp.newFolder("places")
        val original = File(places, "gone")
        write(places, "A/Album/01.flac", 10)                       // one of two present, complete
        write(places, "B/Album/01.flac", 5); write(places, "B/Album/02.flac", 20) // partial + complete
        write(places, "C/Album/01.flac", 11)                       // larger than expected
        File(places, "D/Album/01.flac").mkdirs()                    // a folder where a file is expected
        val found = LocalMovedFolderFinder.find(original, entries, listOf(places)) as Result.Found
        assertEquals(listOf("B", "A"), found.candidates.map { it.saveFolder.name })
        assertEquals(1, found.candidates.first().complete)
        assertEquals(2, found.candidates.first().present)
    }

    @Test fun nothingOutsideTheSearchedPlacesIsReachedThroughALink() {
        val places = temp.newFolder("places")
        val outside = temp.newFolder("outside")
        write(outside, "Album/01.flac", 10)
        Files.createSymbolicLink(File(places, "link").toPath(), outside.toPath())
        assertTrue(LocalMovedFolderFinder.find(File(places, "gone"), entries, listOf(places)) is Result.NoneFound)
        // A file that is itself a link out of the folder disqualifies the candidate.
        write(outside, "secret.flac", 10)
        File(places, "E/Album").mkdirs()
        Files.createSymbolicLink(File(places, "E/Album/01.flac").toPath(), File(outside, "secret.flac").toPath())
        assertEquals(null, LocalMovedFolderFinder.evaluate(File(places, "E"), entries))
    }

    @Test fun theSearchIsBoundedAndCancellable() {
        val places = temp.newFolder("places")
        var deep = places
        repeat(LocalMovedFolderFinder.MAX_DEPTH + 2) { deep = File(deep, "d$it") }
        write(deep, "Album/01.flac", 10)
        assertTrue(LocalMovedFolderFinder.find(File(places, "gone"), entries, listOf(places)) is Result.NoneFound)
        assertTrue(LocalMovedFolderFinder.find(File(places, "gone"), entries, listOf(places)) { true } is Result.Unknown)
    }

    @Test fun aFlatDirectoryWithOnlyFilesConsumesTheListingBudgetAndObservesCancellation() {
        val places = temp.newFolder("flat-place")
        val original = File(places, "gone")
        repeat(12) { write(places, "unrelated-$it", 0) }
        assertEquals(Result.NoneFound(truncated = true),
            LocalMovedFolderFinder.find(original, entries, listOf(places), maxListedEntries = 4))
        assertEquals(Result.NoneFound(truncated = false),
            LocalMovedFolderFinder.find(original, entries, listOf(places), maxListedEntries = 20))
        var polls = 0
        assertEquals(Result.Unknown("Search stopped"),
            LocalMovedFolderFinder.find(original, entries, listOf(places)) { ++polls == 5 })
    }
}
