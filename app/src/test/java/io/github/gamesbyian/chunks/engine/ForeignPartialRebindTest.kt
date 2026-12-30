package io.github.gamesbyian.chunks.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.github.gamesbyian.chunks.engine.ForeignPartialLayoutScanner as S
import io.github.gamesbyian.chunks.engine.ForeignPartialRebind as R

class ForeignPartialRebindTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun put(root: File, rel: String, text: String) { File(root, rel).also { it.parentFile.mkdirs() }.writeText(text) }
    private fun found(root: File, vararg declared: String) =
        (S.scan(root, declared.toList()) as S.Result.Found).candidates

    @Test fun cancellationRestoresEverySafeNameThroughTheLastRename() {
        for (stopAt in 0..2) {
            val root = tmp.newFolder()
            put(root, "a.part", "AAA")
            put(root, "b.part", "BBB")
            val result = R.adopt(root, found(root, "a", "b")) {
                listOf("a", "b").count { File(root, it).exists() } == stopAt
            } as R.Result.Refused
            assertTrue(result.problem.contains("cancelled"))
            assertTrue(result.rolledBack)
            assertEquals("AAA", File(root, "a.part").readText())
            assertEquals("BBB", File(root, "b.part").readText())
            assertEquals(setOf("a.part", "b.part"), root.list()!!.toSet())
        }
    }

    @Test fun lateCancellationLeavesAnOccupiedNameIntactAndReportsIncompleteRollback() {
        val root = tmp.newFolder()
        put(root, "a.part", "AAA")
        put(root, "b.part", "BBB")
        val result = R.adopt(root, found(root, "a", "b")) {
            if (File(root, "a").exists() && File(root, "b").exists()) {
                put(root, "a.part", "someone else")
                true
            } else false
        } as R.Result.Refused
        assertFalse(result.rolledBack)
        assertEquals("someone else", File(root, "a.part").readText())
        assertEquals("AAA", File(root, "a").readText())
        assertEquals("BBB", File(root, "b.part").readText())
        assertFalse(File(root, "b").exists())
    }

    @Test fun sameSizeReplacementCannotInheritReviewOrUndo() {
        val root = tmp.newFolder()
        val partial = File(root, "a.bin.part")
        partial.writeText("AAA")
        val stale = found(root, "a.bin")
        assertTrue(partial.renameTo(File(root, "original")))
        partial.writeText("BBB")
        assertTrue(R.adopt(root, stale) is R.Result.Refused)
        assertEquals("BBB", partial.readText())
        val adoption = R.adopt(root, found(root, "a.bin")) as R.Result.Adopted
        val target = File(root, "a.bin")
        assertTrue(target.renameTo(File(root, "moved")))
        target.writeText("CCC")
        assertFalse(R.undo(root, adoption.receipt))
        assertFalse(partial.exists())
        assertEquals("CCC", target.readText())
        assertEquals("BBB", File(root, "moved").readText())
        assertEquals("AAA", File(root, "original").readText())
    }

    @Test fun inPlaceEditWithRestoredModificationTimeInvalidatesUndo() {
        val root = tmp.newFolder()
        put(root, "x.part", "first")
        val receipt = (R.adopt(root, found(root, "x")) as R.Result.Adopted).receipt
        val file = File(root, "x")
        val modified = file.lastModified()
        Thread.sleep(20)
        file.writeText("later")
        assertTrue(file.setLastModified(modified))
        assertFalse(R.undo(root, receipt))
        assertEquals("later", file.readText())
        assertFalse(File(root, "x.part").exists())
    }

    @Test fun adoptRenamesPreservingBytesAndUndoRestores() {
        val root = tmp.newFolder(); put(root, "T/a.mkv.!qB", "AAA"); put(root, "T/b.mkv.part", "BB")
        val c = found(root, "T/a.mkv", "T/b.mkv")
        val r = R.adopt(root, c) as R.Result.Adopted
        assertEquals("AAA", File(root, "T/a.mkv").readText()); assertEquals("BB", File(root, "T/b.mkv").readText())
        assertFalse(File(root, "T/a.mkv.!qB").exists())
        assertTrue(R.undo(root, r.receipt))
        assertEquals("AAA", File(root, "T/a.mkv.!qB").readText()); assertFalse(File(root, "T/a.mkv").exists())
    }

    @Test fun refusesAuxiliaryAmbiguousAndStaleCandidatesWithoutChanges() {
        val root = tmp.newFolder(); put(root, "a.bin.aria2", "x")
        assertTrue(R.adopt(root, found(root, "a.bin")) is R.Result.Refused)
        put(root, "b.bin.!qB", "1"); put(root, "b.bin.part", "2")
        val both = found(root, "b.bin").filter { it.kind == S.Kind.QBITTORRENT }
        assertTrue(R.adopt(root, both) is R.Result.Refused)
        assertTrue(File(root, "b.bin.!qB").exists() && File(root, "b.bin.part").exists())
        val root2 = tmp.newFolder(); put(root2, "c.bin.part", "12")
        val stale = found(root2, "c.bin"); put(root2, "c.bin.part", "1234")
        assertTrue(R.adopt(root2, stale) is R.Result.Refused)
        assertEquals("1234", File(root2, "c.bin.part").readText())
    }

    @Test fun midwayFailureRollsBackAndNeverReplaces() {
        val root = tmp.newFolder(); put(root, "a.bin.part", "A"); put(root, "z.bin.part", "Z")
        val c = found(root, "a.bin", "z.bin")
        // Make the second rename fail by occupying its destination after the scan.
        val r = R.adopt(root, c.filter { it.declaredPath == "a.bin" } + c.filter { it.declaredPath == "z.bin" })
        assertTrue(r is R.Result.Adopted)
        val root2 = tmp.newFolder(); put(root2, "a.bin.part", "A"); put(root2, "z.bin.part", "Z")
        val c2 = found(root2, "a.bin", "z.bin")
        put(root2, "z.bin", "EXISTING")
        val bad = R.adopt(root2, c2)
        assertTrue(bad is R.Result.Refused)
        assertEquals("EXISTING", File(root2, "z.bin").readText())
        assertEquals("A", File(root2, "a.bin.part").readText()); assertFalse(File(root2, "a.bin").exists())
    }

    @Test fun staleFileLateInReviewRefusesBeforeAnyEarlierNameMoves() {
        val root = tmp.newFolder()
        put(root, "a.bin.part", "A")
        put(root, "z.bin.part", "Z")
        val reviewed = found(root, "a.bin", "z.bin")
        put(root, "z.bin.part", "external change")
        val result = R.adopt(root, reviewed) {
            assertFalse("Review the entire roster before its first write", File(root, "a.bin").exists())
            false
        } as R.Result.Refused
        assertTrue(result.rolledBack)
        assertEquals("A", File(root, "a.bin.part").readText())
        assertEquals("external change", File(root, "z.bin.part").readText())
    }

    @Test fun aBlockedReverseDoesNotPreventOtherSafeRollbacks() {
        val root = tmp.newFolder()
        put(root, "a.bin", "A"); put(root, "b.bin", "B"); put(root, "c.bin", "C")
        // Simulate an external file taking b's original name after three
        // accepted renames; the other two can still be safely restored.
        put(root, "b.bin.part", "UNRELATED")
        val base = root.toPath().toRealPath()
        val moved = listOf("a.bin", "b.bin", "c.bin").map {
            R.MovedFile("${it}.part", it, requireNotNull(R.capture(base.resolve(it))))
        }
        assertFalse(R.rollbackMovedFiles(base, moved))
        assertEquals("A", File(root, "a.bin.part").readText())
        assertFalse(File(root, "a.bin").exists())
        assertEquals("C", File(root, "c.bin.part").readText())
        assertFalse(File(root, "c.bin").exists())
        assertEquals("B", File(root, "b.bin").readText())
        assertEquals("UNRELATED", File(root, "b.bin.part").readText())
    }

    @Test fun undoPreflightsEveryOriginalBeforeTouchingAnyAdoptedFile() {
        val root = tmp.newFolder()
        put(root, "a.bin.part", "A"); put(root, "b.bin.part", "B")
        val adopted = R.adopt(root, found(root, "a.bin", "b.bin")) as R.Result.Adopted
        // Undo reverses b first; a's collision must be discovered before even
        // b is touched, preserving the entire receipt until the user resolves it.
        put(root, "a.bin.part", "UNRELATED")
        assertFalse(R.undo(root, adopted.receipt))
        assertEquals("A", File(root, "a.bin").readText())
        assertEquals("B", File(root, "b.bin").readText())
        assertFalse(File(root, "b.bin.part").exists())
        assertEquals("UNRELATED", File(root, "a.bin.part").readText())
    }

    @Test fun craftedUndoReceiptCannotEscapeTheReviewedFolder() {
        val root = tmp.newFolder("root")
        val outside = tmp.newFolder("outside")
        put(outside, "unrelated.bin", "UNRELATED")
        put(root, "a.bin.part", "A")
        val adopted = R.adopt(root, found(root, "a.bin")) as R.Result.Adopted
        val stamp = requireNotNull(R.capture(outside.toPath().resolve("unrelated.bin")))
        val receipt = R.Receipt(listOf(R.MovedFile("../outside/unrelated.bin.part", "../outside/unrelated.bin", stamp)))
        assertFalse(R.undo(root, receipt))
        assertEquals("UNRELATED", File(outside, "unrelated.bin").readText())
        assertFalse(File(outside, "unrelated.bin.part").exists())
        assertEquals("A", File(root, "a.bin").readText())
        assertTrue(R.undo(root, adopted.receipt))
        assertEquals("A", File(root, "a.bin.part").readText())
    }

    @Test fun undoRefusesWhenOriginalNameIsOccupied() {
        val root = tmp.newFolder(); put(root, "a.bin.part", "A")
        val r = R.adopt(root, found(root, "a.bin")) as R.Result.Adopted
        put(root, "a.bin.part", "NEW")
        assertFalse(R.undo(root, r.receipt))
        assertEquals("NEW", File(root, "a.bin.part").readText()); assertEquals("A", File(root, "a.bin").readText())
    }
}
