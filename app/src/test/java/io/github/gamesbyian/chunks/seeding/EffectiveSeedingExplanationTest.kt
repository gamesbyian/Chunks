package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.Conflict
import io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.Field
import io.github.gamesbyian.chunks.seeding.EffectiveSeedingExplanation.Source
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** MF31: Chunks' resolved policy against a client's own limits; pure and deterministic. */
class EffectiveSeedingExplanationTest {
    private fun rule(policy: SeedingPolicy) =
        SeedingResolution(policy, SeedingResolution.Source.RULE, "r1", listOf("Tracker host matches Club"))
    private fun limits(ratio: String? = null, minutes: Long? = null, idle: Long? = null, action: SeedLimitAction = SeedLimitAction.STOP) =
        NativeSeedingLimits(
            NativeSeedingLimits.Ratio(ratio != null, BigDecimal(ratio ?: "-1")),
            NativeSeedingLimits.Minutes(minutes != null, minutes ?: -1),
            NativeSeedingLimits.Minutes(idle != null, idle ?: -1), action)
    private fun bandwidth(upload: Long?, alternateUpload: Long? = null) = NativeBandwidth(
        NativeBandwidth.Limit(false, 0, 0), NativeBandwidth.Limit(upload != null, upload ?: 0, 0),
        alternateUpload?.let { NativeBandwidth.Alternate(true, 0, it, zeroIsUnlimited = true) }, 1024)
    private fun field(e: EffectiveSeedingExplanation.Explanation, f: Field) = e.lines.single { it.field == f }

    @Test fun aClientRatioBelowTheChunksGoalWinsAndIsAConflict() {
        val e = EffectiveSeedingExplanation.explain(rule(SeedingPolicy(ratioGoal = BigDecimal("2"))), "qBittorrent",
            limits(ratio = "1.0"), null)
        assertEquals(Source.CLIENT_LIMIT, field(e, Field.RATIO_STOP).source)
        assertEquals("qBittorrent stops at ratio 1.00", field(e, Field.RATIO_STOP).text)
        assertEquals(listOf(Conflict.INCOMPATIBLE_STOP_CONDITIONS), e.findings.map { it.conflict })
    }

    @Test fun aClientRatioAboveTheChunksGoalLeavesChunksInChargeWithoutConflict() {
        val e = EffectiveSeedingExplanation.explain(rule(SeedingPolicy(ratioGoal = BigDecimal("1.5"))), "Deluge",
            limits(ratio = "3"), null)
        assertEquals(Source.CHUNKS_RULE, field(e, Field.RATIO_STOP).source)
        assertTrue(e.findings.isEmpty())
    }

    @Test fun seedForeverAgainstAClientRatioIsDisclosed() {
        val e = EffectiveSeedingExplanation.explain(rule(SeedingPolicy()), "Transmission", limits(ratio = "2"), null)
        assertEquals(Source.CLIENT_LIMIT, field(e, Field.RATIO_STOP).source)
        assertTrue(e.findings.single().text.contains("without a ratio limit"))
    }

    @Test fun aLowerClientWideCapIsAnInteractionNotAnErrorAndTheActiveAlternateCapCounts() {
        val policy = SeedingPolicy(uploadLimit = RateLimit(102_400, RateLimit.Unit.KIB))
        val lower = EffectiveSeedingExplanation.explain(rule(policy), "qBittorrent", null, bandwidth(upload = 51_200))
        assertEquals(listOf(Conflict.GLOBAL_CAP_INTERACTION), lower.findings.map { it.conflict })
        assertEquals("At most 100.0 KiB/s for this transfer (Chunks), and qBittorrent caps 50.0 KiB/s for all transfers together",
            field(lower, Field.UPLOAD_CAP).text)
        val alternate = EffectiveSeedingExplanation.explain(rule(policy), "qBittorrent", null,
            bandwidth(upload = null, alternateUpload = 20_480))
        assertTrue(field(alternate, Field.UPLOAD_CAP).text.endsWith("(alternative limits active)"))
        val unlimitedAlternate = EffectiveSeedingExplanation.explain(rule(policy), "qBittorrent", null,
            bandwidth(upload = 51_200, alternateUpload = 0))
        assertEquals("At most 100.0 KiB/s for this transfer (Chunks)", field(unlimitedAlternate, Field.UPLOAD_CAP).text)
    }

