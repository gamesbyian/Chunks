package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalExclusiveRenameTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun renamesOneFileInPlaceAndKeepsItsIdentity() {
        val dir = temp.newFolder("Season 1")
        val from = File(dir, "a.mkv").apply { writeBytes(ByteArray(10) { 1 }) }
        val seen = requireNotNull(LocalExclusiveRename.observe(from.toPath()))
        val to = File(dir, "b.mkv")
        assertEquals(LocalExclusiveRename.Result.Renamed, LocalExclusiveRename.rename(from.toPath(), to.toPath(), seen))
        assertFalse(from.exists())
        assertEquals(seen, LocalExclusiveRename.observe(to.toPath()))
    }

    @Test fun neverReplacesAnExistingNameAndLeavesNoPlaceholder() {
        val dir = temp.newFolder("Season 1")
        val from = File(dir, "a.mkv").apply { writeBytes(ByteArray(10) { 1 }) }
        val seen = requireNotNull(LocalExclusiveRename.observe(from.toPath()))
        val occupied = File(dir, "b.mkv").apply { writeBytes(ByteArray(3) { 9 }) }
        val result = LocalExclusiveRename.rename(from.toPath(), occupied.toPath(), seen)
        assertTrue("$result", result is LocalExclusiveRename.Result.Refused)
        assertTrue(occupied.readBytes().contentEquals(ByteArray(3) { 9 }))
        assertEquals(seen, LocalExclusiveRename.observe(from.toPath()))
        // An empty occupant is someone else's file too, not a placeholder of this call.
        val empty = File(dir, "c.mkv").apply { createNewFile() }
        assertTrue(LocalExclusiveRename.rename(from.toPath(), empty.toPath(), seen) is LocalExclusiveRename.Result.Refused)
        assertTrue(empty.exists() && empty.length() == 0L)
        assertEquals(setOf("a.mkv", "b.mkv", "c.mkv"), dir.list()!!.toSet())
    }

    @Test fun aChangedOrSharedSourceIsRefusedAndNothingChanges() {
        val dir = temp.newFolder("Season 1")
        val from = File(dir, "a.mkv").apply { writeBytes(ByteArray(10) { 1 }) }
        val seen = requireNotNull(LocalExclusiveRename.observe(from.toPath()))
        from.appendBytes(byteArrayOf(2))
        assertTrue(LocalExclusiveRename.rename(from.toPath(), File(dir, "b.mkv").toPath(), seen)
            is LocalExclusiveRename.Result.Refused)
        assertEquals(setOf("a.mkv"), dir.list()!!.toSet())
        Files.createLink(File(dir, "link.mkv").toPath(), from.toPath())
        assertNull("a second link is shared backing", LocalExclusiveRename.observe(from.toPath()))
        assertNull(LocalExclusiveRename.observe(dir.toPath()))
        assertFalse(LocalExclusiveRename.absent(from.toPath()))
        assertTrue(LocalExclusiveRename.absent(File(dir, "missing").toPath()))
    }

    @Test fun theJournalIsExclusiveDurableAndStrict() {
        val dir = File(temp.root, "file-renames")
        val journal = LocalRenameJournal(dir)
        val key = "a".repeat(40)
        val entry = LocalRenameJournal.Entry(3, "Show/Season 1/xé y.mkv", "Show/Season 1/z.mkv", 10, 1234)
        assertFalse(journal.present(key))
        assertTrue(journal.write(key, entry))
        assertEquals(entry, journal.read(key))
        assertFalse("one pending intent per transfer", journal.write(key, entry.copy(to = "Show/Season 1/w.mkv")))
        assertEquals(entry, journal.read(key))
        assertTrue(journal.delete(key))
        assertFalse(journal.present(key))
        File(dir, "$key.rename").writeText("chunks-file-rename-v1\n1\n\n\n1\n1\n")
        assertNull("a damaged intent is not guessed at", journal.read(key))
        assertTrue(journal.present(key))
        assertFalse(LocalRenameJournal(dir).write("../x", entry))
    }
}
