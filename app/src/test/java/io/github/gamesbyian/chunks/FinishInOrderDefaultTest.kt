package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opt-in Finish in Order default for new Adds (#415): off, per scope, no policy side effects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FinishInOrderDefaultTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "0123456789abcdef0123456789abcdef01234567"

    @Test fun offUntilChosenAndScopedToOneEnvironment() {
        val local = FinishInOrderStore(context)
        val server = FinishInOrderStore(context, "https://host.example/RPC2\u0000user")
        assertFalse(local.defaultForNewAdds())
        assertTrue(local.setDefaultForNewAdds(true))
        assertTrue(FinishInOrderStore(context).defaultForNewAdds())
        assertFalse(server.defaultForNewAdds())
        assertTrue(local.setDefaultForNewAdds(false))
        assertFalse(FinishInOrderStore(context).defaultForNewAdds())
    }

    @Test fun portableCategoryDefaultsShareOneExactScopeAndSettleTogether() {
        val local = FinishInOrderStore(context)
        val remote = FinishInOrderStore(context, "https://host.example/RPC2\u0000user")
        val video = FinishOrderCategory.VIDEO
        val audio = FinishOrderCategory.AUDIO
        val initial = mapOf(video to true, audio to false)
        assertTrue(local.saveCategoryDefaults(emptyMap(), initial))
        assertEquals(initial, FinishInOrderStore(context).categoryDefaults())
        assertEquals(emptyMap<FinishOrderCategory, Boolean>(), remote.categoryDefaults())

        assertTrue(local.saveCategoryDefault(video, true, false))
        assertFalse(local.saveCategoryDefaults(initial, mapOf(audio to true)))
        assertEquals(mapOf(video to false, audio to false), local.categoryDefaults())
        val current = requireNotNull(local.categoryDefaults())
        assertTrue(local.saveCategoryDefaults(current, mapOf(audio to true)))
        assertEquals(mapOf(audio to true), local.categoryDefaults())
        assertNull(local.categoryDefault(video))
        assertNull(local.get(hash))
    }

    @Test fun choosingTheDefaultCreatesNoPolicyOrRequest() {
        val local = FinishInOrderStore(context)
        assertTrue(local.setDefaultForNewAdds(true))
        assertNull(local.get(hash))
        assertTrue(local.afterMetadataRequests().isEmpty())
    }

    @Test fun deferredOrderCannotPassToAnotherAddOfTheSamePair() {
        val store = FinishInOrderStore(context)
        val full = TorrentIdentity(hash, "b".repeat(64))
        val id = "d".repeat(32)
        assertTrue(store.requestAfterMetadata(hash, full.v2, id))
        val reopened = FinishInOrderStore(context)
        assertEquals(setOf(hash), reopened.afterMetadataRequests())
        assertNull(reopened.matchingRequest(hash, full))
        assertNull(reopened.matchingRequest(hash, full, "a".repeat(32)))
        assertNull(reopened.matchingRequest(hash, null, id))
        val exact = requireNotNull(reopened.matchingRequest(hash, full, id))
        assertTrue(reopened.clearAfterMetadata(exact))
        assertTrue(reopened.afterMetadataRequests().isEmpty())
    }

    @Test fun requestsThatCanNeverApplyToTheSettledRegistrationStopBlocking() {
        val store = FinishInOrderStore(context)
        val id = "d".repeat(32)
        assertTrue(store.requestAfterMetadata(hash))
        assertTrue(store.holdsSnapshotPriorities(hash, null))
        // The settled registration carries this ID: the older unbound request is dropped.
        assertTrue(store.clearUnmatchable(hash, id))
        assertTrue(store.afterMetadataRequests().isEmpty())
        assertFalse(store.holdsSnapshotPriorities(hash, null))
        // A request bound to the registration's own ID stays; one for another hash is untouched.
        val other = "1".repeat(40)
        assertTrue(store.requestAfterMetadata(hash, null, id))
        assertTrue(store.requestAfterMetadata(other))
        assertTrue(store.clearUnmatchable(hash, id))
        assertEquals(setOf(hash, other), store.afterMetadataRequests())
        // An unordered re-add ("" ID) leaves the bound request unable to apply.
        assertTrue(store.clearUnmatchable(hash, ""))
        assertEquals(setOf(other), store.afterMetadataRequests())
        assertTrue(store.clearAfterMetadata(other))
    }

    @Test fun delayedMagnetOrderRequiresBothReviewedTopicsAcrossReopen() {
        val store = FinishInOrderStore(context)
        val second = "b".repeat(64)
        assertTrue(store.requestAfterMetadata(hash, second))
        val reopened = FinishInOrderStore(context)
        assertEquals(setOf(hash), reopened.afterMetadataRequests())
        assertNull(reopened.matchingRequest(hash, null))
        assertNull(reopened.matchingRequest(hash, TorrentIdentity(hash, "c".repeat(64))))
        assertFalse(reopened.requestAfterMetadata(hash))
        assertTrue(reopened.clearAfterMetadata(hash))
        val reviewed = TorrentIdentity(hash, second)
        assertEquals(reviewed.encode(), reopened.matchingRequest(hash, reviewed))
        assertTrue(reopened.clearAfterMetadata(reviewed.encode()))
        assertTrue(reopened.afterMetadataRequests().isEmpty())
        assertTrue(reopened.requestAfterMetadata(hash))
        assertEquals(hash, reopened.matchingRequest(hash, null))
        assertTrue(reopened.clearAfterMetadata(hash))
    }

    @Test fun aPendingHybridPriorityChangeIsNeverReplayedUnderEitherAlias() {
        val store = FinishInOrderStore(context)
        val second = "b".repeat(64)
        val owner = TorrentIdentity(hash, second).encode()
        val pending = FinishInOrderRecord(FinishInOrderPlanner.Policy(FinishInOrderPlanner.Mode.BALANCED,
            listOf(FinishInOrderPlanner.OrderedFile(0, "a", 8), FinishInOrderPlanner.OrderedFile(1, "b", 16))),
            pending = listOf(FinishInOrderPlanner.Change(0, 4, 7)))
        val legacy = pending.copy(pending = emptyList())
        assertTrue(store.save(hash, legacy))
        assertNull(store.get(owner))
        assertTrue(store.save(owner, pending))
        val reopened = FinishInOrderStore(context)
        assertFalse(reopened.saveNew(owner, legacy))
        assertEquals(pending, reopened.get(owner))
        assertNull(reopened.get(TorrentIdentity(hash, "c".repeat(64)).encode()))
        assertNull(reopened.get(second))
        assertEquals(legacy, reopened.get(hash.uppercase()))
        assertTrue(reopened.remove(hash))
        assertEquals(pending, reopened.get(owner))
        assertTrue(reopened.remove(owner))
    }

    @Test fun localSchedulingFindsExactLegacyAndHybridPoliciesWithoutBorrowingRemoteWork() {
        val local = FinishInOrderStore(context)
        val remote = FinishInOrderStore(context, "https://host.example/RPC2\u0000user")
        val row = LocalTransferStatus(hash, "Fixture", LocalTransferState.DOWNLOADING,
            false, 0, 24L, 0L, 0L, 0L, 0, "/downloads", null)
        val record = FinishInOrderRecord(FinishInOrderPlanner.Policy(FinishInOrderPlanner.Mode.BALANCED,
            listOf(FinishInOrderPlanner.OrderedFile(0, "a", 8), FinishInOrderPlanner.OrderedFile(1, "b", 16))))
        assertTrue(remote.save(hash, record))
        assertTrue(local.localScheduled(listOf(row)) { true }.isEmpty())

        assertTrue(local.save(hash, record))
        val prefs = context.getSharedPreferences("chunks_finish_in_order_v1", 0)
        val ownerKey = "owner_" + privateTransferRecordKey(TransferCollectionStore.LOCAL_ENGINE_SCOPE, hash)
        assertTrue(prefs.edit().remove(ownerKey).commit())
        assertEquals(listOf(hash to row), local.localScheduled(listOf(row)) { true })
        assertTrue(prefs.contains(ownerKey))

        val pair = TorrentIdentity(hash, "b".repeat(64))
        val hybrid = row.copy(verifiedV2Identity = pair)
        assertTrue(local.localScheduled(listOf(hybrid)) { true }.isEmpty())
        assertTrue(local.save(pair.encode(), record.copy(finished = true,
            pending = listOf(FinishInOrderPlanner.Change(0, 4, 7)))))
        assertEquals(listOf(pair.encode() to hybrid), local.localScheduled(listOf(hybrid)) { true })
        assertTrue(local.localScheduled(listOf(hybrid.copy(selectionHeld = true))) { true }.isEmpty())
        assertTrue(local.localScheduled(listOf(hybrid)) { false }.isEmpty())
    }

    @Test fun categoryOverridesAreScopedReversibleAndOnlyApplyToClearFileSets() {
        val tv = FinishOrderCategory.EPISODES
        assertEquals(tv, FinishOrderCategory.classify(listOf("Show.S01E01.mkv", "Show.S01E01.srt", "Show.S01E02.mkv")))
        assertNull(FinishOrderCategory.classify(listOf("Show.S01E01.mkv", "Show.S01E01.srt")))
        assertNull(FinishOrderCategory.classify(listOf("1.mp3", "2.mkv")))
        assertNull(FinishOrderCategory.classify(listOf("1.mp3", "2.mp3", "tool.exe")))
        assertEquals(FinishOrderCategory.AUDIO, FinishOrderCategory.classify(listOf("1.mp3", "2.flac")))
        val store = FinishInOrderStore(context)
        assertTrue(store.saveCategoryDefault(tv, null, true))
        val reopened = FinishInOrderStore(context)
        assertTrue(reopened.forReview(tv, false))
        assertFalse(reopened.forReview(null, false))
        assertFalse(FinishInOrderStore(context, "server").forReview(tv, false))
        assertFalse(store.saveCategoryDefault(tv, null, false))
        assertTrue(store.saveCategoryDefault(tv, true, false))
        assertFalse(reopened.forReview(tv, true))
        assertTrue(reopened.saveCategoryDefault(tv, false, null))
        assertTrue(store.forReview(tv, true))
        assertFalse(store.forReview(tv, false))
        assertNull(store.get(hash))
        assertTrue(store.afterMetadataRequests().isEmpty())
    }
}
