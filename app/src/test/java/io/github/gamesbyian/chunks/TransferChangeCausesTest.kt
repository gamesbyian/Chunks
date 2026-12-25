package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferChangeCausesTest {
    private val minute = 60_000L
    private fun command(at: Long, kind: TransferActionKind, origin: TransferActionOrigin = TransferActionOrigin.PERSON,
                        result: TransferActionResult = TransferActionResult.VERIFIED) =
        TransferAction(at, at * minute, "t", "e", kind, origin, result)
    private fun cause(text: String, at: Long, vararg commands: TransferAction) =
        TransferChangeCauses.line(ObservedChange(at * minute, text), commands.toList()) { "${it / minute}" }

    @Test fun theNewestCommandThatDecidesTheStateIsNamedAsAGuess() {
        assertEquals("Stopped, seen 30: probably “Stop” at 20, requested by device rule.",
            cause("Stopped", 30, command(5, TransferActionKind.START), command(20, TransferActionKind.STOP, TransferActionOrigin.PHONE)))
        assertTrue(cause("No longer complete", 30, command(20, TransferActionKind.FILE_PRIORITY))!!.contains("File priorities"))
    }

    @Test fun aCommandThatCannotExplainTheChangeIsNeverBlamed() {
        val unexplained = "Stopped, seen 90: no recorded command explains it. The client itself, another app or device may have done it."
        assertEquals(unexplained, cause("Stopped", 90))
        assertEquals("a later Start undid that Stop", unexplained,
            cause("Stopped", 90, command(60, TransferActionKind.STOP), command(70, TransferActionKind.START)))
        assertEquals("too long ago", unexplained, cause("Stopped", 90, command(29, TransferActionKind.STOP)))
        assertEquals("sent after the change was seen", unexplained, cause("Stopped", 90, command(91, TransferActionKind.STOP)))
        assertEquals("refused, so nothing changed", unexplained,
            cause("Stopped", 90, command(80, TransferActionKind.STOP, result = TransferActionResult.REFUSED)))
        assertNull("finishing needs no cause", cause("Completed", 90, command(80, TransferActionKind.START)))
    }

    @Test fun onlyRealChangeWordsAreExplained() {
        for (text in listOf("Started", "Stopped", "Checking data on disk began", "No longer complete", "Error cleared")) {
            assertTrue(text, text in io.github.gamesbyian.chunks.model.TransferChangeRecord.changeLabels)
            assertTrue(cause(text, 10) != null)
        }
    }
}
