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
        assertTrue(SeedingAddChoice.options(context, LocalSeeding.ENVIRONMENT).isEmpty())
        assertEquals(listOf(null, "r1"), SeedingAddChoice.options(context, "remote:a").map { it.id })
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

    @Test fun aRuleWhoseLastChangeIsNotSavedIsNotAppliedToANewTransfer() {
        rules("remote:a")
        val failing = io.github.gamesbyian.chunks.InterruptedPreferences(context)
        val store = SeedingRuleStore(failing)
        failing.failing = true
        assertTrue(!store.update { saved ->
            saved.copy(rules = saved.rules.map { it.copy(policy = SeedingPolicy(ratioGoal = BigDecimal("3"))) }) })
        assertTrue(SeedingAddChoice.assign(failing, "remote:a", hash, "r1").contains("not applied"))
        assertNull(PreferencesAssignmentStore(failing, "remote:a").get(hash))
        assertNull(SeedingAddChoice.nativeLimits(failing, "remote:a", "r1"))
        for (options in listOf(SeedingAddChoice.options(failing, "remote:a"), SeedingAddChoice.nativeOptions(failing, "remote:a")))
            assertTrue(options.single { it.id == "r1" }.refusal!!.contains("not saved yet"))
        failing.failing = false
        assertTrue(store.retry())
        SeedingAddChoice.assign(failing, "remote:a", hash, "r1")
        assertEquals(BigDecimal("3"), PreferencesAssignmentStore(failing, "remote:a").get(hash)!!.policy!!.ratioGoal)
    }

    @Test fun eachOptionSaysWhichLimitsItWouldApply() {
        assertTrue(SeedingAddChoice.options(context, LocalSeeding.ENVIRONMENT).isEmpty())
        rules(LocalSeeding.ENVIRONMENT)
        val (automatic, twice) = SeedingAddChoice.options(context, LocalSeeding.ENVIRONMENT)
        assertNull(automatic.id)
        assertTrue(automatic.limits.endsWith("otherwise ${SeedingPolicy().describe()}"))
        assertEquals("r1" to policy.describe(), twice.id to twice.limits)
    }

    @Test fun aRuleTheClientCannotHoldItselfSaysWhy() {
        rules("remote:a")
        assertEquals(io.github.gamesbyian.chunks.rpc.ClientSeedingLimits(BigDecimal("2"), null, null),
            SeedingAddChoice.nativeLimits(context, "remote:a", "r1"))
        assertEquals(listOf(null, null), SeedingAddChoice.nativeOptions(context, "remote:a").map { it.refusal })
        for (kept in listOf(policy.copy(minSeedSeconds = 60), policy.copy(maxSeedSeconds = 90),
            policy.copy(maxSeedSeconds = 3600, combine = SeedingPolicy.Combine.ALL)))
            assertTrue(SeedingAddChoice.nativeRefusal(kept) != null)
        assertNull(SeedingAddChoice.nativeRefusal(policy.copy(maxSeedSeconds = 3600)))
    }

    @Test fun automaticNamesWhatTheChosenFileResolvesTo() {
        rules(LocalSeeding.ENVIRONMENT)
        fun file(tracker: String) = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request("a", listOf(
                io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("a"), 4L) {
                    ByteArray(4).inputStream() }), listOf(listOf(tracker)), pieceLength = 16 * 1024)).torrent
        fun automatic(tracker: String) =
            SeedingAddChoice.options(context, LocalSeeding.ENVIRONMENT, file(tracker)).first()
        assertEquals("Automatic · Twice" to policy.describe(),
            automatic("https://tracker.example.org/announce").let { it.name to it.limits })
        assertEquals("Automatic · this client’s default" to SeedingPolicy().describe(),
            automatic("https://elsewhere.invalid/announce").let { it.name to it.limits })
    }

    @Test fun anUnknownTransferKeySavesNothing() {
        rules(LocalSeeding.ENVIRONMENT)
        assertTrue(SeedingAddChoice.assign(context, LocalSeeding.ENVIRONMENT, null, "r1").contains("not saved"))
    }
}
