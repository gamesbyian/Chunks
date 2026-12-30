package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import java.math.BigDecimal
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

    /** In-memory engine and store: records every write and Pause; observations are unknown. */
    private class Rig(var facts: List<SeedingController.Facts>) : SeedingController.EnginePort, SeedingController.AssignmentStore {
        val writes = mutableListOf<String>()
        val pauses = mutableListOf<String>()
        val assignments = HashMap<String, SeedingController.Assignment>()
        var epochMs: Long? = 1_000
        override suspend fun transfers() = facts
        override suspend fun observe(infoHash: String): SeedingObservation? = null
        override suspend fun uploadLimit(infoHash: String): Int = 0
        override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean { writes += infoHash; return true }
        override suspend fun pause(infoHash: String): Boolean { pauses += infoHash; return true }
        override fun epoch() = epochMs
        override fun setEpoch(ms: Long): Boolean { epochMs = ms; return true }
        override fun get(infoHash: String) = assignments[infoHash]
        override fun put(infoHash: String, assignment: SeedingController.Assignment): Boolean { assignments[infoHash] = assignment; return true }
    }

    @Test fun addTimeSafetyNeverFreezesOrActsOnUnknownMetadataAndAssignmentsAreSticky(): Unit = runBlocking {
        val random = Random(9_001)
        repeat(1_000) {
            val rules = List(random.nextInt(0, 5)) { random.rule("r$it") }
            val default = policies[random.nextInt(policies.size)]
            val environment = environments[random.nextInt(2)]
            val known = List(random.nextInt(1, 6)) { i ->
                SeedingController.Facts("h$i", if (random.nextInt(4) == 0) 500 else 2_000,
                    listOf("https://" + domains[random.nextInt(domains.size)] + "/a"), random.nextBoolean())
            }
            // First tick: some metadata is still unknown, as for a magnet fetching its info.
            val partial = known.map { f -> when (random.nextInt(3)) {
                0 -> f.copy(trackerUrls = null, isPrivate = null)
                1 -> f.copy(isPrivate = null)
                else -> f
            } }
            val rig = Rig(partial)
            val controller = SeedingController(rig, rig)
            controller.tick(environment, rules, default, nowMs = 3_000)
            for (f in partial) {
                val saved = rig.assignments[f.infoHash]
                if (f.addedAtMs < 1_000) {
                    assertEquals("pre-existing transfers are never managed", null, saved?.policy)
                    continue
                }
                val r = f.trackerUrls?.let {
                    SeedingRuleEngine.resolve(TransferFacts(environment, it, f.isPrivate), rules, default)
                }
                if (r == null || r.source == SeedingResolution.Source.PENDING) {
                    assertEquals("unknown metadata is never frozen into an assignment", null, saved)
                    assertTrue("nothing is written for a pending transfer", f.infoHash !in rig.writes && f.infoHash !in rig.pauses)
                } else {
                    assertEquals(SeedingController.Assignment(r.policy, r.source, r.ruleId, r.reasons, r.conflicts),
                        saved?.copy(note = null))
                }
            }
            // Only managed transfers with a cap are written; observations are unknown, so nothing stops.
            assertTrue(rig.pauses.isEmpty())
            rig.writes.forEach { assertTrue(rig.assignments.getValue(it).policy?.uploadLimit != null) }
            // Metadata arrives and the rules change: every assignment already made is kept as it was.
            val before = HashMap(rig.assignments)
            rig.facts = known
            controller.tick(environment, rules.map { it.copy(policy = SeedingPolicy(ratioGoal = BigDecimal("9"))) },
                SeedingPolicy(ratioGoal = BigDecimal("8")), nowMs = 4_000)
            before.forEach { (hash, assignment) ->
                assertEquals("sticky", assignment.policy, rig.assignments.getValue(hash).policy)
            }
        }
    }

    /** One transfer's independent engine/store faults for a single tick. */
    private enum class Call { OK, REFUSED, THROWS }
    private data class Plan(
        /** Current cap readback: 0 (differs), the exact cap, unknown (null) or a thrown read. */
        val readCap: Int?, val readThrows: Boolean, val set: Call,
        /** Observation: goal reached, not reached, unknown or a thrown read. */
        val observe: Int, val pause: Call, val markerPutFails: Boolean)

    private fun Random.plan(cap: Int) = Plan(listOf(0, cap, null)[nextInt(3)], nextInt(5) == 0,
        Call.values()[nextInt(3)], nextInt(4), Call.values()[nextInt(3)], nextInt(4) == 0)

    /** Engine and store with a per-transfer fault [Plan]; logs every call in order. */
    private class FaultRig(val facts: List<SeedingController.Facts>, var plans: Map<String, Plan>,
                           val cancelAt: String? = null) :
        SeedingController.EnginePort, SeedingController.AssignmentStore {
        val log = mutableListOf<Pair<String, String>>()
        val assignments = HashMap<String, SeedingController.Assignment>()
        private val markerFailed = HashSet<String>()
        override suspend fun transfers() = facts
        override suspend fun uploadLimit(infoHash: String): Int? {
            log += infoHash to "read"
            if (infoHash == cancelAt) throw CancellationException("cancelled")
            val p = plans.getValue(infoHash)
            if (p.readThrows) throw IllegalStateException("handle gone")
            return p.readCap
        }
        override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean {
            log += infoHash to "set"
            return when (plans.getValue(infoHash).set) { Call.OK -> true; Call.REFUSED -> false
                Call.THROWS -> throw IllegalStateException("lost") }
        }
        override suspend fun observe(infoHash: String): SeedingObservation? {
            log += infoHash to "observe"
            return when (plans.getValue(infoHash).observe) {
                0 -> SeedingObservation(300, 100, 10, seeding = true)
                1 -> SeedingObservation(50, 100, 10, seeding = true)
                2 -> null
                else -> throw IllegalStateException("counter unavailable")
            }
        }
        override suspend fun pause(infoHash: String): Boolean {
            log += infoHash to "pause"
            return when (plans.getValue(infoHash).pause) { Call.OK -> true; Call.REFUSED -> false
                Call.THROWS -> throw IllegalStateException("no ack") }
        }
        override fun epoch(): Long = 1_000
        override fun setEpoch(ms: Long) = true
        override fun get(infoHash: String) = assignments[infoHash]
        override fun put(infoHash: String, assignment: SeedingController.Assignment): Boolean {
            val marker = assignment.stopAttemptedReason != null && assignments[infoHash]?.stopAttemptedReason == null
            if (marker && plans.getValue(infoHash).markerPutFails && markerFailed.add(infoHash)) {
                log += infoHash to "marker-refused"; return false
            }
            if (marker) log += infoHash to "marker"
            assignments[infoHash] = assignment
            return true
        }
        fun calls(hash: String) = log.filter { it.first == hash }.map { it.second }
    }

    @Test fun partialMutationFailuresYieldPerTransferReceiptsAndNeverReplayAnUncertainPause(): Unit = runBlocking {
        val random = Random(31_337)
        val cap = 24_576
        val choices = listOf(
            SeedingPolicy(ratioGoal = BigDecimal("1")),
            SeedingPolicy(ratioGoal = BigDecimal("1"), uploadLimit = RateLimit.parse("24 KiB/s").getOrThrow()),
            SeedingPolicy(uploadLimit = RateLimit.parse("24 KiB/s").getOrThrow()))
        repeat(1_000) {
            val default = choices[random.nextInt(choices.size)]
            val facts = List(random.nextInt(1, 7)) { i ->
                SeedingController.Facts("h$i", 2_000, listOf("https://example.org/a"), false)
            }
            val plans = facts.associate { it.infoHash to random.plan(cap) }
            val rig = FaultRig(facts, plans)
            SeedingController(rig, rig).tick("local", emptyList(), default, nowMs = 3_000)
            for (f in facts) {
                val h = f.infoHash
                val p = plans.getValue(h)
                val calls = rig.calls(h)
                val saved = assertNotNullAndGet(rig.assignments[h])
                assertEquals(default, saved.policy)
                // Cap: written only after a successful read that differs; a read fault is never authority.
                val readOk = !p.readThrows && p.readCap != null
                val shouldSet = default.uploadLimit != null && readOk && p.readCap != cap
                assertEquals("set for $p", shouldSet, "set" in calls)
                // Stop: Pause only after the write-ahead marker was durably stored.
                val goalReached = default.ratioGoal != null && p.observe == 0
                val paused = goalReached && !p.markerPutFails
                assertEquals("pause for $p", paused, "pause" in calls)
                if (paused) assertTrue(calls.indexOf("marker") in 0 until calls.indexOf("pause"))
                when {
                    paused && p.pause == Call.OK -> {
                        assertNotNull(saved.stoppedByRule); assertNull(saved.note)
                    }
                    paused -> {
                        assertNull("an unconfirmed Pause is never recorded as a stop", saved.stoppedByRule)
                        assertNotNull(saved.stopAttemptedReason)
                        assertTrue(saved.note!!.contains("will not retry"))
                    }
                    else -> {
                        assertNull(saved.stopAttemptedReason)
                        val expected = when {
                            default.uploadLimit == null -> null
                            !readOk -> "The client could not check this transfer's upload limit; it was left unchanged."
                            shouldSet && p.set != Call.OK -> "The client did not confirm the upload limit."
                            else -> null
                        }
                        assertEquals("receipt for $p", expected, saved.note)
                    }
                }
                // Isolation: the same faults alone produce the same receipt and the same calls.
                val solo = FaultRig(listOf(f), mapOf(h to p))
                SeedingController(solo, solo).tick("local", emptyList(), default, nowMs = 3_000)
                assertEquals("transfer $h is isolated from the others' faults", solo.assignments[h], saved)
                assertEquals(solo.calls(h), calls)
            }
            // Every fault heals: an attempted Pause, confirmed or not, is never sent again.
            val attempted = facts.map { it.infoHash }.filter { rig.assignments[it]?.stopAttemptedReason != null }
            val pausesBefore = rig.log.count { it.second == "pause" }
            rig.plans = plans.mapValues { Plan(cap, false, Call.OK, 0, Call.OK, false) }
            SeedingController(rig, rig).tick("local", emptyList(), default, nowMs = 4_000)
            attempted.forEach { h -> assertEquals(1, rig.calls(h).count { it == "pause" }) }
            val newPauses = rig.log.count { it.second == "pause" } - pausesBefore
            assertEquals("only never-attempted transfers can stop now",
                facts.count { it.infoHash !in attempted && default.ratioGoal != null &&
                    rig.assignments.getValue(it.infoHash).stoppedByRule != null }, newPauses)
        }
    }

    @Test fun aCancellationStopsTheWholeTickBeforeAnyLaterTransferIsTouched(): Unit = runBlocking {
        val random = Random(4_242)
        val capped = SeedingPolicy(ratioGoal = BigDecimal("1"), uploadLimit = RateLimit.parse("24 KiB/s").getOrThrow())
        repeat(500) {
            val facts = List(random.nextInt(2, 7)) { i ->
                SeedingController.Facts("h$i", 2_000, listOf("https://example.org/a"), false)
            }
            val at = random.nextInt(facts.size)
            val plans = facts.associate { it.infoHash to random.plan(24_576) }
            val rig = FaultRig(facts, plans, cancelAt = facts[at].infoHash)
            try {
                SeedingController(rig, rig).tick("local", emptyList(), capped, nowMs = 3_000)
                fail("cancellation must propagate")
            } catch (_: CancellationException) {}
            assertEquals(listOf("read"), rig.calls(facts[at].infoHash))
            facts.drop(at + 1).forEach { assertFalse(it.infoHash in rig.assignments); assertTrue(rig.calls(it.infoHash).isEmpty()) }
        }
    }

    private fun assertNotNullAndGet(a: SeedingController.Assignment?): SeedingController.Assignment {
        assertNotNull(a); return a!!
    }
}
