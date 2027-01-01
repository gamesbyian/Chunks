package io.github.gamesbyian.chunks.combined

import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.CombinedSavedProfile
import io.github.gamesbyian.chunks.CombinedServerSource
import io.github.gamesbyian.chunks.SavedServerListing
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CombinedAccessTest {
    private val now = 1_000_000_000L
    private val signedIn = "https://one.example/RPC2\u0000alice"
    private val other = "https://two.example/RPC2\u0000bob"
    private fun id(scope: String) = EnvironmentSnapshots.serverIdOfAliasScope(scope)!!
    private fun saved(scope: String?, id: String = id(scope!!).value, lists: Boolean = true) =
        CombinedSavedProfile(id, "Saved", scope, listOnly = if (lists) ({ emptyList() }) else null)
    private val typed = CombinedReadOnlyProtocolProfile("c0ffee".repeat(10) + "c0ff", RemoteBackendKind.DELUGE, "Box", 1L) {
        error("Nothing here reads")
    }
    private val row = RemoteTransfer("a".repeat(40), "Film", 10, 10, true, "/data")

    private fun access(
        profiles: List<CombinedSavedProfile> = listOf(saved(signedIn), saved(other)), server: String? = signedIn,
        local: Boolean = true, serverVisible: Boolean? = true, savedVisible: Map<EnvironmentId, Boolean> = mapOf(id(other) to true),
        protocolVisible: Set<EnvironmentId> = setOf(typed.environment), verified: Map<EnvironmentId, String> = mapOf(id(other) to other)
    ) = CombinedAccess(server, profiles, listOf(typed), local, serverVisible, savedVisible, protocolVisible, verified)

    private fun CombinedAccess.read(listings: Map<EnvironmentId, SavedServerListing> = emptyMap(), inFlight: Boolean = false,
                                    fenced: Boolean = false, local: CombinedLocalRead = local()) =
        sources(local, CombinedServerSource(signedIn, listOf(row), stale = false, fullView = true, observedAtEpochMillis = now),
            listings, inFlight, fenced, now).associateBy { it.environment }
    private fun local(running: Boolean = true) =
        CombinedLocalRead(LocalInventoryFrame(emptyList(), stale = false), running, running, now.takeIf { running })

    @Test fun aSavedAccountIsReadOnlyWhileItsIdentityItsLockAndItsPlaceAllHold() {
        assertEquals(mapOf(id(other) to other), access().activeSaved)
        assertEquals(listOf(id(other).value), access().loadable.map { it.id })
        assertEquals("locked", emptyMap<EnvironmentId, String>(), access(savedVisible = mapOf(id(other) to false)).activeSaved)
        assertEquals("lock not read yet", emptyMap<EnvironmentId, String>(), access(savedVisible = emptyMap()).activeSaved)
        assertEquals("unverified", emptyMap<EnvironmentId, String>(), access(verified = emptyMap()).activeSaved)
        assertEquals("another account now", emptyMap<EnvironmentId, String>(),
            access(verified = mapOf(id(other) to signedIn)).activeSaved)
        assertEquals("cannot list", emptyMap<EnvironmentId, String>(),
            access(listOf(saved(other, lists = false))).activeSaved)
        assertEquals("the signed-in account is read by its own session", emptyMap<EnvironmentId, String>(),
            access(server = other, verified = mapOf(id(other) to other)).activeSaved)
    }

    @Test fun onlyASavedAccountWhoseIdentityNoLongerMatchesIsInvalid() {
        assertEquals(emptySet<EnvironmentId>(), access().invalidSaved)
        assertEquals(setOf(id(other)), access(verified = emptyMap()).invalidSaved)
        assertEquals("no stored account is not a mismatch", emptySet<EnvironmentId>(),
            access(listOf(saved(null, id = "f".repeat(64))), verified = emptyMap()).invalidSaved)
    }

    @Test fun ownersAreNamedOnlyWhileEachClientMayBeShown() {
        assertEquals(mapOf(EnvironmentSnapshots.LOCAL to TransferCollectionStore.LOCAL_ENGINE_SCOPE, id(signedIn) to signedIn,
            typed.environment to typed.aliasScope, id(other) to other), access().aliasScopes)
        assertEquals(emptyMap<EnvironmentId, String>(), access(local = false, serverVisible = null,
            savedVisible = mapOf(id(other) to false), protocolVisible = emptySet()).aliasScopes)
        // A profile filed under an id that is not its account's own never lends its names.
        val misfiled = saved(other, id = "f".repeat(64))
        assertFalse(other in access(listOf(misfiled), savedVisible = mapOf(EnvironmentId(misfiled.id) to true),
            verified = mapOf(EnvironmentId(misfiled.id) to other)).aliasScopes.values)
    }

    @Test fun lockedClientsShowNothingAndACommandMakesEveryReachableListOld() {
        val listing = mapOf(id(other) to SavedServerListing(listOf(row), now, sourceAliasScope = other))
        val shown = access().read(listing)
        assertEquals(EnvironmentAvailability.LIVE, shown.getValue(EnvironmentSnapshots.LOCAL).availability)
        assertEquals(EnvironmentAvailability.LIVE, shown.getValue(id(signedIn)).availability)
        assertEquals(EnvironmentAvailability.LIVE, shown.getValue(id(other)).availability)

        val locked = access(local = false, serverVisible = null, savedVisible = mapOf(id(other) to false)).read(listing)
        assertEquals(setOf(EnvironmentAvailability.LOCKED), locked.values.map { it.availability }.toSet())
        assertTrue(locked.values.all { it.transfers.isEmpty() })

        val during = access().read(listing, inFlight = true)
        assertEquals(EnvironmentAvailability.STALE, during.getValue(EnvironmentSnapshots.LOCAL).availability)
        assertEquals(EnvironmentAvailability.STALE, during.getValue(id(signedIn)).availability)
        assertEquals(EnvironmentAvailability.STALE, access().read(fenced = true).getValue(EnvironmentSnapshots.LOCAL).availability)
        assertEquals(EnvironmentAvailability.OFFLINE,
            access().read(local = local(running = false)).getValue(EnvironmentSnapshots.LOCAL).availability)
    }

    @Test fun rowsReadForAnEarlierAccountAreNeverShownForThisOne() {
        val earlier = mapOf(id(other) to SavedServerListing(listOf(row), now, sourceAliasScope = signedIn))
        val shown = access().read(earlier).getValue(id(other))
        assertEquals(EnvironmentAvailability.OFFLINE, shown.availability)
        assertTrue(shown.transfers.isEmpty())
    }

    @Test fun aSelectionEndsWithAnyChangeOfSessionAccountOrLock() {
        val session = Any()
        val before = access().batchIdentity(session, 1)
        assertEquals(before, access().batchIdentity(session, 1))
        for (after in listOf(access().batchIdentity(Any(), 1), access().batchIdentity(session, 2),
            access(local = false).batchIdentity(session, 1), access(serverVisible = false).batchIdentity(session, 1),
            access(savedVisible = mapOf(id(other) to false)).batchIdentity(session, 1),
            access(protocolVisible = emptySet()).batchIdentity(session, 1),
            access(listOf(saved(signedIn))).batchIdentity(session, 1))) assertNotEquals(before, after)
    }

    @Test fun commandsAreOfferedOnlyFromACurrentListOfAClientThatCanTakeThem() {
        fun observed(environment: EnvironmentId, started: Boolean? = true) = UnifiedTransferObservation(
            UnifiedTransferKey.of(environment, "a".repeat(40)), "Film", "Film", 10, 1_000_000, started, null, null, null)
        fun gate(access: CombinedAccess = access(), running: Boolean = true, inFlight: Boolean = false, typedReady: Boolean = false) =
            CombinedCommandGate(access, running, null, access.read(inFlight = inFlight)) { typedReady }
        val local = observed(EnvironmentSnapshots.LOCAL)
        assertNull(gate().blocked(local))
        assertTrue(gate().ready(local.key))
        assertTrue(gate().blocked(observed(EnvironmentSnapshots.LOCAL, started = null))!!.contains("not known yet"))
        assertTrue(gate(running = false).blocked(local)!!.contains("Open transfers on this device"))
        assertTrue(gate(inFlight = true).blocked(local)!!.contains("out of date"))
        assertFalse(gate(access(local = false)).ready(local.key))
        // The signed-in server without its own verified command session.
        assertTrue(gate().blocked(observed(id(signedIn)))!!.contains("out of date"))
        // A verified session of another client never makes up for a list that is not live.
        assertTrue(gate(typedReady = true).blocked(observed(typed.environment))!!.contains("Connect to this remote client"))
    }
}
