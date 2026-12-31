package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UniversalAddSource
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Server aliases use endpoint + exact authenticated username, not a trimmed principal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferAliasStoreExactPrincipalTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = context.getSharedPreferences("chunks_display_aliases_v1", Context.MODE_PRIVATE)
    /** Stored names only; the store also numbers its writes. */
    private val names get() = prefs.all.keys.count { it.startsWith("alias_") }
    private val endpoint = "https://seed.example/RPC2"
    private val hash = "ab".repeat(20)
    private val alice = endpoint + "\u0000alice"
    private val aliceSpace = endpoint + "\u0000alice "
    private val emptyUser = endpoint + "\u0000"
    private val blankUser = endpoint + "\u0000 "

    @Before fun before() { prefs.edit().clear().commit() }
    @After fun after() { prefs.edit().clear().commit() }

    @Test fun protocolDocumentNamesRequireTheWholeObservedDefinitionAndNeverReplaceManualEdits() {
        val profile = EnvironmentId("qbit-one")
        val scope = ProtocolAliasScope.of(profile.value)
        val store = TransferAliasStore(context)
        val second = "c".repeat(64)
        val pure = TorrentIdentity(null, second)
        val pair = TorrentIdentity(hash, second)
        val document = UniversalAddSource.protocolDefinition(byteArrayOf(1), pair)
        val magnet = UniversalAddSource.protocolMagnet("magnet:?xt=urn:btmh:1220$second", pure)
        assertFalse(store.saveVerifiedProtocolDocumentAlias(profile, magnet, pure, "Pending"))
        assertFalse(store.saveVerifiedProtocolDocumentAlias(profile, document, pure, "Partial"))
        assertFalse(store.saveVerifiedProtocolDocumentAlias(profile, document, pair.copy(v2 = "d".repeat(64)), "Different"))
        assertTrue(store.saveVerifiedProtocolDocumentAlias(profile, document, pair, "Pair"))
        assertNull(store.get(scope, hash))
        assertNull(store.get(scope, second.take(40)))
        assertNull(store.get(scope, second))
        assertNull(store.get(ProtocolAliasScope.of("qbit-two"), pair.encode()))
        assertTrue(store.saveVerifiedProtocolDocumentAlias(profile,
            UniversalAddSource.protocolDefinition(byteArrayOf(2), pure), pure, "Pure"))
        assertTrue(store.save(scope, pair.encode(), "Manual"))
        assertFalse(store.saveVerifiedProtocolDocumentAlias(profile, document, pair, "Retry"))
        val first = CombinedAliasRequest(UnifiedTransferKey.verified(profile, pair), scope)
        val other = CombinedAliasRequest(UnifiedTransferKey.verified(profile, pure), scope)
        assertEquals(mapOf(first to "Manual", other to "Pure"),
            TransferAliasStore(context).getBatch(setOf(first, other)))
    }

    @Test fun localHybridAliasesAndPendingNamesRequireBothDigestsAndManualEditsWin() {
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val store = TransferAliasStore(context)
        val pair = io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "c".repeat(64))
        val other = pair.copy(v2 = "d".repeat(64))
        assertTrue(store.save(scope, hash, "Old single digest"))
        assertTrue(store.stageMagnetAlias(pair, "Two topics"))
        assertEquals("Old single digest", store.get(scope, hash))
        assertNull(store.get(scope, other.encode()))
        assertNull(store.get(scope, requireNotNull(pair.v2)))
        assertFalse(store.saveVerifiedLocalBep52Alias(pair, "Snapshot must not replace pending"))
        val pure = pair.copy(v1 = null)
        assertTrue(store.saveVerifiedLocalBep52Alias(pure, "Pure label"))
        assertFalse(store.saveVerifiedLocalBep52Alias(pure, "Changed"))
        assertTrue(store.saveVerifiedLocalBep52Alias(other, "Other label"))
        assertEquals("Pure label", store.get(scope, requireNotNull(pure.v2)))
        assertEquals("Other label", store.get(scope, other.encode()))
        assertEquals("Old single digest", store.get(scope, hash))
        val request = CombinedAliasRequest(UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, pair), scope)
        assertEquals("Two topics", TransferAliasStore(context).getBatch(setOf(request))[request])
        assertTrue(store.save(scope, pair.encode(), "Manual"))
        assertFalse(store.stageMagnetAlias(pair, "Retry"))
        assertEquals("Manual", store.get(scope, pair.encode()))
        assertTrue(store.save(scope, pair.encode(), null))
        assertNull(store.get(scope, pair.encode()))
        assertTrue(store.saveVerifiedNewAddAlias(scope, pair.encode(), "Verified"))
        assertFalse(store.saveVerifiedNewAddAlias(alice, pair.encode(), "Wrong client"))
        assertEquals("Old single digest", store.get(scope, hash))
        assertEquals("Verified", store.get(scope, pair.encode()))
    }

    @Test fun copyingEarlierLocalLabelRequiresTheSameVerifiedPairRegistrationAndBothUnchangedRecords() {
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val store = TransferAliasStore(context)
        val pair = io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "b".repeat(64))
        val owner = io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes(pair, "job-A")
        assertTrue(store.save(alice, hash, "Other account"))
        assertNull(store.earlierAlias(owner))
        assertTrue(store.save(scope, hash, "My earlier name"))
        assertNull(store.earlierAlias(owner.copy(identity = pair.copy(v2 = null))))
        assertNull(store.earlierAlias(owner.copy(identity = pair.copy(v1 = null, v2 = hash + "a".repeat(24)))))
        val review = requireNotNull(store.earlierAlias(owner))
        assertEquals("My earlier name", review.label)
        assertNull(store.get(scope, pair.encode()))
        assertFalse(store.copyEarlierAlias(review, null))
        assertFalse(store.copyEarlierAlias(review, owner.copy(nativeRegistration = "job-B")))
        assertFalse(store.copyEarlierAlias(review, owner.copy(identity = pair.copy(v2 = "c".repeat(64)))))
        val editor = TransferAliasStore(context)
        assertTrue(editor.save(scope, hash, "Edited"))
        assertFalse(store.copyEarlierAlias(review, owner))
        val edited = requireNotNull(store.earlierAlias(owner))
        assertTrue(editor.stageMagnetAlias(pair, "Pending"))
        assertFalse(store.copyEarlierAlias(edited, owner))
        assertEquals("Pending", store.get(scope, pair.encode()))
        assertTrue(editor.save(scope, pair.encode(), "Manual"))
        assertFalse(store.copyEarlierAlias(edited, owner))
        assertEquals("Manual", store.get(scope, pair.encode()))
        assertTrue(editor.save(scope, pair.encode(), null))
        val latest = requireNotNull(store.earlierAlias(owner))
        assertFalse(store.copyEarlierAlias(latest, owner) { false })
        assertEquals(latest.label, store.earlierAlias(owner)?.label)
        assertTrue(store.copyEarlierAlias(latest, owner))
        assertFalse(store.copyEarlierAlias(edited, owner))
        assertEquals("Edited", TransferAliasStore(context).get(scope, pair.encode()))
        assertEquals("Edited", store.get(scope, hash))
        assertEquals("Other account", store.get(alice, hash))
    }

    @Test fun trailingSpaceIsPartOfPrincipalIdentityForSameTorrentAndEndpoint() {
        val store = TransferAliasStore(context)
        assertTrue(store.save(alice, hash, "Account Alice"))
        assertNull(store.get(aliceSpace, hash))
        assertTrue(store.save(aliceSpace, hash, "Account Alice Space"))
        assertEquals("Account Alice", store.get(alice, hash))
        assertEquals("Account Alice Space", store.get(aliceSpace, hash))
        assertEquals(2, names)
        // A change on one account must never erase another account's alias.
        assertTrue(store.save(alice, hash, null))
        assertNull(store.get(alice, hash))
        assertEquals("Account Alice Space", store.get(aliceSpace, hash))
    }

    @Test fun emptyUsernameAndSingleWhitespaceUsernameNeverShareAlias() {
        val store = TransferAliasStore(context)
        assertTrue(store.save(emptyUser, hash, "Empty user"))
        assertNull(store.get(blankUser, hash))
        assertTrue(store.save(blankUser, hash, "Space user"))
        assertEquals("Empty user", store.get(emptyUser, hash))
        assertEquals("Space user", store.get(blankUser, hash))
    }

    @Test fun combinedBatchProjectionUsesSameExactPrincipalKeys() {
        val store = TransferAliasStore(context)
        assertTrue(store.save(alice, hash, "Exact account"))
        assertTrue(store.save(aliceSpace, hash, "Whitespace account"))
        val a = CombinedAliasRequest(UnifiedTransferKey.of(
            EnvironmentSnapshots.serverId(endpoint, "alice"), hash), alice)
        val b = CombinedAliasRequest(UnifiedTransferKey.of(
            EnvironmentSnapshots.serverId(endpoint, "alice "), hash), aliceSpace)
        assertEquals(mapOf(a to "Exact account", b to "Whitespace account"),
            store.getBatch(setOf(a, b)))
    }

    @Test fun inventoryBatchPreservesExactScopeAndHashSpellings() {
        val store = TransferAliasStore(context)
        val otherHash = "cd".repeat(20)
        val originalSpelling = hash.uppercase()
        assertTrue(store.save(alice, hash, "Exact account"))
        assertTrue(store.save(aliceSpace, hash, "Whitespace account"))
        assertTrue(store.save(alice, otherHash, "Another transfer"))
        var visited = 0
        assertEquals(mapOf(originalSpelling to "Exact account", otherHash to "Another transfer"),
            store.getBatch(alice, setOf(originalSpelling, otherHash, "ef".repeat(20))) { visited++ })
        assertEquals(3, visited)
        assertEquals(mapOf(originalSpelling to "Whitespace account"),
            store.getBatch(aliceSpace, setOf(originalSpelling, otherHash)) {})
        assertEquals(emptyMap<String, String>(), store.getBatch("", setOf(hash)) {})
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            store.getBatch(alice, setOf(hash)) { throw kotlinx.coroutines.CancellationException() }
        }
    }

    @Test fun verifiedMoveCarriesDisplayAliasToExactAccountWithoutMutatingSource() {
        val store = TransferAliasStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        assertTrue(store.save(local, hash, "My personal title"))
        assertEquals(TransferAliasStore.MoveAliasCarry.COPIED,
            store.carryVerifiedMoveAlias(local, alice, hash))
        assertEquals("My personal title", store.get(alice, hash))
        assertEquals("My personal title", store.get(local, hash))
        assertNull(store.get(aliceSpace, hash))
        assertEquals(2, names)
    }

    @Test fun existingDestinationAliasAlwaysWinsEvenAcrossIndependentStoreWrappers() {
        val source = TransferAliasStore(context)
        val target = TransferAliasStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        assertTrue(source.save(alice, hash, "Source title"))
        assertTrue(target.save(local, hash, "My newer local title"))
        assertEquals(TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET,
            source.carryVerifiedMoveAlias(alice, local, hash))
        assertEquals("My newer local title", target.get(local, hash))
        assertEquals("Source title", source.get(alice, hash))
    }

    @Test fun exactUsernameWhitespaceNeverCarriesWrongAccountsAlias() {
        val store = TransferAliasStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        assertTrue(store.save(alice, hash, "Only Alice"))
        assertEquals(TransferAliasStore.MoveAliasCarry.SOURCE_UNSET,
            store.carryVerifiedMoveAlias(aliceSpace, local, hash))
        assertNull(store.get(local, hash))
        assertTrue(store.save(aliceSpace, hash, "Alice space"))
        assertEquals(TransferAliasStore.MoveAliasCarry.COPIED,
            store.carryVerifiedMoveAlias(aliceSpace, local, hash))
        assertEquals("Alice space", store.get(local, hash))
        assertEquals("Only Alice", store.get(alice, hash))
    }

    @Test fun failedOrAmbiguousAliasCarryNeverOverwritesAnyPreference() {
        val store = TransferAliasStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        assertTrue(store.save(alice, hash, "Original"))
        assertEquals(TransferAliasStore.MoveAliasCarry.FAILED,
            store.carryVerifiedMoveAlias(alice, local, "not-a-v1-infohash"))
        assertEquals(TransferAliasStore.MoveAliasCarry.FAILED,
            store.carryVerifiedMoveAlias(alice + 0.toChar() + "ambiguous", local, hash))
        assertEquals(TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET,
            store.carryVerifiedMoveAlias(alice, alice, hash))
        assertEquals(1, names)
        assertNull(store.get(local, hash))
    }

    @Test fun malformedMultiSeparatorAccountScopeIsRejectedWithoutAWrite() {
        val store = TransferAliasStore(context)
        assertThrows(IllegalArgumentException::class.java) {
            store.save(endpoint + "\u0000alice\u0000bob", hash, "Ambiguous")
        }
        assertTrue(prefs.all.isEmpty())
    }
}
