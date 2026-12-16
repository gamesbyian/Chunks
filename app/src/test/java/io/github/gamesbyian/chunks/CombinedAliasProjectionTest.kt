package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.*
import org.junit.Test

class CombinedAliasProjectionTest {
    private val local = EnvironmentSnapshots.LOCAL
    private val alice = EnvironmentId("a".repeat(64))
    private val bob = EnvironmentId("b".repeat(64))
    private val hash = "c".repeat(40)
    private val localScope = "on-this-local"
    private val aliceScope = "https://server.example/RPC2\u0000alice"
    private val bobScope = "https://server.example/RPC2\u0000bob"

    private fun source(
        id: EnvironmentId,
        availability: EnvironmentAvailability = EnvironmentAvailability.LIVE
    ) = EnvironmentTransferSnapshot(
        id, availability, true, 1234,
        listOf(UnifiedTransferObservation(
            UnifiedTransferKey.of(id, hash), "Original title", "Original title",
            100L, 500_000, false, null, null, null))
    )

    @Test fun pendingRemoteTopicsCannotReuseEvenACachedDocumentName() {
        val identity = io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "d".repeat(64))
        val registration = io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity(
            "d".repeat(40), identity, 1L, "/files")
        val entry = source(alice)
        val row = entry.transfers.single().copy(key = UnifiedTransferKey.verified(alice, identity),
            qbittorrentRegistration = registration, metadataPending = true)
        assertNull(row.aliasOwner)
        assertNull(row.copy(metadataPending = null).aliasOwner)
        assertEquals(row.key, row.copy(metadataPending = false).aliasOwner)
        val pending = listOf(entry.copy(transfers = listOf(row)))
        val scopes = mapOf(alice to ProtocolAliasScope.of(alice.value))
        val cached = mapOf(CombinedAliasRequest(row.key, scopes.getValue(alice)) to "Prior")
        assertTrue(CombinedAliasProjection.requests(pending, scopes).isEmpty())
        assertEquals(pending, CombinedAliasProjection.apply(pending, scopes, cached))
        val resolved = listOf(entry.copy(transfers = listOf(row.copy(metadataPending = false))))
        assertEquals("Prior", CombinedAliasProjection.apply(resolved, scopes, cached).single().transfers.single().displayName)
    }

    @Test fun sameHashNeverSharesAliasBetweenLocalOrSeparateAccounts() {
        val sources = listOf(source(local), source(alice), source(bob))
        val scopes = mapOf(local to localScope, alice to aliceScope, bob to bobScope)
        val requests = CombinedAliasProjection.requests(sources, scopes)
        assertEquals(3, requests.size)
        val values = mapOf(
            CombinedAliasRequest(UnifiedTransferKey.of(local, hash), localScope) to "Local nickname",
            CombinedAliasRequest(UnifiedTransferKey.of(alice, hash), aliceScope) to "Alice nickname",
            CombinedAliasRequest(UnifiedTransferKey.of(bob, hash), bobScope) to "Bob nickname")
        val projected = CombinedAliasProjection.apply(sources, scopes, values)
        assertEquals(listOf("Local nickname", "Alice nickname", "Bob nickname"),
            projected.map { it.transfers.single().displayName })
        assertEquals(sources.map { it.transfers.single().key },
            projected.map { it.transfers.single().key })
        assertTrue(projected.all { it.transfers.single().originalName == "Original title" })
    }

    @Test fun oldAccountAliasesNeverReappearAfterProfileScopeSwitch() {
        val sources = listOf(source(alice))
        val old = mapOf(CombinedAliasRequest(UnifiedTransferKey.of(alice, hash), aliceScope) to "Previous account")
        val updated = mapOf(alice to bobScope)
        assertEquals("Original title",
            CombinedAliasProjection.apply(sources, updated, old).single().transfers.single().displayName)
        assertEquals(setOf(CombinedAliasRequest(UnifiedTransferKey.of(alice, hash), bobScope)),
            CombinedAliasProjection.requests(sources, updated))
    }

    @Test fun lockedSourcesNeverRequestOrApplyCachedNames() {
        val locked = listOf(source(alice, EnvironmentAvailability.LOCKED))
        val scopes = mapOf(alice to aliceScope)
        val cached = mapOf(CombinedAliasRequest(UnifiedTransferKey.of(alice, hash), aliceScope) to "Private alias")
        assertTrue(CombinedAliasProjection.requests(locked, scopes).isEmpty())
        assertEquals("Original title", CombinedAliasProjection.apply(locked, scopes, cached)
            .single().transfers.single().displayName)
        assertTrue(CombinedAliasProjection.requests(locked, emptyMap()).isEmpty())
    }

    @Test fun unconfiguredOrOfflineEnvironmentCannotInheritSomeOtherScope() {
        val sources = listOf(source(alice), source(bob, EnvironmentAvailability.OFFLINE))
        val scopes = mapOf(alice to aliceScope)
        val values = mapOf(CombinedAliasRequest(UnifiedTransferKey.of(bob, hash), bobScope) to "Hidden")
        assertEquals(1, CombinedAliasProjection.requests(sources, scopes).size)
        assertTrue(CombinedAliasProjection.apply(sources, scopes, values)
            .all { it.transfers.single().displayName == "Original title" })
    }

    @Test fun staleNamesNeverReplaceRawFactsOnEmptyOrMissingRead() {
        val sources = listOf(source(local, EnvironmentAvailability.STALE))
        val scopes = mapOf(local to localScope)
        val projected = CombinedAliasProjection.apply(sources, scopes, emptyMap())
        assertEquals("Original title", projected.single().transfers.single().displayName)
        assertEquals(EnvironmentAvailability.STALE, projected.single().availability)
        assertEquals(500_000, projected.single().transfers.single().progressPpm)
    }

    @Test fun zeroLengthAliasScopeCannotBecomeDefaultCrossAccountAuthority() {
        try {
            CombinedAliasRequest(UnifiedTransferKey.of(alice, hash), "")
            fail("A missing server scope must be refused")
        } catch (_: IllegalArgumentException) { }
    }
}
