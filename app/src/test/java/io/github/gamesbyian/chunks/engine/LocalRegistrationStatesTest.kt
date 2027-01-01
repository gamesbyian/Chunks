package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.engine.LocalRegistrationStates.Ends
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRegistrationStatesTest {
    private val states = LocalRegistrationStates()
    private val token = states.map<String>(Ends.WITH_HANDLE, fence = true)
    private val failed = states.set(Ends.WITH_HANDLE)
    private val order = states.map<String>(Ends.WITH_JOB)
    private val backing = states.set(Ends.WITH_JOB, fence = true)
    private val indeterminate = states.set(Ends.WITH_SESSION)

    private fun fill(vararg keys: String) = keys.forEach {
        token[it] = "t"; failed += it; order[it] = "o"; backing += it; indeterminate += it
    }
    private fun held(key: String) = listOf(token.containsKey(key), key in failed, order.containsKey(key), key in backing, key in indeterminate)

    @Test fun aNewHandleEndsOnlyWhatDescribedTheOldOne() {
        fill("a", "b"); states.retireHandle("a")
        assertEquals(listOf(false, false, true, true, true), held("a"))
        assertEquals(List(5) { true }, held("b"))
    }

    @Test fun removingATransferKeepsAFenceThatOnlyARestartMayLift() {
        fill("a", "b"); states.retireJob("a")
        assertEquals(listOf(false, false, false, false, true), held("a"))
        assertEquals(List(5) { true }, held("b"))
    }

    @Test fun aClosingSessionKeepsItsFencesUntilNativeWorkStopped() {
        fill("a"); states.closing()
        assertEquals(listOf(true, false, false, true, true), held("a"))
        states.closed()
        assertEquals(List(5) { false }, held("a"))
    }

    @Test fun aReservedPathClearsOnlyItsOwnRefusal() {
        val problems = LocalStartProblems(states)
        problems.refuseRestoredPath("a", "path")
        assertEquals("path", problems["a"])
        problems.restoredPathReserved("a")
        assertNull(problems["a"])

        problems.refuseRestoredPath("a", "path")
        problems["a"] = "backing"
        problems.restoredPathReserved("a")
        assertEquals("a later reason is not cleared with the path's", "backing", problems["a"])
        problems.remove("a", "other")
        assertTrue(problems.containsKey("a"))
        problems.remove("a", "backing")
        assertFalse(problems.containsKey("a"))

        problems["a"] = "backing"
        states.retireHandle("a")
        assertNull(problems["a"])
    }
}
