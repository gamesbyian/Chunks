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

    private val quarantine = LocalExclusiveRename.quarantineName("a".repeat(40), 3)

    private fun single(dir: File, name: String, fill: Int, size: Int = 10): Pair<File, LocalExclusiveRename.Identity> {
        val file = File(dir, name).apply { writeBytes(ByteArray(size) { fill.toByte() }) }
        val seen = requireNotNull(LocalExclusiveRename.observe(file.toPath()))
        assertEquals(1, seen.links)
        return file to seen.identity
    }

    private fun folderOf(dir: File) = requireNotNull(LocalExclusiveRename.folder(dir.toPath()))

    private fun rename(dir: File, from: String, to: String, identity: LocalExclusiveRename.Identity) =
        LocalExclusiveRename.rename(dir.toPath(), folderOf(dir), from, to, identity, quarantine)

    @Test fun renamesOneFileInPlaceAndKeepsItsIdentity() {
        val dir = temp.newFolder("Season 1")
        val (from, identity) = single(dir, "a.mkv", 1)
        assertEquals(LocalExclusiveRename.Result.Renamed, rename(dir, "a.mkv", "b.mkv", identity))
        assertFalse(from.exists())
        assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, "b.mkv").toPath()))
        assertEquals("no quarantine or other file remains", setOf("b.mkv"), dir.list()!!.toSet())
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
        assertTrue(LocalExclusiveRename.rename(other.toPath(), folderOf(dir), "a.mkv", "b.mkv", there, quarantine)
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
        assertFalse(LocalExclusiveRename.settle(dir.toPath(), "b.mkv", "a.mkv", identity, quarantine))
        assertArrayEquals(ByteArray(10) { 7 }, unrelated.readBytes())
        assertEquals(setOf("kept-elsewhere.mkv", "a.mkv"), dir.list()!!.toSet())
    }

    @Test fun settleCompletesOrReversesEveryInterruptedState() {
        for (desired in listOf("b.mkv", "a.mkv")) {
            val other = if (desired == "b.mkv") "a.mkv" else "b.mkv"
            // Linked: both names hold the file.
            temp.newFolder().let { dir ->
                val (from, identity) = single(dir, "a.mkv", 1)
                Files.createLink(File(dir, "b.mkv").toPath(), from.toPath())
                assertTrue(LocalExclusiveRename.settle(dir.toPath(), desired, other, identity, quarantine))
                assertEquals(setOf(desired), dir.list()!!.toSet())
                assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, desired).toPath()))
            }
            // Quarantined: the old name was already moved into the quarantine folder.
            temp.newFolder().let { dir ->
                val (from, identity) = single(dir, "a.mkv", 1)
                Files.createLink(File(dir, "b.mkv").toPath(), from.toPath())
                File(dir, quarantine).mkdir()
                Files.move(from.toPath(), File(dir, "$quarantine/${slotName("a.mkv")}").toPath())
                assertTrue(LocalExclusiveRename.settle(dir.toPath(), desired, other, identity, quarantine))
                assertEquals(setOf(desired), dir.list()!!.toSet())
                assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, desired).toPath()))
            }
            // Nothing happened yet.
            temp.newFolder().let { dir ->
                val (_, identity) = single(dir, "a.mkv", 1)
                assertTrue(LocalExclusiveRename.settle(dir.toPath(), desired, other, identity, quarantine))
                assertEquals(setOf(desired), dir.list()!!.toSet())
            }
        }
    }

    @Test fun aDifferentFileFoundInQuarantineIsGivenItsNameBack() {
        val dir = temp.newFolder("Season 1")
        val (from, identity) = single(dir, "a.mkv", 1)
        Files.createLink(File(dir, "b.mkv").toPath(), from.toPath())
        // As if another file took the old name just before that name was moved into quarantine.
        Files.delete(from.toPath())
        val (stranger, strangerIdentity) = single(dir, "a.mkv", 5)
        File(dir, quarantine).mkdir()
        Files.move(stranger.toPath(), File(dir, "$quarantine/${slotName("a.mkv")}").toPath())
        assertFalse(LocalExclusiveRename.settle(dir.toPath(), "b.mkv", "a.mkv", identity, quarantine))
        assertEquals(LocalExclusiveRename.Observed(strangerIdentity, 1), LocalExclusiveRename.observe(File(dir, "a.mkv").toPath()))
        assertArrayEquals(ByteArray(10) { 5 }, File(dir, "a.mkv").readBytes())
        assertEquals(LocalExclusiveRename.Observed(identity, 1), LocalExclusiveRename.observe(File(dir, "b.mkv").toPath()))
    }

    private fun slotName(name: String) = "link-" + java.security.MessageDigest.getInstance("SHA-256")
        .digest(name.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    @Test fun theJournalCarriesExactIdentityAndIsExclusiveDurableAndStrict() {
        val dir = File(temp.root, "file-renames")
        val journal = LocalRenameJournal(dir)
        val key = "a".repeat(40)
        val entry = LocalRenameJournal.Entry(3, "Show/Season 1/xé y.mkv", "Show/Season 1/z.mkv",
            LocalExclusiveRename.Identity(LocalBackingIdentity(66306L, 1234567L, 10L), 1700000000123L),
            LocalExclusiveRename.Folder(66306L, 99L), quarantine)
        assertFalse(journal.present(key))
        assertTrue(journal.write(key, entry))
        assertEquals(entry, journal.read(key))
        assertFalse("one pending intent per transfer", journal.write(key, entry.copy(to = "Show/Season 1/w.mkv")))
        assertEquals(entry, journal.read(key))
        assertTrue(journal.delete(key))
        assertFalse(journal.present(key))
        File(dir, "$key.rename").writeText("chunks-file-rename-v1\n1\nYQ==\nYg==\n10\n1234\n")
        assertNull("an intent without exact identity is not guessed at", journal.read(key))
        assertTrue(journal.present(key))
        assertFalse(LocalRenameJournal(dir).write("../x", entry))
    }
}
