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
}
