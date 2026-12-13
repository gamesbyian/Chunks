package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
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
