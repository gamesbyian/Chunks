package io.github.gamesbyian.chunks.seeding

import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeedingRuleApplyTest {
    private val ratio1 = SeedingPolicy(ratioGoal = BigDecimal("1"))
    private val ratio2 = SeedingPolicy(ratioGoal = BigDecimal("2"))
    private val forever = SeedingPolicy()
    private fun rule(id: String, domain: String, policy: SeedingPolicy) =
        SeedingRule(id, id.uppercase(), true, setOf(domain), null, policy, setOf("local"), knownEnvironments = setOf("local"))
    private fun facts(hash: String, host: String?) =
        SeedingController.Facts(hash, 2_000, host?.let { listOf("https://$it/announce") }, if (host == null) null else false)
    private fun frozen(policy: SeedingPolicy?, stopped: String? = null, attempt: String? = null, note: String? = null) =
        SeedingController.Assignment(policy, if (policy == null) null else SeedingResolution.Source.DEFAULT, null,
            stoppedByRule = stopped, note = note, stopAttemptedReason = attempt)

    private class MapStore(val map: MutableMap<String, SeedingController.Assignment>, val refuse: Set<String> = emptySet()) :
        SeedingController.AssignmentStore {
        override fun epoch(): Long = 1_000
        override fun setEpoch(ms: Long) = false
        override fun get(infoHash: String) = map[infoHash]
        override fun put(infoHash: String, assignment: SeedingController.Assignment): Boolean {
            if (infoHash in refuse) return false
            map[infoHash] = assignment; return true
        }
    }

    @Test fun planIncludesOnlyManagedTransfersWithDifferentLimitsThatTheRuleWouldGovern() {
        val earlier = rule("club", "club.example.org", ratio2)
        val draft = rule("new", "example.org", ratio1)
        val transfers = listOf(facts("diff", "example.org"), facts("same", "example.org"), facts("old", "example.org"),
            facts("unassigned", "example.org"), facts("taken", "club.example.org"), facts("pending", null),
            facts("other", "other.net"))
        val assignments = mapOf("diff" to frozen(ratio2), "same" to frozen(ratio1), "old" to frozen(null),
            "taken" to frozen(forever), "other" to frozen(forever))
        val plan = SeedingRuleApply.plan(draft, listOf(earlier), "local", forever, transfers) { assignments[it] }
        assertEquals(listOf("diff"), plan.changes.map { it.infoHash })
        assertEquals(mapOf(ratio2 to 1), plan.fromPolicies)
        assertTrue(SeedingRuleApply.plan(draft.copy(environments = setOf("box")), emptyList(), "local", forever,
            transfers) { assignments[it] }.changes.isEmpty())
    }

    @Test fun applyReFreezesOnlyThePolicyKeepsStopMarkersAndComparesBeforeEachWrite() {
        val draft = rule("new", "example.org", ratio1)
        val before = mapOf(
            "a" to frozen(ratio2, note = "The client did not confirm the upload limit."),
            "b" to frozen(ratio2, attempt = "Ratio 2 reached"),
            "c" to frozen(ratio2, stopped = "Ratio 2 reached"),
            "d" to frozen(ratio2), "e" to frozen(ratio2))
        val plan = SeedingRuleApply.plan(draft, emptyList(), "local", forever,
            before.keys.map { facts(it, "example.org") }) { before[it] }
        assertEquals(5, plan.changes.size)
        val map = before.toMutableMap()
        map["d"] = frozen(SeedingPolicy(ratioGoal = BigDecimal("5")))      // changed after the check
        val store = MapStore(map, refuse = setOf("e"))
        val receipt = SeedingRuleApply.apply(plan, draft, store)
        assertEquals(SeedingRuleApply.Receipt(applied = 3, changedSinceCheck = 1, notSaved = 1), receipt)
        for (hash in listOf("a", "b", "c")) {
            val now = map.getValue(hash)
            assertEquals(ratio1, now.policy)
            assertEquals(SeedingResolution.Source.RULE, now.source)
            assertEquals("new", now.ruleId)
            assertEquals(before.getValue(hash).note, now.note)
            assertEquals(before.getValue(hash).stoppedByRule, now.stoppedByRule)
            assertEquals(before.getValue(hash).stopAttemptedReason, now.stopAttemptedReason)
            assertTrue(now.reasons.last().contains("at your request"))
        }
        assertEquals(BigDecimal("5"), map.getValue("d").policy!!.ratioGoal)
        assertEquals(ratio2, map.getValue("e").policy)
    }

    @Test fun aRuleChangedSinceThePreviewAppliesToNothing() {
        val draft = rule("new", "example.org", ratio1)
        val map = mutableMapOf("a" to frozen(ratio2))
        val plan = SeedingRuleApply.plan(draft, emptyList(), "local", forever, listOf(facts("a", "example.org"))) { map[it] }
        assertEquals(SeedingRuleApply.Receipt(0, 1, 0), SeedingRuleApply.apply(plan, draft.copy(policy = ratio2), MapStore(map)))
        assertEquals(SeedingRuleApply.Receipt(0, 1, 0), SeedingRuleApply.apply(plan, null, MapStore(map)))
        assertEquals(ratio2, map.getValue("a").policy)
    }

    @Test fun anUncertainPauseIsNeverReplayedAfterApplyingAndAConfirmedStopIsNotUndone(): Unit = runBlocking {
        // Engine: every transfer is seeding and far past any ratio goal; records every Pause.
        val pauses = mutableListOf<String>()
        val engine = object : SeedingController.EnginePort {
            override suspend fun transfers() = listOf("attempted", "stopped", "fresh").map { facts(it, "example.org") }
            override suspend fun observe(infoHash: String) = SeedingObservation(1_000, 100, 10, seeding = true)
            override suspend fun uploadLimit(infoHash: String) = 0
            override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?) = true
            override suspend fun pause(infoHash: String): Boolean { pauses += infoHash; return true }
        }
        val map = mutableMapOf("attempted" to frozen(forever, attempt = "earlier"),
            "stopped" to frozen(forever, stopped = "earlier"), "fresh" to frozen(forever))
        val draft = rule("new", "example.org", ratio1)
        val plan = SeedingRuleApply.plan(draft, emptyList(), "local", forever, engine.transfers()) { map[it] }
        val store = MapStore(map)
        assertEquals(3, SeedingRuleApply.apply(plan, draft, store).applied)
        SeedingController(engine, store).tick("local", listOf(draft), forever, nowMs = 3_000)
        assertEquals("only the never-attempted transfer is paused, once", listOf("fresh"), pauses)
        assertNull(map.getValue("attempted").stoppedByRule)
    }

    @Test fun consequencesNameReducedSeedingAndTheUnchangedScope() {
        assertTrue(SeedingRuleApply.stopsSooner(forever, ratio1))
        assertTrue(SeedingRuleApply.stopsSooner(ratio2, ratio1))
        assertFalse(SeedingRuleApply.stopsSooner(ratio1, ratio2))
        assertFalse(SeedingRuleApply.stopsSooner(ratio1, forever))
        assertTrue(SeedingRuleApply.stopsSooner(ratio1.copy(maxSeedSeconds = 7_200, combine = SeedingPolicy.Combine.ALL),
            ratio1.copy(maxSeedSeconds = 7_200, combine = SeedingPolicy.Combine.ANY)))
        assertFalse(SeedingRuleApply.stopsSooner(ratio1.copy(maxSeedSeconds = 7_200, combine = SeedingPolicy.Combine.ANY),
            ratio1.copy(maxSeedSeconds = 7_200, combine = SeedingPolicy.Combine.ALL)))
        val draft = rule("new", "example.org", ratio1)
        val plan = SeedingRuleApply.plan(draft, emptyList(), "local", forever,
            listOf(facts("a", "example.org"), facts("b", "example.org"))) { frozen(ratio2) }
        assertEquals(listOf(
            "2 now: Stops seeding at ratio 2.00; no upload limit.",
            "After applying: Stops seeding at ratio 1.00; no upload limit.",
            "This can stop seeding sooner. If any of them have already reached the new stop condition, Chunks pauses " +
                "each one once at its next check on This device.",
            "Transfers already paused by a rule stay paused. Nothing is removed or deleted, and other transfers on " +
                "This device and other clients are not changed."), SeedingRuleApply.consequences(plan, "This device"))
    }
}
