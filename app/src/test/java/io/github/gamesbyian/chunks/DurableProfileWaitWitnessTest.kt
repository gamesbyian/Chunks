package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** No profile contents, ciphertext, endpoint, account or exception text enters this receipt. */
class DurableProfileWaitWitnessTest {
    @Test fun unobservedPollDiffersFromAnObservedEmptyRoster() {
        val journey = DurableProfileWaitWitness.Journey.REMOVE
        assertEquals(
            "CHUNKS_SAFE_DIAG durable-profile journey=remove lastRows=unavailable lastBackend=unavailable " +
                "lastEndpoint=unavailable rememberingAtFailure=unavailable rosterPresentAtFailure=unavailable",
            DurableProfileWaitWitness.receipt(journey, null, null, null)
        )
        assertEquals(
            "CHUNKS_SAFE_DIAG durable-profile journey=remove lastRows=0 lastBackend=0 lastEndpoint=0 " +
                "rememberingAtFailure=true rosterPresentAtFailure=true",
            DurableProfileWaitWitness.receipt(journey, DurableProfileWaitWitness.Counts(0, 0, 0), true, true)
        )
    }

    @Test fun aMissingEndpointIsDistinguishedFromDisabledRememberingOrNoRoster() {
        val journey = DurableProfileWaitWitness.Journey.STOP
        val counts = DurableProfileWaitWitness.Counts(3, 2, 0)
        assertEquals(
            "CHUNKS_SAFE_DIAG durable-profile journey=stop lastRows=3 lastBackend=2 lastEndpoint=0 " +
                "rememberingAtFailure=false rosterPresentAtFailure=false",
            DurableProfileWaitWitness.receipt(journey, counts, false, false)
        )
    }

    @Test fun addFaultReportsTheSameExactEndpointBoundaryWithoutPrivateText() {
        assertEquals(
            "CHUNKS_SAFE_DIAG durable-profile journey=add-fault lastRows=2 lastBackend=1 lastEndpoint=0 " +
                "rememberingAtFailure=true rosterPresentAtFailure=false",
            DurableProfileWaitWitness.receipt(DurableProfileWaitWitness.Journey.ADD_FAULT,
                DurableProfileWaitWitness.Counts(2, 1, 0), true, false)
        )
    }

    @Test fun receiptOnlyReportsBoundedConsistentCounts() {
        val journey = DurableProfileWaitWitness.Journey.STOP
        val counts = DurableProfileWaitWitness.Counts(999, 998, 997)
        assertTrue(DurableProfileWaitWitness.receipt(journey, counts, true, null)
            .contains("lastRows=13 lastBackend=13 lastEndpoint=13 rememberingAtFailure=true rosterPresentAtFailure=unavailable"))
        assertTrue(runCatching { DurableProfileWaitWitness.Counts(1, 2, 0) }.isFailure)
        assertTrue(runCatching { DurableProfileWaitWitness.Counts(1, 0, 1) }.isFailure)
    }
}
