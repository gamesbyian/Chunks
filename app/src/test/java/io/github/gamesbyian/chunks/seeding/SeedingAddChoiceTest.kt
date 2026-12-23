package io.github.gamesbyian.chunks.seeding

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedingAddChoiceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hash = "a".repeat(40)
    private val policy = SeedingPolicy(ratioGoal = BigDecimal("2"))

    private fun rules(vararg environments: String) = assertTrue(SeedingRuleStore(context).save(
        SeedingRuleStore.Snapshot(listOf(SeedingRule("r1", "Twice", true, setOf("example.org"),
            policy = policy, environments = environments.toSet())), emptyMap())))

    private fun local() = PreferencesAssignmentStore(context)

    @Test fun onlyRulesForThatEnvironmentAreOffered() {
        rules("remote:a")
        assertTrue(SeedingAddChoice.rulesFor(context, LocalSeeding.ENVIRONMENT).isEmpty())
        assertEquals(listOf("r1"), SeedingAddChoice.rulesFor(context, "remote:a").map { it.id })
        assertTrue(SeedingAddChoice.assign(context, LocalSeeding.ENVIRONMENT, hash, "r1").contains("no longer available"))
        assertNull(local().get(hash))
    }

    @Test fun theChoiceReplacesAnAutomaticOrUnmanagedRecordEvenWhenTheRuleDoesNotMatchByTracker() {
        rules(LocalSeeding.ENVIRONMENT)
        assertTrue(local().put(hash, SeedingController.Assignment(null, null, null)))
        assertEquals("Seeding rule for this transfer: Twice.",
            SeedingAddChoice.assign(context, LocalSeeding.ENVIRONMENT, hash, "r1"))
        val saved = local().get(hash)!!
        assertEquals(SeedingResolution.Source.OVERRIDE, saved.source)
        assertEquals(policy, saved.policy)
    }

    @Test fun aRecordThatMayCarryAnUnconfirmedWriteIsKept() {
        rules(LocalSeeding.ENVIRONMENT)
        val unresolved = SeedingController.Assignment(policy, SeedingResolution.Source.RULE, "old",
            stopAttemptedReason = "Ratio reached")
        assertTrue(local().put(hash, unresolved))
        assertTrue(SeedingAddChoice.assign(context, LocalSeeding.ENVIRONMENT, hash, "r1").contains("not saved"))
        assertEquals(unresolved, local().get(hash))
    }

    @Test fun eachOptionSaysWhichLimitsItWouldApply() {
        assertTrue(SeedingAddChoice.options(context, LocalSeeding.ENVIRONMENT).isEmpty())
        rules(LocalSeeding.ENVIRONMENT)
        val (automatic, twice) = SeedingAddChoice.options(context, LocalSeeding.ENVIRONMENT)
        assertNull(automatic.id)
        assertTrue(automatic.limits.endsWith("otherwise ${SeedingPolicy().describe()}"))
        assertEquals("r1" to policy.describe(), twice.id to twice.limits)
    }

    @Test fun anUnknownTransferKeySavesNothing() {
        rules(LocalSeeding.ENVIRONMENT)
        assertTrue(SeedingAddChoice.assign(context, LocalSeeding.ENVIRONMENT, null, "r1").contains("not saved"))
    }
}
