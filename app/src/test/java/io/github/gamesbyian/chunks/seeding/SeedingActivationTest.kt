package io.github.gamesbyian.chunks.seeding

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.InterruptedPreferences
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSeedingFacts
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.math.BigDecimal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Each time remote rules are turned on they reach only jobs added from then on, and only once that is really saved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedingActivationTest {
    private val context = InterruptedPreferences(ApplicationProvider.getApplicationContext())
    private val profile = "activation"
    private val environment = RemoteSeeding.protocolEnvironment(profile)
    private val switch = RemoteSeeding.EnforcementSwitch(context)
    private val rules = SeedingRuleStore.Snapshot(emptyList(), mapOf(environment to SeedingPolicy(ratioGoal = BigDecimal.ONE)))
    private val client = Jobs()
    private var clock = 1_000L

    private class Jobs : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        val started = LinkedHashMap<String, Boolean>()
        val stops = ArrayList<String>()
        var reads = 0
        var duringFacts: () -> Unit = {}
        override suspend fun session() = ClientSessionInfo(kind, "4.0", "/dl", ClientCapability.entries.toSet())
        override suspend fun torrents() = started.keys.mapNotNull { torrent(it) }.also { reads++ }
        override suspend fun torrent(hash: String) = started[hash]?.let {
            ClientTorrent(hash, hash, if (it) ClientRunState.SEEDING else ClientRunState.STOPPED, 1, 1, 0, 0, "/dl")
        }
        override suspend fun seedingFacts(hash: String) =
            ClientSeedingFacts(hash, 2_000, 1_000, 60, started[hash] == true, false, emptyList(), metadataPending = false)
                .also { reads++; duringFacts() }
        override suspend fun files(hash: String) = emptyList<io.github.gamesbyian.chunks.rpc.ClientFile>()
        override suspend fun add(request: ClientAddRequest) = Unit
        override suspend fun setStarted(hash: String, started: Boolean) { if (!started) stops += hash; this.started[hash] = started }
        override suspend fun remove(hash: String, deleteData: Boolean) = Unit
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = Unit
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = Unit
        override suspend fun recheck(hash: String) = Unit
    }

    private fun job(c: Char) = c.toString().repeat(40)
    private fun store(from: InterruptedPreferences = context) = PreferencesAssignmentStore(from, environment)
    private fun tick(from: InterruptedPreferences = context) = runBlocking {
        clock += 1_000
        RemoteSeeding.tickProtocol(from, profile, ClientOperations(client, 2, 0), nowMs = clock)
    }

    @Test fun turningRulesOffAndOnAgainLeavesEverythingAddedMeanwhileAlone() {
        assertTrue(SeedingRuleStore(context).save(rules))
        client.started[job('a')] = true
        assertTrue(switch.set(environment, true))
        val first = switch.activation(environment)
        assertTrue("Saving the same state is not a new activation", switch.set(environment, true))
        assertEquals(first, switch.activation(environment))
        tick()
        client.started[job('b')] = true
        tick()
        assertEquals(listOf(job('b')), client.stops)
        val epoch = store().epoch()
        // An explicit choice made while on, and a Stop whose outcome was never known.
        val explicit = SeedingController.Assignment(SeedingPolicy(ratioGoal = BigDecimal("9")), SeedingResolution.Source.OVERRIDE, null)
        val unsettled = SeedingController.Assignment(SeedingPolicy(ratioGoal = BigDecimal.ONE), SeedingResolution.Source.DEFAULT, null,
            stopAttemptedReason = "ratio", note = "Unresolved")
        assertTrue(store().put(job('1'), explicit))
        assertTrue(store().put(job('2'), unsettled))

        assertTrue(switch.set(environment, false))
        for (c in "12c") client.started[job(c)] = true
        assertEquals(RemoteSeeding.Tick.NOT_RUN, tick())
        assertTrue(switch.set(environment, true))
        assertNotEquals(first, switch.activation(environment))
        // Also across a restart between turning on and the first observation.
        val restarted = context.restart()
        assertFalse(store(restarted).remoteBaselineComplete(requireNotNull(RemoteSeeding.EnforcementSwitch(restarted).activation(environment))))
        repeat(3) { tick(restarted) }
        assertEquals("Nothing added while it was off is stopped", listOf(job('b')), client.stops)
        assertNull(requireNotNull(store(restarted).get(job('c'))).policy)
        assertEquals(explicit, store(restarted).get(job('1')))
        assertEquals(unsettled, store(restarted).get(job('2')))
        assertEquals("The first eligibility time is kept", epoch, store(restarted).epoch())

        client.started[job('d')] = true
        tick(restarted)
        assertEquals("A job added from now on is managed", listOf(job('b'), job('d')), client.stops)
    }

    @Test fun workBegunBeforeAQuickOffAndOnNeverStopsAnything() {
        assertTrue(SeedingRuleStore(context).save(rules))
        assertTrue(switch.set(environment, true))
        tick()
        client.started[job('b')] = true
        client.duringFacts = { client.duringFacts = {}; switch.set(environment, false); switch.set(environment, true) }
        tick()
        assertEquals(emptyList<String>(), client.stops)
        repeat(3) { tick() }
        assertEquals("It was already there at the new activation", emptyList<String>(), client.stops)
    }

    @Test fun anAccountTurnedOnBeforeActivationsHadNamesKeepsItsBaseline() {
        assertTrue(SeedingRuleStore(context).save(rules))
        val on = "on:" + PreferencesAssignmentStore.digest(environment)
        assertTrue(context.getSharedPreferences("chunks_remote_seeding_enforcement", 0).edit().putBoolean(on, true).commit())
        assertTrue(context.getSharedPreferences("chunks_seeding_assignments_" + PreferencesAssignmentStore.digest(environment), 0)
            .edit().putBoolean("remote_baseline_complete_v1", true).putLong("epoch", 500).commit())
        client.started[job('b')] = true
        tick()
        assertEquals(listOf(job('b')), client.stops)
    }

    @Test fun anUnsavedSwitchStopsAtOnceButNeverStarts() {
        assertTrue(SeedingRuleStore(context).save(rules))
        context.failing = true
        assertFalse(switch.set(environment, true))
        assertFalse(switch.enabled(environment))
        assertFalse(switch.setAriaCaps(environment, true))
        assertNull(switch.ariaActivation(environment))
        assertEquals(RemoteSeeding.Tick.NOT_RUN, tick())
        assertEquals(0, client.reads)
        context.failing = false
        assertTrue(switch.set(environment, true))
        tick()
        client.started[job('b')] = true
        context.failing = true
        assertFalse(switch.set(environment, false))
        assertTrue(switch.unconfirmed())
        val reads = client.reads
        assertEquals(RemoteSeeding.Tick.NOT_RUN, tick())
        assertEquals(reads, client.reads)
        // The stored switch is still on, which is what the screen warns about until the retry is saved.
        assertTrue(RemoteSeeding.EnforcementSwitch(context.restart()).enabled(environment))
        context.failing = false
        assertTrue(switch.set(environment, false))
        assertFalse(RemoteSeeding.EnforcementSwitch(context.restart()).enabled(environment))
        assertEquals(emptyList<String>(), client.stops)
    }

    @Test fun rulesWhoseLastSaveIsUnknownHoldUntilTheyAreSaved() {
        val store = SeedingRuleStore(context)
        assertTrue(store.save(rules))
        assertTrue(switch.set(environment, true))
        tick()
        client.started[job('b')] = true
        context.failing = true
        val removed = rules.copy(defaults = emptyMap())
        assertFalse(store.save(removed))
        assertEquals("An editor still shows the confirmed rules", rules, store.load())
        assertNull(SeedingRuleStore(context).forAutomation())
        val reads = client.reads
        assertEquals(RemoteSeeding.Tick.NOT_RUN, tick())
        assertEquals(reads, client.reads)
        context.failing = false
        assertTrue(store.retry())
        assertEquals(removed, store.forAutomation())
        assertEquals(removed, SeedingRuleStore(context.restart()).load())
        tick()
        assertEquals("The withdrawn limit never acted", emptyList<String>(), client.stops)
    }

    @Test fun twoEditsFromTheSameScreenBothSurvive() {
        val store = SeedingRuleStore(context)
        assertTrue(store.update { it.copy(defaults = it.defaults + ("local" to SeedingPolicy(ratioGoal = BigDecimal.ONE))) })
        assertTrue(store.update { it.copy(defaults = it.defaults + (environment to SeedingPolicy(ratioGoal = BigDecimal.TEN))) })
        assertEquals(setOf("local", environment), store.load().defaults.keys)
    }

    @Test fun aJobKnownBeforeItsMetadataIsNotNewUnderItsCompleteIdentity() {
        val identity = TorrentIdentity(job('a'), "b".repeat(64))
        val full = identity.encode()
        val unmanaged = SeedingController.Assignment(null, null, null)
        val managed = SeedingController.Assignment(SeedingPolicy(ratioGoal = BigDecimal.ONE), SeedingResolution.Source.DEFAULT, null)
        for ((index, topic) in listOf(identity.v1!!, identity.v2!!).withIndex()) {
            for ((case, before, held) in listOf(Triple("unmanaged", unmanaged, true),
                Triple("stopped", managed.copy(stopAttemptedReason = "ratio"), true), Triple("managed", managed, false))) {
                val store = PreferencesAssignmentStore(context, "$index-$case")
                assertNull("A genuinely new job", completeIdentityAssignment(store, full, identity))
                assertTrue(store.put(topic, before))
                assertEquals(case, if (held) unmanaged else null, completeIdentityAssignment(store, full, identity))
                assertEquals(case, if (held) unmanaged else null, store.get(full))
                assertEquals(before, store.get(topic))
            }
        }
        // A rule chosen for this transfer while it was still a v2 magnet follows it.
        val store = PreferencesAssignmentStore(context, "chosen")
        val chosen = managed.copy(source = SeedingResolution.Source.OVERRIDE)
        assertTrue(store.put(identity.v2!!, chosen))
        assertEquals(chosen, completeIdentityAssignment(store, full, identity))
        assertNotNull(store.get(full)?.policy)
    }
}
