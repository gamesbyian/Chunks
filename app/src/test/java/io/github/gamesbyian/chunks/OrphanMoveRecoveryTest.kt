package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.TransferMove.Direction
import io.github.gamesbyian.chunks.model.TransferMove.Observation
import io.github.gamesbyian.chunks.model.TransferMove.Stage
import org.junit.Assert.*
import org.junit.Test

/** Pure selection, not an installed source engine or file operation. */
class OrphanMoveRecoveryTest {
    private val hash = "ac".repeat(20)
    private val accountA = "a".repeat(64)
    private val accountB = "b".repeat(64)
    private fun move(
        scope: String = accountA,
        direction: Direction = Direction.LOCAL_TO_SERVER,
        stage: Stage = Stage.SOURCE_REMOVAL_UNCERTAIN
    ) = TransferMove.start(direction, hash, "Episode", scope, "seed.example",
        sourceReviewToken = if (direction == Direction.LOCAL_TO_SERVER) "native-123" else null,
        sourceDirectory = if (direction == Direction.SERVER_TO_LOCAL) "/remote/episode" else null
    ).copy(stage = stage)

    @Test fun absentCardWithSameHashOnTwoServersCanOnlyShowCurrentAccount() {
        val a = move()
        val b = move(scope = accountB)
        val otherDirection = move(direction = Direction.SERVER_TO_LOCAL)
        val awaiting = move(stage = Stage.AWAITING_TARGET)
        val eligible = OrphanMoveRecovery.candidates(
            listOf(a, b, otherDirection, awaiting),
            Direction.LOCAL_TO_SERVER, accountA
        )
        assertEquals(listOf(a), eligible)
        assertEquals(listOf(b), OrphanMoveRecovery.candidates(
            listOf(a,b), Direction.LOCAL_TO_SERVER, accountB
        ))
        assertTrue(OrphanMoveRecovery.candidates(
            listOf(a), Direction.LOCAL_TO_SERVER, "not-an-account"
        ).isEmpty())
        assertTrue(OrphanMoveRecovery.missingFrom(eligible, listOf(hash.uppercase())).isEmpty())
        assertEquals(listOf(otherDirection), OrphanMoveRecovery.candidates(
            listOf(otherDirection), Direction.SERVER_TO_LOCAL, accountA
        ))
    }

    @Test fun aCurrentSourceSharesTheReviewedHashNameAndPlace() {
        val wrong = move(direction = Direction.SERVER_TO_LOCAL).copy(sourceDirectory = "/elsewhere")
        val unchanged = move(direction = Direction.SERVER_TO_LOCAL)
        val rows = listOf(hash.uppercase() to "Other name", hash.uppercase() to unchanged.name)
        val shown = reviewedMoveRecords(listOf(wrong, unchanged), rows, { it.first }) { record, row ->
            TransferMove.sourceIdentityMatches(record, row.second, null, "/remote/episode")
        }
        assertEquals(listOf(unchanged), shown)
    }

    @Test fun onlyUnchangedUncertainJournalAndSecondFreshAbsentReadPermitLocalCleanup() {
        val expected = move()
        assertTrue(TransferMove.mayClearUncertainReminder(
            expected, expected, accountA, Observation.Absent
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            expected, expected, accountB, Observation.Absent
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            expected, null, accountA, Observation.Absent
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            expected, expected, null, Observation.Absent
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            expected, expected, accountA, Observation.Unknown
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            expected, expected, accountA, Observation.Present
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            expected, expected.copy(stage = Stage.TARGET_VERIFIED),
            accountA, Observation.Absent
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            expected.copy(stage = Stage.AWAITING_TARGET),
            expected.copy(stage = Stage.AWAITING_TARGET),
            accountA, Observation.Absent
        ))
    }

    @Test fun legacyRequestedStageRecoversBeforeReadOnlyCandidateSelection() {
        val requested = move(stage = Stage.SOURCE_REMOVAL_REQUESTED)
        val recovered = requireNotNull(TransferMove.decode(requested.encode()))
        assertEquals(Stage.SOURCE_REMOVAL_UNCERTAIN, recovered.stage)
        assertEquals(listOf(recovered), OrphanMoveRecovery.candidates(
            listOf(recovered), Direction.LOCAL_TO_SERVER, accountA
        ))
        assertFalse(TransferMove.mayClearUncertainReminder(
            recovered, recovered, accountA, Observation.Unknown
        ))
    }
}
