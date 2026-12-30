package io.github.gamesbyian.chunks.seeding

import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SeedingRuleDryRunTest {
    private val ratio1 = SeedingPolicy(ratioGoal = BigDecimal("1"))
    private val ratio2 = SeedingPolicy(ratioGoal = BigDecimal("2"))
    private fun rule(id: String, domain: String, policy: SeedingPolicy, privateOnly: Boolean? = null, envs: Set<String> = setOf("local")) =
        SeedingRule(id, id.uppercase(), true, setOf(domain), privateOnly, policy, envs, knownEnvironments = setOf("local", "box"))
    private fun facts(hash: String, host: String?, private: Boolean? = false) =
        SeedingController.Facts(hash, 2_000, host?.let { listOf("https://$it/announce?passkey=secret") }, private)

    @Test fun classifiesEachCurrentTransferAgainstTheSavedOrderWithoutChangingAnything() {
        val club = rule("club", "club.example", ratio2)
        val draft = rule("new", "example.org", ratio1)
        val transfers = listOf(
            facts("a", "tracker.example.org"),           // frozen with other limits
            facts("b", "example.org"),                   // frozen with the same limits
            facts("c", "example.org"),                   // before rules were on
            facts("d", "example.org"),                   // no assignment yet
            facts("e", null, null),                      // metadata pending
            facts("f", "other.net"),                     // does not match
            facts("g", "badexample.org"))                // look-alike, does not match
        val frozen = mapOf(
            "a" to SeedingController.Assignment(ratio2, SeedingResolution.Source.DEFAULT, null),
            "b" to SeedingController.Assignment(ratio1, SeedingResolution.Source.RULE, "new"),
            "c" to SeedingController.Assignment(null, null, null))
        val r = SeedingRuleDryRun.evaluate(draft, listOf(club), "local", SeedingPolicy(), transfers) { frozen[it] }
        assertEquals(SeedingRuleDryRun.Result(7, 1, 4, 4, 1, 1, 1, 1, emptyMap()), r)
        val text = SeedingRuleDryRun.describe(r, "This device").joinToString("\n")
        assertEquals("""
            Checked 7 transfers on This device now.
            4 transfers match this rule.
            This rule would apply to 4 if they were added after saving: 1 currently has different limits; 1 already has these limits; 1 was added before seeding rules were on, so Chunks doesn't manage it; 1 has no limits recorded yet.
            1 transfer is still fetching tracker details, so it can't be checked yet.
            Nothing was changed. Existing transfers keep the limits they were given.
        """.trimIndent(), text)
        assertTrue("no URL or passkey in the summary", "passkey" !in text && "https" !in text)
    }

    @Test fun anEarlierSavedRuleTakesMatchesAndAnEditedRuleKeepsItsPlace() {
        val broad = rule("broad", "example.org", ratio2)
        val draftNew = rule("new", "tracker.example.org", ratio1)
        val t = listOf(facts("a", "tracker.example.org"), facts("b", "tracker.example.org"))
        val appended = SeedingRuleDryRun.evaluate(draftNew, listOf(broad), "local", SeedingPolicy(), t) { null }
        assertEquals(mapOf("BROAD" to 2), appended.takenBy)
        assertEquals(0, appended.wouldApply)
        assertTrue(SeedingRuleDryRun.describe(appended, "This device")
            .contains("“BROAD” is earlier in your saved order, so it would apply to 2 of them instead."))
        // Editing a rule that is already first keeps it first, exactly as Save does.
        val edited = rule("new", "tracker.example.org", SeedingPolicy(ratioGoal = BigDecimal("3")))
        val saved = listOf(draftNew, broad)
        assertEquals(listOf(edited, broad), edited.inSavedOrder(saved))
        assertEquals(2, SeedingRuleDryRun.evaluate(edited, saved, "local", SeedingPolicy(), t) { null }.wouldApply)
    }

    @Test fun draftAndSavedOrderShareOneTrackerObservationForEachTransfer() {
        var reads = 0
        val urls = object : AbstractList<String>() {
            override val size = 3
            override fun get(index: Int): String {
                reads++
                return "https://tracker$index.example.org/announce"
            }
        }
        val winner = rule("broad", "example.org", ratio2)
        val draft = rule("draft", "example.org", ratio1)
        val t = listOf(SeedingController.Facts("a", 2_000, urls, false))
        val summary = SeedingRuleDryRun.evaluate(draft, listOf(winner), "local", SeedingPolicy(), t) { null }
        assertEquals(mapOf(winner.name to 1), summary.takenBy)
        assertEquals(urls.size, reads)
    }

    @Test fun anUnknownPrivateFlagIsPendingAndOtherEnvironmentsAreNeverChecked() {
        val privateOnly = rule("p", "example.org", ratio1, privateOnly = true)
        val r = SeedingRuleDryRun.evaluate(privateOnly, emptyList(), "local", SeedingPolicy(),
            listOf(facts("a", "example.org", null), facts("b", "example.org", false), facts("c", "example.org", true))) { null }
        assertEquals(1, r.pending); assertEquals(1, r.matching)
        val boxOnly = rule("x", "example.org", ratio1, envs = setOf("box"))
        val none = SeedingRuleDryRun.evaluate(boxOnly, emptyList(), "local", SeedingPolicy(), listOf(facts("a", "example.org"))) { null }
        assertEquals(0, none.matching)
        assertEquals("None of them match this rule.", SeedingRuleDryRun.describe(none, "This device")[1])
    }
}
