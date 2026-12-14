package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleDryRun
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReportedRuleHostsTest {
    @Test fun ariaTiersKeepOnlyHostsAndRefuseIncompleteLists() {
        val tiers = JSONArray().put(JSONArray().put("https://A.example/secret/key?private=true"))
            .put(JSONArray().put("udp://b.example:80/announce").put("https://a.example/announce"))
        assertEquals(listOf("a.example", "b.example"), ReportedRuleHosts.aria(tiers))
        assertNull(ReportedRuleHosts.aria(tiers.put(JSONArray().put("https://user:secret@a.example/"))))
        assertNull(ReportedRuleHosts.aria(JSONArray()))
        assertNull(ReportedRuleHosts.aria(JSONArray().put(JSONArray(List(65) { "https://a.example/" }))))
    }

    @Test fun publicMagnetExcludesMirrorsAndUnavailableIsUnknown() {
        val link = "magnet:?xt=urn:btih:${"1".repeat(40)}&dn=t&ws=https%3A%2F%2Fmirror.example%2F"
        assertNull(ReportedRuleHosts.bigly(link))
        assertEquals(listOf("a.example"), ReportedRuleHosts.bigly(link + "&tr=https%3A%2F%2Fa.example%2Fsecret"))
        assertNull(ReportedRuleHosts.bigly(link + "&tr=https%3A%2F%2Fu%40a.example%2Fsecret"))
    }

    @Test fun unreportedPrivacyCannotMatchEitherPrivateOrPublicRules() {
        val policy = SeedingPolicy()
        val rule = SeedingRule("test", "Test", true, setOf("a.example"), policy = policy, environments = setOf("client"))
        val facts = SeedingController.Facts("a".repeat(40), 0L, listOf("https://a.example/"), null)
        fun check(privateOnly: Boolean?) = SeedingRuleDryRun.evaluate(rule.copy(privateOnly = privateOnly),
            emptyList(), "client", policy, listOf(facts)) { null }
        assertEquals(1, check(null).matching)
        assertEquals(1, check(true).pending)
        assertEquals(1, check(false).pending)
    }
}
