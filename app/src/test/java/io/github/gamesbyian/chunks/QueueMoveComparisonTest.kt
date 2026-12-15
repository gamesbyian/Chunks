package io.github.gamesbyian.chunks

import org.junit.Assert.*
import org.junit.Test

class QueueMoveComparisonTest {
    private val owner = Any()
    private fun ticket() = ProtocolOperationReceiptOwner.Ticket(
        ProtocolOperationReceiptOwner.Key("private-account", "a".repeat(40)), "generation",
        ProtocolOperationKind.QUEUE_ORDER, 1L)

    @Test fun aMatchIsOnlyAnObservationAndIncludesAllBystanders() {
        val receipt = ticket()
        val before = listOf("private-a", "private-b", "private-c")
        val expected = listOf("private-c", "private-a", "private-b")
        val comparison = QueueMoveComparison(receipt, owner, "instance", before, expected, 3, 1)
        fun report(rows: List<String>) = queueRecoveryNotice(
            comparison.describe(receipt, owner, "instance", rows), true)
        assertTrue("matches the requested" in report(expected))
        assertTrue("remains unverified" in report(expected))
        assertTrue("original order" in report(before))
        assertTrue("differ from both" in report(before.reversed()))
        assertFalse("private" in report(expected) + comparison)
        assertTrue("could not be cleared" in queueRecoveryNotice(null, false))
    }

    @Test fun staleTicketsOtherOwnersAndRestartCannotClaimAMatch() {
        val receipt = ticket()
        val comparison = QueueMoveComparison(receipt, owner, "one", "old", "new", 1, 2)
        assertNull(comparison.describe(ticket(), owner, "one", "new"))
        assertNull(comparison.describe(receipt, Any(), "one", "new"))
        assertTrue("session changed" in requireNotNull(comparison.describe(receipt, owner, "two", "new")))
    }
}
