package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFileLayoutsTest {
    private val states = LocalRegistrationStates()
    private val problems = LocalStartProblems(states)
    private val layouts = LocalFileLayouts(states, problems)
    private val key = "a".repeat(40)
    private val pending = LocalRetainedFileMap.Record(mapOf(0 to "moved.bin"), verified = false,
        identities = mapOf(0 to LocalBackingIdentity(1, 2, 100)), prior = "d4:abcdi0ee".toByteArray())

    @Test fun aReattachedLayoutStartsOnlyAfterItsCheckIsSaved() {
        layouts.admit(key, pending)
        layouts.holdForCheck(key)
        assertEquals(layouts.needsCheck, problems[key])
        assertNull("its files are not in doubt", layouts.problem(key))

        val promoted = layouts.stage(key, pending.promoted())
        assertEquals(layouts.savingUnconfirmed, layouts.problem(key))
        assertFalse(layouts.allSettled)
        assertSame("the committed layout stays until the save is confirmed", pending, layouts[key])

        val confirmed = layouts.stage(key, promoted.confirmed())
        assertTrue(layouts.commit(key, confirmed))
        layouts.checked(key)
        assertSame(confirmed, layouts[key])
        assertNull(problems[key])
        assertTrue(layouts.allSettled)
    }

    @Test fun filesReplacedDuringTheSaveKeepTheTransferFromStarting() {
        layouts.admit(key, pending)
        val promoted = layouts.stage(key, pending.promoted())
        layouts.commitUnresolved(key, promoted)
        assertSame(promoted, layouts[key])
        assertFalse(layouts.isUnsettled(key))
        assertEquals(layouts.filesChanged, layouts.problem(key))
        assertEquals(layouts.filesChanged, problems[key])
        // A finished check of another kind does not clear this reason.
        layouts.checked(key)
        assertTrue(layouts.waitsForFiles(key))
        layouts.resolve(key)
        assertNull(problems[key])
        assertTrue(layouts.allSettled)
    }

    @Test fun anUnconfirmedSaveHoldsTheTransferUntilTheSessionCloses() {
        layouts.admit(key, pending)
        val promoted = layouts.stage(key, pending.promoted())
        assertFalse(layouts.saveFailed(key, promoted))
        assertTrue(layouts.isIndeterminate(key))
        assertFalse(layouts.isStaged(key))
        assertFalse(layouts.commit(key, promoted))
        assertSame(pending, layouts[key])
        for (ending in listOf({ states.retireHandle(key) }, { states.retireJob(key) }, { states.closing() })) {
            ending()
            assertEquals(layouts.savingUnconfirmed, layouts.problem(key))
        }
        states.closed()
        assertTrue(layouts.allSettled)
    }

    @Test fun aLateAnswerForAnotherLayoutChangesNothing() {
        layouts.admit(key, pending)
        val first = pending.promoted()
        val second = layouts.stage(key, first.confirmed())
        assertFalse(layouts.saveFailed(key, first))
        assertFalse(layouts.commit(key, first))
        layouts.abandon(key, first)
        assertFalse(layouts.isIndeterminate(key))
        assertNull(problems[key])
        assertSame(second, layouts.staged(key))
        layouts.abandon(key, second)
        assertTrue(layouts.allSettled)
        assertSame(pending, layouts[key])
    }

    @Test fun aMovedLayoutNeedsAFreshCheckOfTheSameFiles() {
        val confirmed = pending.promoted().confirmed()
        layouts.admit(key, confirmed)
        layouts.moving(key, confirmed)
        assertTrue(layouts[key]!!.folderCheck)
        assertEquals(layouts.filesChanged, layouts.problem(key))
        layouts.forgetUnresolved(key)
        layouts.admit(key, null)
        assertNull(layouts[key])
        assertNull(layouts.problem(key))
    }
}
