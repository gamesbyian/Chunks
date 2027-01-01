package io.github.gamesbyian.chunks.combined

import androidx.compose.runtime.mutableStateOf
import io.github.gamesbyian.chunks.CombinedSavedProfile
import io.github.gamesbyian.chunks.RemoteInventoryRefresh
import io.github.gamesbyian.chunks.SavedServerListing
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SavedServerReaderTest {
    private val id = EnvironmentId("c1".repeat(32))
    private val account = "https://seedbox.example/RPC2\u0000user"
    private var active = mapOf(id to account)
    private var reads = 0
    private val state = mutableStateOf<Map<EnvironmentId, SavedServerListing>>(emptyMap())

    private fun TestScope.reader() = SavedServerReader(state, { active }, this,
        io = StandardTestDispatcher(testScheduler), elapsed = { testScheduler.currentTime }, wallClock = { 5_000 })

    private fun profile(answer: suspend () -> List<RemoteTransfer>) =
        CombinedSavedProfile(id.value, "Seedbox", aliasScope = account, listOnly = { reads++; answer() })

    @Test fun aReadIsPublishedAndNotRepeatedWhileItRuns() = runTest {
        val reader = reader()
        val answer = CompletableDeferred<List<RemoteTransfer>>()
        val profile = profile { answer.await() }
        reader.load(listOf(profile))
        assertTrue(reader.listings.getValue(id).loading)
        testScheduler.runCurrent()
        reader.load(listOf(profile))
        answer.complete(emptyList())
        advanceUntilIdle()
        assertEquals(1, reads)
        assertEquals(5_000L, reader.listings.getValue(id).observedAtEpochMillis)
        assertFalse(reader.listings.getValue(id).loading)
    }

    @Test fun anAnswerForAnAccountThatIsNoLongerOpenIsDropped() = runTest {
        val reader = reader()
        val answer = CompletableDeferred<List<RemoteTransfer>>()
        reader.load(listOf(profile { answer.await() }))
        testScheduler.runCurrent()
        active = emptyMap()
        reader.retire(evidencePending = false, verified = mapOf(id to account))
        answer.complete(emptyList())
        advanceUntilIdle()
        assertNull(reader.listings[id])
    }

    @Test fun aFailureKeepsTheLastRowsAndDelaysTheNextAutomaticRead() = runTest {
        val reader = reader()
        var fail = false
        val profile = profile { if (fail) throw java.net.ConnectException() else emptyList() }
        assertEquals(listOf(profile), reader.due(listOf(profile), 0, RemoteInventoryRefresh.ADAPTIVE))
        reader.load(listOf(profile))
        advanceUntilIdle()
        fail = true
        reader.load(listOf(profile), replace = true)
        advanceUntilIdle()
        val failed = reader.listings.getValue(id)
        assertEquals(1, failed.failures)
        assertEquals(5_000L, failed.observedAtEpochMillis)
        assertTrue(reader.due(listOf(profile), testScheduler.currentTime + 1, RemoteInventoryRefresh.ADAPTIVE).isEmpty())
    }

    @Test fun aRetainedListIsKeptUnshownOnlyWhileTheLockModesAreRead() = runTest {
        val reader = reader()
        reader.load(listOf(profile { emptyList() }))
        advanceUntilIdle()
        active = emptyMap()
        reader.retire(evidencePending = true, verified = mapOf(id to account))
        assertTrue(id in reader.listings)
        reader.retire(evidencePending = false, verified = mapOf(id to account))
        assertTrue(reader.listings.isEmpty())
    }
}