    @Test fun aClientThatRemovesAtItsLimitIsAnUnsafeReduction() {
        for ((action, words) in listOf(SeedLimitAction.REMOVE_JOB_AND_DATA to "deletes its files",
                SeedLimitAction.REMOVE_JOB to "files are kept", SeedLimitAction.UNKNOWN to "does not recognise")) {
            val e = EffectiveSeedingExplanation.explain(rule(SeedingPolicy(ratioGoal = BigDecimal("1"))), "qBittorrent",
                limits(minutes = 600, action = action), null)
            val unsafe = e.findings.single { it.conflict == Conflict.UNSAFE_SEEDING_REDUCTION }
            assertTrue(unsafe.text, unsafe.text.contains(words))
        }
        // An action only matters when one of the client's limits is on.
        val off = EffectiveSeedingExplanation.explain(rule(SeedingPolicy()), "qBittorrent",
            limits(action = SeedLimitAction.REMOVE_JOB_AND_DATA), null)
        assertTrue(off.findings.none { it.conflict == Conflict.UNSAFE_SEEDING_REDUCTION })
    }

    @Test fun aClientTimeLimitBeforeTheChunksMinimumIsAConflict() {
        val policy = SeedingPolicy(ratioGoal = BigDecimal("1"), minSeedSeconds = 2 * 86_400)
        val e = EffectiveSeedingExplanation.explain(rule(policy), "Transmission", limits(idle = 60), null)
        assertTrue(e.findings.any { it.conflict == Conflict.INCOMPATIBLE_STOP_CONDITIONS && it.text.contains("minimum") })
        assertEquals(Source.CLIENT_LIMIT, field(e, Field.IDLE_STOP).source)
    }

    @Test fun pendingMetadataIsDisclosedAndTheExplanationIsDeterministic() {
        val pending = SeedingResolution(SeedingPolicy(), SeedingResolution.Source.PENDING, null, listOf("pending"))
        val first = EffectiveSeedingExplanation.explain(pending, "Deluge", limits(ratio = "1.25"), bandwidth(4096))
        assertTrue(first.findings.any { it.conflict == Conflict.MISSING_METADATA })
        assertEquals(first, EffectiveSeedingExplanation.explain(pending, "Deluge", limits(ratio = "1.25"), bandwidth(4096)))
    }

    @Test fun withoutClientObservationsOnlyChunksSourcesAppear() {
        val e = EffectiveSeedingExplanation.explain(rule(SeedingPolicy(ratioGoal = BigDecimal("2"), maxSeedSeconds = 86_400)),
            "rTorrent", null, null)
        assertTrue(e.lines.none { it.source == Source.CLIENT_LIMIT })
        assertTrue(e.findings.isEmpty())
    }

    @Test fun aSavedOrderTieNamesTheOtherRulesAndKeepsTheWinnersValues() {
        val tie = SeedingResolution(SeedingPolicy(ratioGoal = BigDecimal("2")), SeedingResolution.Source.RULE, "r1",
            listOf("Tracker host matches Club"), conflicts = listOf("Club archive", "Club slow"))
        val e = EffectiveSeedingExplanation.explain(tie, "qBittorrent", null, null)
        assertEquals("Stops at ratio 2.00 (Chunks)", field(e, Field.RATIO_STOP).text)
        val finding = e.findings.single()
        assertEquals(Conflict.PRIORITY_TIE, finding.conflict)
        assertEquals("Rules Club archive, Club slow also matched with different limits. The rule earlier in your saved " +
            "order applies; reorder your rules to change which one wins.", finding.text)
        // An override is never a tie, even if stale names were passed.
        assertTrue(EffectiveSeedingExplanation.explain(tie.copy(source = SeedingResolution.Source.OVERRIDE), "qBittorrent",
            null, null).findings.isEmpty())
    }
}
