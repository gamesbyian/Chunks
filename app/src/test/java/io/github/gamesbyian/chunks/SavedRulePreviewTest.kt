package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.seeding.*
import org.junit.Assert.*
import org.junit.Test

class SavedRulePreviewTest {
    @Test fun oneWinnerPerJobKeepsUnknownAndConflictsSeparate() {
        val env = SeedingEnvironment("remote:box", "Box", server = true, previewOnly = true)
        val broad = SeedingRule("a", "Same", true, setOf("example.org"), policy = SeedingPolicy(),
            environments = setOf(env.id), knownEnvironments = setOf(env.id))
        val first = broad.copy(id = "b", trackerDomains = setOf("one.example.org"),
            policy = SeedingPolicy(maxSeedSeconds = 86400L), privateOnly = false)
        val elsewhere = broad.copy(id = "c", name = "Elsewhere", environments = setOf("local"))
        fun job(id: Int, host: String, privateFlag: Boolean?) = SeedingController.Facts(
            "hidden$id", 0, listOf("https://$host/announce?passkey=secret"), privateFlag)
        val snapshot = SeedingDryRunSnapshot(listOf(job(1, "one.example.org", false),
            job(2, "one.example.org", null), job(3, "two.example.org", null),
            job(4, "other.invalid", false)), listed = 7) { error("No assignment lookup") }
        val lines = savedRuleCoverage(env, listOf(elsewhere, first, broad), snapshot)
        assertTrue(lines.first().contains("4 of 7"))
        assertTrue("2. Same · 1" in lines && "3. Same · 1" in lines)
        assertTrue("No match · 1 · Unknown · 1" in lines)
        assertTrue("Transfers also matching different limits · 1" in lines)
        for (value in listOf("hidden", "secret", "example.org", "Elsewhere")) assertFalse(value in lines.joinToString())
        assertTrue("1. Same · 3" in savedRuleCoverage(env, listOf(broad, first), snapshot))
    }
}
