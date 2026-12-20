package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RoutingHistoryTest {
    private val root = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().noBackupFilesDir
    private val hash = "a".repeat(40)
    private val row = ClientTorrent(hash, "example", ClientRunState.STOPPED, null, null, null, null, null)

    @Test fun exactDirectionAndLateReadsCannotOverwriteNewAttempts() {
        val history = RoutingHistory(root, "one", "two", hash)
        val first = requireNotNull(history.begin(RoutingHistory.Match.SUGGESTED))
        val reopened = RoutingHistory(root, "one", "two", hash)
        assertEquals(first, reopened.read().getOrThrow())
        assertNull(RoutingHistory(root, "two", "one", hash).read().getOrThrow())
        assertNull(RoutingHistory(root, "one", "other", hash).read().getOrThrow())
        val next = requireNotNull(reopened.begin(RoutingHistory.Match.OVERRIDE))
        assertFalse(history.update(first, seen = RoutingHistory.Seen.BOTH))
        assertTrue(history.update(next, seen = RoutingHistory.Seen.TARGET_ONLY))
        val saved = requireNotNull(reopened.read().getOrThrow())
        assertEquals(RoutingHistory.Seen.TARGET_ONLY, saved.seen)
        assertEquals(RoutingHistory.Copy.REQUESTED, saved.copy)
    }

    @Test fun bothOwnersMustRemainCurrentBetweenReads() = runBlocking {
        var active = true
        assertNull(RoutingHistory.inspect(hash, { active }, { active = false; row }, { error("Withdrawn") }))
        assertNull(RoutingHistory.inspect(hash, { true }, { row.copy(hash = "b".repeat(40)) }, { error("Wrong owner") }))
        assertEquals(RoutingHistory.Seen.BOTH, RoutingHistory.inspect(hash, { true }, { row }, { row }))
        assertEquals(RoutingHistory.Seen.SOURCE_ONLY, RoutingHistory.inspect(hash, { true }, { row }, { null }))
        assertEquals(RoutingHistory.Seen.TARGET_ONLY, RoutingHistory.inspect(hash, { true }, { null }, { row }))
        assertEquals(RoutingHistory.Seen.NEITHER, RoutingHistory.inspect(hash, { true }, { null }, { null }))
    }

    @Test fun automaticEvidencePrecedesSettlementAndAnUnknownResultBlocksAnotherGrant() {
        val history = RoutingHistory(root, "one", "two", hash)
        val first = requireNotNull(history.begin(RoutingHistory.Match.AUTOMATIC))
        assertNull(history.begin(RoutingHistory.Match.AUTOMATIC))
        assertFalse(history.settle(first, RoutingHistory.Copy.VERIFIED, null))
        val proof = io.github.gamesbyian.chunks.rpc.LateRoute.Evidence(5,
            io.github.gamesbyian.chunks.model.SmartRoutingPreview.Kind.MUSIC, 93, "1".repeat(64), "2".repeat(64))
        assertTrue(history.record(first, proof))
        assertFalse(history.record(first, proof))
        val reopened = RoutingHistory(root, "one", "two", hash)
        val observed = reopened.read().getOrThrow()!!
        assertEquals(proof, observed.evidence)
        assertTrue(reopened.update(observed, seen = RoutingHistory.Seen.BOTH))
        assertTrue(history.settle(first, RoutingHistory.Copy.VERIFIED, TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET))
        assertFalse(history.settle(first, RoutingHistory.Copy.REFUSED, null))
        val done = reopened.read().getOrThrow()!!
        assertEquals(RoutingHistory.Seen.BOTH, done.seen)
        assertEquals(TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET, done.alias)
        assertNull(reopened.begin(RoutingHistory.Match.AUTOMATIC))
        val manual = requireNotNull(reopened.begin(RoutingHistory.Match.MANUAL))
        assertTrue(history.settle(manual, RoutingHistory.Copy.REFUSED, null))
        assertEquals(done, reopened.earlierAutomatic().getOrThrow())
        assertNull(RoutingHistory(root, "one", "two", hash).begin(RoutingHistory.Match.AUTOMATIC))
        assertNull(RoutingHistory.decode("1|${first.id}|1|MANUAL|REQUESTED|UNCHECKED|0").evidence)
    }
}
