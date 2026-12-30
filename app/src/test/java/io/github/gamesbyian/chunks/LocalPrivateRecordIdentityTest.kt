package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.media.AuthorizedMediaInventorySnapshot
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import org.junit.Assert.*
import org.junit.Test

class LocalPrivateRecordIdentityTest {
    private val local = EnvironmentSnapshots.LOCAL
    private val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    private val scopes = mapOf(local to scope)
    private val locator = "c".repeat(40)
    private val original = LocalTransferStatus(locator, "Original", LocalTransferState.DOWNLOADING,
        true, 0, 10L, 0L, 0L, 0L, 0, "/place", null, nativeReviewToken = "token")
    private fun snapshot(row: LocalTransferStatus) = listOf(EnvironmentTransferSnapshot(local,
        EnvironmentAvailability.LIVE, true, 1L, listOf(UnifiedTransferObservations.fromLocal(local, row))))

    @Test fun pendingAndUnboundLocatorsKeepTheirRowWithoutPrivateHistoryOrProviderAccess() {
        val previous = snapshot(original)
        val alias = CombinedAliasProjection.requests(previous, scopes).single()
        val media = AuthorizedMediaInventorySnapshot.build(previous, scopes, "epoch")
        val key = media.entries.single().first
        for (row in listOf(original.copy(metadataKnown = false), original.copy(identityUnresolved = true))) {
            val sources = snapshot(row)
            val current = sources.single().transfers.single()
            assertEquals(alias.key, current.key)
            assertNull(current.privateRecordKey)
            assertNull(localTransferKey(row))
            assertTrue(CombinedAliasProjection.requests(sources, scopes).isEmpty())
            val displayed = CombinedAliasProjection.apply(sources, scopes, mapOf(alias to "Private nickname"))
            assertEquals("Original", displayed.single().transfers.single().displayName)
            val blocked = AuthorizedMediaInventorySnapshot.build(sources, scopes, "epoch")
            assertTrue(blocked.entries.isEmpty())
            assertFalse(media.stillAuthorizes(key, blocked))
            val search = UnifiedTransferCatalog.query(sources, UnifiedTransferQuery(search = "unrelated")) {
                error("Unresolved rows cannot look up earlier media titles")
            }
            assertTrue(search.transfers.isEmpty())
        }
    }

    @Test fun savedPinsAndRecentsDoNotFollowAReusedLocator() {
        val confirmed = snapshot(original)
        val previous = confirmed.single().transfers.single()
        val saved = TransferShortcuts.Snapshot(pins = listOf(previous.key), recent = listOf(previous.key))
        val replacement = original.copy(nativeReviewToken = "replacement", identityUnresolved = true)
        val provisional = snapshot(replacement)
        assertTrue(provisional.single().canClaimCompleteLiveInventory)
        val current = provisional.single().transfers.single()
        assertEquals(previous.key, current.key)
        assertEquals(false, current.metadataPending)
        for (entries in listOf(saved.pins, saved.recent)) {
            val key = entries.single()
            assertEquals(previous, TransferShortcuts.resolve(listOf(key), confirmed, 2L)[key])
            assertNull(TransferShortcuts.resolve(listOf(key), provisional, 2L)[key])
            val bound = snapshot(replacement.copy(identityUnresolved = false,
                verifiedV2Identity = TorrentIdentity(locator, "d".repeat(64))))
            assertNull(TransferShortcuts.resolve(listOf(key), bound, 2L)[key])
        }
    }

    @Test fun verifiedFullIdentitiesRestoreOnlyTheirOwnAliasesAndProgress() {
        val seen = mutableSetOf<String>()
        for (identity in listOf(null, TorrentIdentity(locator, "d".repeat(64)),
            TorrentIdentity(null, locator + "e".repeat(24)), TorrentIdentity(null, locator + "f".repeat(24)))) {
            val row = original.copy(verifiedV2Identity = identity)
            val sources = snapshot(row)
            val key = requireNotNull(localTransferKey(row))
            assertEquals(key, sources.single().transfers.single().privateRecordKey)
            assertTrue(seen.add(key.environment.value + key.storedIdentity()))
            val request = CombinedAliasProjection.requests(sources, scopes).single()
            assertEquals(key, request.key)
            val displayed = CombinedAliasProjection.apply(sources, scopes, mapOf(request to "Verified nickname"))
            assertEquals("Verified nickname", displayed.single().transfers.single().displayName)
            assertEquals(1, AuthorizedMediaInventorySnapshot.build(sources, scopes, "epoch").entries.size)
        }
    }
}
