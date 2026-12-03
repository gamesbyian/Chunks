package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import java.math.BigDecimal
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MF31 acceptance 10 (in part): seeded property checks over randomly generated rule sets. They
 * cover precedence, tie stability, cross-profile isolation, sticky overrides, deterministic
 * explanations, and agreement between the rule-edit preview ([SeedingRuleOverlap]) and the
 * evaluator ([SeedingRuleEngine]) the controller actually uses. Fixed seeds keep failures
 * reproducible.
 */
class SeedingPolicyPropertyTest {
    private val environments = listOf("local", "box")
    private val domains = listOf("example.org", "tracker.example.org", "a.tracker.example.org", "other.net", "badexample.org")
    private val policies = listOf(
        SeedingPolicy(),
        SeedingPolicy(ratioGoal = BigDecimal("1")),
        SeedingPolicy(ratioGoal = BigDecimal("2"), maxSeedSeconds = 86_400),
        SeedingPolicy(minSeedSeconds = 3_600, uploadLimit = RateLimit.parse("24 KiB/s").getOrThrow()))

    private fun Random.rule(id: String): SeedingRule {
        val envs = environments.filter { nextBoolean() }.toSet()
        return SeedingRule(id, id, true, domains.shuffled(this).take(nextInt(1, 3)).toSet(),
            privateOnly = listOf(null, true, false)[nextInt(3)], policy = policies[nextInt(policies.size)],
            environments = envs, includeFutureEnvironments = nextInt(4) == 0, knownEnvironments = environments.toSet())
    }

    private fun Random.facts(rules: List<SeedingRule>) = TransferFacts(environments[nextInt(2)],
        listOf("https://" + domains[nextInt(domains.size)] + "/announce?passkey=secret"), nextBoolean(),
        overrideRuleId = if (nextInt(5) == 0 && rules.isNotEmpty()) rules[nextInt(rules.size)].id else null)

    private fun matches(rule: SeedingRule, facts: TransferFacts): Boolean {
        val host = TrackerHosts.host(facts.trackerUrls!!.single())!!
        return rule.appliesTo(facts.environment) && rule.trackerDomains.any { TrackerHosts.matches(host, it) } &&
            (rule.privateOnly == null || rule.privateOnly == facts.isPrivate)
    }

    @Test fun precedenceTieStabilityIsolationAndStickyOverrides() {
        val random = Random(20261202)
        repeat(3_000) {
            val rules = List(random.nextInt(0, 6)) { random.rule("r$it") }
            val facts = random.facts(rules)
            val default = policies[random.nextInt(policies.size)]
            val r = SeedingRuleEngine.resolve(facts, rules, default)
            assertEquals("deterministic", r, SeedingRuleEngine.resolve(facts, rules, default))
            val override = rules.firstOrNull { it.id == facts.overrideRuleId && it.appliesTo(facts.environment) }
            val matching = rules.filter { matches(it, facts) }
            when {
                override != null -> {
                    assertEquals(SeedingResolution.Source.OVERRIDE, r.source)
                    assertEquals(override.id, r.ruleId)
                    assertEquals(override.policy, r.policy)
                }
                matching.isEmpty() -> {
                    assertEquals(SeedingResolution.Source.DEFAULT, r.source)
                    assertEquals(default, r.policy)
                }
                else -> {
                    val winner = matching.first()
                    assertEquals("earliest saved match wins", winner.id, r.ruleId)
                    assertEquals(winner.policy, r.policy)
                    assertEquals("ties name exactly the later differing matches",
                        matching.drop(1).filter { it.policy != winner.policy }.map { it.name }, r.conflicts)
                }
            }
            // Isolation: a rule that does not apply to this exact environment never governs it.
            r.ruleId?.let { id -> assertTrue(rules.single { it.id == id }.appliesTo(facts.environment)) }
            // No tracker URL or passkey reaches the explanation.
            assertTrue(r.reasons.none { "passkey" in it || "https://" in it })
        }
    }

    @Test fun theRuleEditPreviewAgreesWithTheEvaluatorAfterSaving() {
        val random = Random(4_242)
        repeat(3_000) {
            val saved = List(random.nextInt(0, 5)) { random.rule("r$it") }
            val editingIndex = if (saved.isNotEmpty() && random.nextBoolean()) random.nextInt(saved.size) else -1
            val draft = random.rule(if (editingIndex >= 0) saved[editingIndex].id else "draft")
            // Exactly what Save does: an edited rule keeps its position, a new one is appended.
            val afterSave = if (editingIndex >= 0) saved.toMutableList().apply { set(editingIndex, draft) } else saved + draft
            val preview = SeedingRuleOverlap.preview(draft, saved, environments)
            val facts = random.facts(emptyList())
            if (!matches(draft, facts)) return@repeat
            val host = TrackerHosts.host(facts.trackerUrls!!.single())!!
            val r = SeedingRuleEngine.resolve(facts, afterSave, SeedingPolicy())
            fun covered(name: String, otherWins: Boolean) = preview.any { o ->
                o.otherName == name && o.otherWins == otherWins && facts.environment in o.environments &&
                    o.domains.any { TrackerHosts.matches(host, it) }
            }
            if (r.ruleId == draft.id) {
                r.conflicts.forEach { loser ->
                    assertTrue("preview names later rule $loser that the draft beats", covered(loser, otherWins = false))
                }
            } else {
                val winner = afterSave.single { it.id == r.ruleId }
                if (winner.policy != draft.policy)
                    assertTrue("preview names earlier rule ${winner.name} that beats the draft", covered(winner.name, otherWins = true))
            }
            // Never claim an overlap that cannot happen: every reported pair can match one host on one client.
            preview.forEach { o ->
                val other = saved.single { it.name == o.otherName }
                assertTrue(o.environments.all { draft.appliesTo(it) && other.appliesTo(it) })
                assertTrue(o.domains.all { d -> draft.trackerDomains.any { TrackerHosts.matches(d, it) } &&
                    other.trackerDomains.any { TrackerHosts.matches(d, it) } })
            }
        }
    }

