package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalExclusiveRenameTest {
    @get:Rule val temp = TemporaryFolder()

    private fun single(dir: File, name: String, fill: Int, size: Int = 10): Pair<File, LocalExclusiveRename.Identity> {
        val file = File(dir, name).apply { writeBytes(ByteArray(size) { fill.toByte() }) }
        val seen = requireNotNull(LocalExclusiveRename.observe(file.toPath()))
        assertEquals(1, seen.links)
        return file to seen.identity
    }

    private fun folderOf(dir: File) = requireNotNull(LocalExclusiveRename.folder(dir.toPath()))

    private fun rename(dir: File, from: String, to: String, identity: LocalExclusiveRename.Identity,
        beforeMove: () -> Unit = {}) =
        LocalExclusiveRename.rename(dir.toPath(), folderOf(dir), from, to, identity, beforeMove)

    @Test fun aSameInodeEditAfterReservationCannotHideBehindRestoredModificationTime() {
        val dir = temp.newFolder("Season")
        val (from, identity) = single(dir, "a.mkv", 1)
        val stamp = requireNotNull(LocalRenameSource.changeTime(from.toPath()))
        val other = ByteArray(10) { 2 }
        val result = LocalExclusiveRename.rename(dir.toPath(), folderOf(dir), "a.mkv", "b.mkv", identity,
            beforeMove = {
                // Ensure a real new filesystem timestamp even on a coarse clock.
                val deadline = System.nanoTime() + 2_000_000_000L
                do {
                    from.writeBytes(other)
                    check(from.setLastModified(identity.modified))
                    check(System.nanoTime() < deadline)
                } while (LocalRenameSource.changeTime(from.toPath()) == stamp)
                assertEquals(identity, LocalExclusiveRename.observe(from.toPath())?.identity)
            }, expectedChange = stamp)
        assertTrue(result is LocalExclusiveRename.Result.Refused)
        assertArrayEquals(other, from.readBytes())
        assertFalse(File(dir, "b.mkv").exists())
    }

    @Test fun renamesOneFileInPlaceAndKeepsItsIdentity() {
        val dir = temp.newFolder("Season 1")
        val (from, identity) = single(dir, "a.mkv", 1)
        assertEquals(LocalExclusiveRename.Result.Renamed, rename(dir, "a.mkv", "b.mkv", identity))
        assertFalse(from.exists())
        assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, "b.mkv").toPath()))
        assertEquals("no reservation or other file remains", setOf("b.mkv"), dir.list()!!.toSet())
    }

    @Test fun neverReplacesAnExistingNameEvenAnEmptyOne() {
        val dir = temp.newFolder("Season 1")
        val (_, identity) = single(dir, "a.mkv", 1)
        val occupied = File(dir, "b.mkv").apply { writeBytes(ByteArray(3) { 9 }) }
        val result = rename(dir, "a.mkv", "b.mkv", identity)
        assertTrue("$result", result is LocalExclusiveRename.Result.Refused && !result.unavailable)
        assertArrayEquals(ByteArray(3) { 9 }, occupied.readBytes())
        val empty = File(dir, "c.mkv").apply { createNewFile() }
        assertTrue(rename(dir, "a.mkv", "c.mkv", identity) is LocalExclusiveRename.Result.Refused)
        assertTrue(empty.exists() && empty.length() == 0L)
        assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, "a.mkv").toPath()))
        assertEquals(setOf("a.mkv", "b.mkv", "c.mkv"), dir.list()!!.toSet())
    }

    @Test fun aChangedSharedOrMovedSourceOrFolderIsRefusedAndNothingChanges() {
        val dir = temp.newFolder("Season 1")
        val (from, identity) = single(dir, "a.mkv", 1)
        from.appendBytes(byteArrayOf(2))
        assertTrue(rename(dir, "a.mkv", "b.mkv", identity) is LocalExclusiveRename.Result.Refused)
        assertEquals(setOf("a.mkv"), dir.list()!!.toSet())
        val (_, fresh) = single(dir, "a.mkv", 1)
        Files.createLink(File(dir, "link.mkv").toPath(), from.toPath())
        assertEquals(2, LocalExclusiveRename.observe(from.toPath())!!.links)
        assertTrue("a second link is shared backing",
            rename(dir, "a.mkv", "b.mkv", fresh) is LocalExclusiveRename.Result.Refused)
        assertEquals(setOf("a.mkv", "link.mkv"), dir.list()!!.toSet())
        // A folder with another identity is not the reviewed folder.
        val other = temp.newFolder("Other")
        val (_, there) = single(other, "a.mkv", 4)
        assertTrue(LocalExclusiveRename.rename(other.toPath(), folderOf(dir), "a.mkv", "b.mkv", there)
            is LocalExclusiveRename.Result.Refused)
        assertEquals(setOf("a.mkv"), other.list()!!.toSet())
        assertNull(LocalExclusiveRename.observe(dir.toPath()))
        assertTrue(LocalExclusiveRename.absent(File(dir, "missing").toPath()))
        assertFalse(LocalExclusiveRename.absent(from.toPath()))
    }

    @Test fun aSymbolicLinkAnywhereBelowTheRootIsNotTheExactFolder() {
        val root = temp.newFolder("Place")
        val real = File(root, "Show/Season 1").apply { mkdirs() }
        val identity = folderOf(real)
        assertEquals(real.toPath(), LocalExclusiveRename.exactFolder(root.toPath(), "Show/Season 1", identity))
        val elsewhere = temp.newFolder("Elsewhere")
        File(elsewhere, "Season 1").mkdirs()
        val moved = File(root, "Show.moved")
        Files.move(File(root, "Show").toPath(), moved.toPath())
        Files.createSymbolicLink(File(root, "Show").toPath(), moved.toPath())
        assertNull("symlinked ancestor", LocalExclusiveRename.exactFolder(root.toPath(), "Show/Season 1"))
        Files.delete(File(root, "Show").toPath())
        Files.move(moved.toPath(), File(root, "Show").toPath())
        assertEquals(real.toPath(), LocalExclusiveRename.exactFolder(root.toPath(), "Show/Season 1", identity))
        assertNull("another folder at the same path",
            LocalExclusiveRename.exactFolder(root.toPath(), "Show/Season 1", folderOf(File(elsewhere, "Season 1"))))
        assertNull(LocalExclusiveRename.exactFolder(root.toPath(), "Show/../Show/Season 1"))
    }

    // Owner control: an unrelated file with the same length and mtime under the other journaled
    // name is never moved, and the desired name is not created from it.
    @Test fun settleNeverMovesAnUnrelatedFileWithTheSameLengthAndTime() {
        val dir = temp.newFolder("Season 1")
        val (original, identity) = single(dir, "kept-elsewhere.mkv", 1)
        val (unrelated, _) = single(dir, "a.mkv", 7)
        unrelated.setLastModified(original.lastModified())
        assertFalse(LocalExclusiveRename.settle(dir.toPath(), "b.mkv", "a.mkv", identity))
        assertArrayEquals(ByteArray(10) { 7 }, unrelated.readBytes())
        assertEquals(setOf("kept-elsewhere.mkv", "a.mkv"), dir.list()!!.toSet())
    }

    // Owner control: the move happens only onto the exact empty reservation this operation made.
    @Test fun aNameTakenWhileReservedIsNeverReplaced() {
        val dir = temp.newFolder("Season 1")
        val (_, identity) = single(dir, "a.mkv", 1)
        val result = rename(dir, "a.mkv", "b.mkv", identity) {
            // Another writer removes the reservation and puts its own file at the name.
            Files.delete(File(dir, "b.mkv").toPath())
            File(dir, "b.mkv").writeBytes(ByteArray(4) { 6 })
        }
        assertTrue("$result", result is LocalExclusiveRename.Result.Refused)
        assertArrayEquals(ByteArray(4) { 6 }, File(dir, "b.mkv").readBytes())
        assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, "a.mkv").toPath()))
        // Bytes written into the reservation itself are not replaced either.
        val written = rename(dir, "a.mkv", "c.mkv", identity) { File(dir, "c.mkv").appendBytes(byteArrayOf(8)) }
        assertTrue("$written", written is LocalExclusiveRename.Result.Refused)
        assertArrayEquals(byteArrayOf(8), File(dir, "c.mkv").readBytes())
        assertEquals(setOf("a.mkv", "b.mkv", "c.mkv"), dir.list()!!.toSet())
    }

    @Test fun aSourceChangedWhileReservedRemovesOnlyTheReservation() {
        val dir = temp.newFolder("Season 1")
        val (from, identity) = single(dir, "a.mkv", 1)
        val result = rename(dir, "a.mkv", "b.mkv", identity) { from.appendBytes(byteArrayOf(2)) }
        assertTrue("$result", result is LocalExclusiveRename.Result.Refused)
        assertEquals("the empty reservation is gone; the file keeps its name", setOf("a.mkv"), dir.list()!!.toSet())
        assertEquals(11L, from.length())
    }

    @Test fun settleCompletesOrReversesEveryInterruptedState() {
        for (desired in listOf("b.mkv", "a.mkv")) {
            val other = if (desired == "b.mkv") "a.mkv" else "b.mkv"
            // Nothing happened yet, or the rename already happened: the file is at one name.
            for (at in listOf("a.mkv", "b.mkv")) temp.newFolder().let { dir ->
                val (_, identity) = single(dir, at, 1)
                assertTrue(LocalExclusiveRename.settle(dir.toPath(), desired, other, identity))
                assertEquals(setOf(desired), dir.list()!!.toSet())
                assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, desired).toPath()))
            }
        }
        // Interrupted after reserving the new name: the file is still at its old name. An empty
        // file at the new name is never removed, since it cannot be proven to be the reservation.
        temp.newFolder().let { dir ->
            val (_, identity) = single(dir, "a.mkv", 1)
            File(dir, "b.mkv").createNewFile()
            assertTrue(LocalExclusiveRename.settle(dir.toPath(), "a.mkv", "b.mkv", identity))
            assertFalse("the empty name is not replaced", LocalExclusiveRename.settle(dir.toPath(), "b.mkv", "a.mkv", identity))
            assertEquals(setOf("a.mkv", "b.mkv"), dir.list()!!.toSet())
            assertEquals(0L, File(dir, "b.mkv").length())
            assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, "a.mkv").toPath()))
        }
    }

    @Test fun theJournalCarriesExactIdentityAndIsExclusiveDurableAndStrict() {
        val dir = File(temp.root, "file-renames")
        val journal = LocalRenameJournal(dir)
        val key = "a".repeat(40)
        val entry = LocalRenameJournal.Entry(3, "Show/Season 1/xé y.mkv", "Show/Season 1/z.mkv",
            LocalExclusiveRename.Identity(LocalBackingIdentity(66306L, 1234567L, 10L), 1700000000123L),
            LocalExclusiveRename.Folder(66306L, 99L))
        assertFalse(journal.present(key))
        val owned = entry.copy(owner = io.github.gamesbyian.chunks.model.TorrentIdentity(key, null))
        val several = listOf(owned, owned.copy(index = 4, from = "Show/Season 1/xé y.en.srt", to = "Show/Season 1/z.en.srt"))
        assertFalse("several files need the full owner", journal.write(key, several.map { it.copy(owner = null) }))
        assertTrue(journal.write(key, several))
        assertEquals(LocalRenameJournal.FileEntries(several, owned.owner), journal.read(key))
        val saved = File(dir, "$key.rename")
        saved.writeText(saved.readText().dropLast(4))
        assertNull(journal.read(key))
        assertTrue(journal.delete(key))
        assertTrue(journal.write(key, entry))
        assertEquals(LocalRenameJournal.FileEntries(listOf(entry), null), journal.read(key))
        assertFalse("one pending intent per transfer", journal.write(key, entry.copy(to = "Show/Season 1/w.mkv")))
        assertEquals(LocalRenameJournal.FileEntries(listOf(entry), null), journal.read(key))
        assertTrue(journal.delete(key))
        assertFalse(journal.present(key))
        File(dir, "$key.rename").writeText("chunks-file-rename-v1\n1\nYQ==\nYg==\n10\n1234\n")
        assertNull("an intent without exact identity is not guessed at", journal.read(key))
        File(dir, "$key.rename").writeText(listOf("chunks-file-rename-v2", "3", "YQ==", "Yg==", "1", "2", "10", "5",
            "1", "9", "Lg==", "").joinToString("\n"))
        assertNull("the unshipped link-and-quarantine intent is not read", journal.read(key))
        assertTrue(journal.present(key))
        assertFalse(LocalRenameJournal(dir).write("../x", entry))
    }
}
