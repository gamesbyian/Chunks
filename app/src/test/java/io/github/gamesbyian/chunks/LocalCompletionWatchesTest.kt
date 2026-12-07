package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.*
import org.junit.Test

class LocalCompletionWatchesTest {
    private val downloading = LocalTransferStatus(
        infoHash = "a".repeat(40), name = "Fixture", state = LocalTransferState.DOWNLOADING,
        stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
        payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture",
        error = null, nativeReviewToken = "native-generation"
    )
    private val complete = downloading.copy(
        state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000
    )

    @Test fun waitsForFinishedNativeStateAndDeliversAtMostOnce() {
        val watches = LocalCompletionWatches()
        assertFalse(watches.watch(complete))
        assertFalse(watches.watch(downloading.copy(nativeReviewToken = "")))
        assertTrue(watches.watch(downloading))
        watches.observe(listOf(complete.copy(state = LocalTransferState.CHECKING))) {
            error("Checking progress must never deliver")
        }
        val delivered = ArrayList<Int>()
        repeat(2) { watches.observe(listOf(complete)) { count -> delivered += count; true } }
        assertEquals(listOf(1), delivered)
        assertEquals(LocalCompletionWatches.Outcome.DELIVERED,
            watches.outcomes.value[LocalCompletionWatches.key(complete)])
    }

    @Test fun cancellationAndReplacementNeverDeliver() {
        val watches = LocalCompletionWatches()
        assertTrue(watches.watch(downloading))
        watches.cancel(LocalCompletionWatches.key(downloading))
        watches.observe(listOf(complete)) { error("A cancelled watch must never deliver") }
        assertTrue(watches.watch(downloading))
        watches.observe(listOf(complete.copy(nativeReviewToken = "replacement"))) {
            error("An old watch must never follow a replacement transfer")
        }
        assertTrue(watches.outcomes.value.isEmpty())
    }

    @Test fun byteSelectionChangeStopAndBlockedDeliveryNeverReplay() {
        val watches = LocalCompletionWatches()
        val key = LocalCompletionWatches.key(downloading)
        assertTrue(watches.watch(downloading))
        watches.observe(listOf(complete.copy(wantedBytes = 101))) { error("Wanted bytes changed") }
        assertEquals(LocalCompletionWatches.Outcome.FILES_CHANGED, watches.outcomes.value[key])
        assertTrue(watches.watch(downloading))
        watches.observe(listOf(downloading.copy(stopped = true))) { error("Stopped early") }
        assertEquals(LocalCompletionWatches.Outcome.STOPPED, watches.outcomes.value[key])
        assertTrue(watches.watch(downloading))
        watches.observe(listOf(complete)) { false }
        watches.observe(listOf(complete)) { error("No replay after notification denial") }
        assertEquals(LocalCompletionWatches.Outcome.DELIVERY_BLOCKED, watches.outcomes.value[key])
    }
}
