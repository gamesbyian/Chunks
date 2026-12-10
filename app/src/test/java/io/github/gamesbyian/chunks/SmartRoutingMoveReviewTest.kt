package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.routing.RoutingFallback
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartRoutingMoveReviewTest {
    private val hash = "a".repeat(40)
    private val destination = "f".repeat(64)

    @Test fun onlyVerifiedRemovalFromTheExactJobMakesTheProposedRuleAvailable() {
        var current = true
        val target = ProtocolMoveTarget(destination, "Reviewed client", ownerCurrent = { current }) {
            error("Remembering a rule cannot open the destination connection")
        }
        val owner = SmartRoutingMoveReview()
        assertNull(owner.prepare(hash, target, "Unknown", listOf("movie.mkv", "record.flac")))
        val pending = requireNotNull(owner.prepare(hash, target, "Episode", listOf("Show.S01E02.mkv")))
        assertNull(owner.proposal)
        owner.record(ClientOperationOutcome.Uncertain(hash, "Response lost"), pending)
        owner.record(ClientOperationOutcome.Verified("b".repeat(40), null), pending)
        assertNull(owner.proposal)
        current = false
        owner.record(ClientOperationOutcome.Verified(hash, null), pending)
        assertNull(owner.proposal)
        current = true
        owner.record(ClientOperationOutcome.Verified(hash, null), pending)
        assertSame(pending, owner.proposal)
        assertEquals(SmartRoutingPreview.Kind.TV, pending.kind)
        assertEquals(96, pending.confidence)
        current = false
        assertFalse(pending.stillAuthorized())
    }

    @Test fun proposalAppendsAfterExistingRulesAndDoesNotEnableRoutingOrAutomaticSelection() {
        val target = ProtocolMoveTarget(destination, "Reviewed client") { error("No connection needed") }
        val proposal = requireNotNull(SmartRoutingMoveReview().prepare(hash, target, "Movie", listOf("video.mp4")))
        assertEquals(SmartRoutingPreview.Kind.MOVIE, proposal.kind)
        val rules = listOf(SmartRoutingPreview.Rule("existing", -17, SmartRoutingPreview.Kind.MOVIE, 65, "local"))
        val prior = SmartRoutingPolicyStore.Policy(rules = rules)
        val next = proposal.withRule(prior, "new-rule")
        assertEquals(rules, next.rules.dropLast(1))
        assertEquals(RoutingFallback.Ask, next.fallback)
        assertFalse(next.enabled)
        assertFalse(next.autoSelect)
        assertEquals(-17, next.rules.last().priority)
        assertEquals(destination, next.rules.last().targetEnvironmentId)
        assertTrue(proposal.alreadySaved(next))
    }
}