    @Test fun explanationsAreDeterministicAndStopConditionsComposeAsWhicheverIsFirst() {
        val random = Random(77)
        repeat(3_000) {
            val policy = policies[random.nextInt(policies.size)]
            val clientRatio = listOf(null, "0.5", "1", "1.5", "3")[random.nextInt(5)]
            val limits = NativeSeedingLimits(NativeSeedingLimits.Ratio(clientRatio != null, BigDecimal(clientRatio ?: "-1")),
                NativeSeedingLimits.Minutes(random.nextBoolean(), listOf(30L, 1_440L, 2_880L)[random.nextInt(3)]),
                NativeSeedingLimits.Minutes(false, -1), SeedLimitAction.entries[random.nextInt(SeedLimitAction.entries.size)])
            val resolution = SeedingResolution(policy, SeedingResolution.Source.RULE, "r", listOf("Tracker host matches R"),
                conflicts = if (random.nextBoolean()) listOf("Other") else emptyList())
            val e = EffectiveSeedingExplanation.explain(resolution, "qBittorrent", limits, null)
            assertEquals(e, EffectiveSeedingExplanation.explain(resolution, "qBittorrent", limits, null))
            val ratioLine = e.lines.single { it.field == EffectiveSeedingExplanation.Field.RATIO_STOP }
            val client = clientRatio?.let(::BigDecimal)
            val clientFirst = client != null && (policy.ratioGoal == null || client < policy.ratioGoal)
            assertEquals(clientFirst, ratioLine.source == EffectiveSeedingExplanation.Source.CLIENT_LIMIT)
            assertEquals(resolution.conflicts.isNotEmpty(),
                e.findings.any { it.conflict == EffectiveSeedingExplanation.Conflict.PRIORITY_TIE })
        }
    }

    @Test fun capUnitsParseExactlyRefuseAmbiguityAndRoundTripTheirOwnDescription() {
        val random = Random(1024)
        repeat(3_000) {
            val unit = RateLimit.Unit.entries[random.nextInt(RateLimit.Unit.entries.size)]
            val whole = random.nextLong(1, 100_000)
            val decimals = random.nextInt(0, 4)
            val amount = BigDecimal.valueOf(whole).movePointLeft(decimals)
            val exactBytes = amount.multiply(unit.bytes)
            val parsed = RateLimit.parse("$amount ${unit.label}")
            if (exactBytes.stripTrailingZeros().scale() > 0) {
                assertTrue("fractional bytes are refused, never rounded: $amount ${unit.label}", parsed.isFailure)
                return@repeat
            }
            val cap = parsed.getOrThrow()
            assertEquals(unit, cap.unit)
            assertEquals("exact bytes for $amount ${unit.label}", exactBytes.longValueExact(), cap.bytesPerSecond)
            // The description's leading amount and unit parse back to the same cap whenever the
            // three-decimal amount is exact; the bits figure in it is bytes / 125.
            val described = cap.describe()
            val shown = described.substringBefore(" (")
            val back = RateLimit.parse(shown)
            if (BigDecimal(cap.bytesPerSecond).divide(unit.bytes).stripTrailingZeros().scale() <= 3)
                assertEquals(cap, back.getOrThrow())
            if (unit != RateLimit.Unit.KBIT)
                assertTrue(described, described.endsWith("(" + BigDecimal(cap.bytesPerSecond)
                    .divide(BigDecimal(125), 1, java.math.RoundingMode.HALF_UP).toPlainString() + " kbit/s)"))
        }
        for (text in listOf("24", "24 k", "24 bps", "0 KiB/s", "-1 KiB/s", "0.5 B/s", "24 KB/S/s", "1e3 KiB/s"))
            assertTrue("refused: $text", RateLimit.parse(text).isFailure)
        // Case is not a unit: kB/s and KB/s both mean 1000 bytes; kbit is never confused with KiB.
        assertEquals(24_000L, RateLimit.parse("24 KB/s").getOrThrow().bytesPerSecond)
        assertEquals(3_000L, RateLimit.parse("24 kbps").getOrThrow().bytesPerSecond)
        assertEquals(24_576L, RateLimit.parse("24 KiB/s").getOrThrow().bytesPerSecond)
    }
}
