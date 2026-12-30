package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalFolderHistoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val identity = TorrentIdentity(null, "a".repeat(64))

    @Test fun interruptedRemovalAndTornCompletionAreObservationsOnly() {
        val history = LocalFolderHistory(temp.root)
        val from = temp.newFolder("Å original")
        val to = temp.newFolder("copied folder")
        val owner = LocalFolderOwner(identity, "first", to.path)
        val original = File(from, "file").apply { writeText("keep") }
        var calls = 0
        val interruption = IllegalStateException("interrupted")
        try {
            history.record(owner, LocalFolderHistory.Action.REMOVE, from, to, false, { "REMOVED 1 4" }) {
                calls++
                assertTrue(history.read(owner).single().contains("Removal unconfirmed"))
                throw interruption
            }
            fail("dispatch did not run")
        } catch (failure: IllegalStateException) {
            assertSame(interruption, failure)
        }
        temp.root.walk().single { it.extension == "log" }.appendText("REMOVED 1 4")
        val next = LocalFolderHistory(temp.root)
        repeat(2) {
            val record = next.read(owner.copy(token = "second")).single()
            assertTrue(record.contains("Removal unconfirmed"))
            assertTrue(record.contains("Earlier registration"))
            assertTrue(record.contains(from.path))
            assertTrue(record.contains(to.path))
        }
        assertEquals(1, calls)
        assertEquals("keep", original.readText())
        assertTrue(next.read(owner.copy(identity = identity.copy(v2 = "a".repeat(63) + "b"))).isEmpty())
    }

    @Test fun storageFailureBeforeDispatchAndAfterDispatchAreDifferent() {
        val parent = temp.newFile()
        val from = temp.newFolder()
        val to = temp.newFolder()
        val owner = LocalFolderOwner(identity, "first", from.path)
        var calls = 0
        fun attempt(root: File) = LocalFolderHistory(root).record(owner, LocalFolderHistory.Action.SWITCH,
            from, to, false, { error("simulate receipt failure") }) { calls++; true }
        assertFalse(attempt(parent))
        assertEquals(0, calls)
        assertTrue(attempt(temp.root))
        assertEquals(1, calls)
        assertTrue(LocalFolderHistory(temp.root).read(owner).single().contains("Folder change unconfirmed"))
    }

    @Test fun readsOneDatedRosterInNewestOrderAndCanStopBetweenRecords() {
        val from = temp.newFolder()
        val to = temp.newFolder()
        val owner = LocalFolderOwner(identity, "same", to.path)
        val history = LocalFolderHistory(temp.root)
        for (number in 1..6) {
            val old = temp.root.walk().filter { it.extension == "log" }.toSet()
            history.record(owner, LocalFolderHistory.Action.REMOVE, from, to, false, { "PARTIAL $number 10" }) { true }
            val log = temp.root.walk().single { it.extension == "log" && it !in old }
            Files.setLastModifiedTime(log.toPath(), FileTime.fromMillis(1_000L * number))
        }
        val rows = history.read(owner)
        assertEquals(6, rows.size)
        for ((index, number) in (6 downTo 1).withIndex())
            assertTrue(rows[index], "Removed $number of 10 originals." in rows[index])
        var checks = 0
        val cancelled = assertThrows(java.util.concurrent.CancellationException::class.java) {
            history.read(owner) {
                if (++checks == 9) throw java.util.concurrent.CancellationException("observer left")
            }
        }
        assertEquals("observer left", cancelled.message)
        assertEquals(rows, history.read(owner))
    }

    @Test fun reportsPartialRemovalWithoutTurningItIntoPermissionToFinish() {
        val from = temp.newFolder()
        val to = temp.newFolder()
        val owner = LocalFolderOwner(identity, "third", to.path)
        val history = LocalFolderHistory(temp.root)
        history.record(owner, LocalFolderHistory.Action.REMOVE, from, to, false, { "PARTIAL 3 7" }) { true }
        assertTrue(history.read(owner).single().contains("Removed 3 of 7 originals"))
        assertTrue(from.exists() && to.exists())
    }
}
