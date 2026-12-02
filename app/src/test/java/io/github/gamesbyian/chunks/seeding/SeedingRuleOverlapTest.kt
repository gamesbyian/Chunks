package io.github.gamesbyian.chunks.seeding

import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** MF31 Try a change for rule edits: saved-order overlaps, pure over the rules themselves. */
class SeedingRuleOverlapTest {
    private val ratio2 = SeedingPolicy(ratioGoal = BigDecimal("2"))
    private val ratio1 = SeedingPolicy(ratioGoal = BigDecimal("1"))
    private fun rule(id: String, domains: Set<String>, policy: SeedingPolicy, envs: Set<String> = setOf("local"),
        private: Boolean? = null, future: Boolean = false) =
        SeedingRule(id, id.uppercase(), true, domains, private, policy, envs, future, setOf("local", "box"))

    @Test fun anEarlierRuleWinsAndALaterOneLosesOnlyWhereTrackersAndClientsOverlap() {
        val earlier = rule("a", setOf("example.org"), ratio2)
        val later = rule("c", setOf("tracker.example.org", "other.net"), SeedingPolicy(), setOf("local", "box"))
        val draft = rule("b", setOf("tracker.example.org"), ratio1)
        val saved = listOf(earlier, draft, later)
        val overlaps = SeedingRuleOverlap.preview(draft, saved, listOf("local", "box"))
        assertEquals(listOf(
            SeedingRuleOverlap.Overlap("A", otherWins = true, listOf("tracker.example.org"), listOf("local"), false),
            SeedingRuleOverlap.Overlap("C", otherWins = false, listOf("tracker.example.org"), listOf("local"), false)),
            overlaps)
    }

    @Test fun aNewDraftIsAppendedSoEverySavedOverlapWins() {
        val saved = listOf(rule("a", setOf("example.org"), ratio2))
        val draft = rule("new", setOf("example.org"), ratio1)
        assertTrue(SeedingRuleOverlap.preview(draft, saved, listOf("local")).single().otherWins)
    }

    @Test fun sameLimitsDisjointFlagsDisjointClientsAndLookalikeDomainsAreNotOverlaps() {
        val draft = rule("d", setOf("example.org"), ratio1, private = true)
        val saved = listOf(
            rule("same", setOf("example.org"), ratio1),
            rule("public", setOf("example.org"), ratio2, private = false),
            rule("elsewhere", setOf("example.org"), ratio2, envs = setOf("box")),
            rule("lookalike", setOf("badexample.org", "example.org.evil"), ratio2))
        assertEquals(emptyList<SeedingRuleOverlap.Overlap>(), SeedingRuleOverlap.preview(draft, saved, listOf("local", "box")))
    }

    @Test fun clientsAddedLaterAreAnOverlapOnlyWhenBothRulesIncludeThem() {
        val draft = rule("d", setOf("example.org"), ratio1, envs = setOf("box"), future = true)
        val both = rule("both", setOf("example.org"), ratio2, envs = setOf("local"), future = true)
        val only = rule("only", setOf("example.org"), ratio2, envs = setOf("local"))
        val overlaps = SeedingRuleOverlap.preview(draft, listOf(both, only), listOf("local", "box"))
        assertEquals(listOf(SeedingRuleOverlap.Overlap("BOTH", true, listOf("example.org"), emptyList(), true)), overlaps)
    }
}
