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
    private val selected = listOf(0)
    private fun readCompletion(key: LocalCompletionWatches.Key): LocalCompletionObservation {
        assertEquals(LocalCompletionWatches.key(complete), key)
        return LocalCompletionObservation(complete, selected, verifiedFilesComplete = true)
    }

    @Test fun waitsForFinishedNativeStateAndDeliversAtMostOnce() {
        val watches = LocalCompletionWatches()
        assertFalse(watches.watch(complete, selected))
        assertFalse(watches.watch(downloading.copy(nativeReviewToken = ""), selected))
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(complete.copy(state = LocalTransferState.CHECKING)), ::readCompletion) {
            error("Checking progress must never deliver")
        }
        val delivered = ArrayList<Int>()
        repeat(2) { watches.observe(listOf(complete), ::readCompletion) { count -> delivered += count; true } }
        assertEquals(listOf(1), delivered)
        assertEquals(LocalCompletionWatches.Outcome.DELIVERED,
            watches.outcomes.value[LocalCompletionWatches.key(complete)])
    }

    @Test fun cancellationAndReplacementNeverDeliver() {
        val watches = LocalCompletionWatches()
        assertTrue(watches.watch(downloading, selected))
        watches.cancel(LocalCompletionWatches.key(downloading))
        watches.observe(listOf(complete), ::readCompletion) { error("A cancelled watch must never deliver") }
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(complete.copy(nativeReviewToken = "replacement")), ::readCompletion) {
            error("An old watch must never follow a replacement transfer")
        }
        assertTrue(watches.outcomes.value.isEmpty())
    }

    @Test fun byteSelectionChangeStopAndBlockedDeliveryNeverReplay() {
        val watches = LocalCompletionWatches()
        val key = LocalCompletionWatches.key(downloading)
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(complete.copy(wantedBytes = 101)), ::readCompletion) { error("Wanted bytes changed") }
        assertEquals(LocalCompletionWatches.Outcome.FILES_CHANGED, watches.outcomes.value[key])
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(downloading.copy(stopped = true)), ::readCompletion) { error("Stopped early") }
        assertEquals(LocalCompletionWatches.Outcome.STOPPED, watches.outcomes.value[key])
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(complete), ::readCompletion) { false }
        watches.observe(listOf(complete), ::readCompletion) { error("No replay after notification denial") }
        assertEquals(LocalCompletionWatches.Outcome.DELIVERY_BLOCKED, watches.outcomes.value[key])
    }

    @Test fun independentlyVerifiesCompletionForTheSameNativeFileSelection() {
        val watches = LocalCompletionWatches()
        val key = LocalCompletionWatches.key(downloading)
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(complete), { readCompletion(it).copy(verifiedFilesComplete = false) }) {
            error("Partial verified files must never deliver")
        }
        assertEquals(LocalCompletionWatches.Outcome.WATCHING, watches.outcomes.value[key])
        watches.observe(listOf(complete), { readCompletion(it).copy(selectedFiles = listOf(1)) }) {
            error("An equal-sized replacement is a different file selection")
        }
        assertEquals(LocalCompletionWatches.Outcome.FILES_CHANGED, watches.outcomes.value[key])
    }

    @Test fun cancellationDuringNativeVerificationRevokesThatObservation() {
        val watches = LocalCompletionWatches()
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(complete), { key ->
            watches.cancel(key)
            readCompletion(key)
        }) { error("A cancellation during verification must suppress delivery") }
        assertTrue(watches.outcomes.value.isEmpty())
    }

    @Test fun onlyOptedInVerifiedCompletionOffersEachSelectedHandoffOnce() {
        val watches = LocalCompletionWatches()
        val requested = mutableListOf<Pair<Long, CompletionHandoffKind>>()
        assertTrue(watches.watch(downloading, selected))
        watches.observe(listOf(complete), ::readCompletion, offerHandoffs = { requested += it }) { true }
        assertTrue(requested.isEmpty())
        assertTrue(watches.watch(downloading, selected,
            LocalCompletionWatches.Rule.DEFAULT.copy(offerWebhook = true, offerAndroidApp = true, offerPlexScan = true)))
        watches.observe(listOf(complete), { readCompletion(it).copy(verifiedFilesComplete = false) },
            offerHandoffs = { requested += it }) { true }
        assertTrue(requested.isEmpty())
        repeat(2) {
            watches.observe(listOf(complete), ::readCompletion, offerHandoffs = { requested += it }) { true }
        }
        assertEquals(listOf(CompletionHandoffKind.WEBHOOK, CompletionHandoffKind.ANDROID_APP, CompletionHandoffKind.PLEX_SCAN),
            requested.map { it.second })
        assertEquals(1, requested.map { it.first }.distinct().size)
    }

    @Test fun anOptedInFreshNativeFailurePostsOneJournaledNotificationAndNoHandoffs() {
        val watches = LocalCompletionWatches()
        val failureRule = LocalCompletionWatches.Rule("Download engine error", event = LocalCompletionWatches.Event.NATIVE_FAILURE)
        val candidate = downloading.copy(stopped = true, error = "Disk full", retryableError = true)
        assertTrue(watches.watch(downloading, selected, failureRule))
        val calls = mutableListOf<String>()
        repeat(2) {
            watches.observe(listOf(candidate), readCompletion = { error("An engine error cannot trigger completion") },
                offerHandoffs = { error("An engine error cannot offer an external action") },
                readFailure = { key ->
                    assertEquals(LocalCompletionWatches.key(candidate), key)
                    calls += "fresh read"
                    LocalCompletionObservation(candidate, selected, false)
                }, beforeFailureDelivery = { ids ->
                    assertEquals(1, ids.size)
                    calls += "record"
                    true
                }, deliverFailure = { count ->
                    assertEquals(1, count)
                    calls += "notify"
                    true
                }) { error("Completion notification must not be submitted") }
        }
        assertEquals(listOf("fresh read", "record", "notify"), calls)
        assertEquals(LocalCompletionWatches.Outcome.FAILURE_DELIVERED, watches.outcomes.value[LocalCompletionWatches.key(candidate)])
        assertThrows(IllegalArgumentException::class.java) { failureRule.copy(offerWebhook = true) }
    }

    @Test fun replacementSelectionRefusedErrorAndUnknownFailureSubmissionCannotNotify() {
        val watches = LocalCompletionWatches()
        val rule = LocalCompletionWatches.Rule("Download engine error", event = LocalCompletionWatches.Event.NATIVE_FAILURE)
        val key = LocalCompletionWatches.key(downloading)
        val failure = downloading.copy(error = "Disk full", stopped = true, retryableError = true)
        fun observe(row: LocalTransferStatus, confirmed: (LocalCompletionWatches.Key) -> LocalCompletionObservation?) {
            watches.observe(listOf(row), readCompletion = { error("No completed files") }, readFailure = confirmed,
                beforeFailureDelivery = { false }, deliverFailure = { error("Nothing may be submitted") }) { error("No completion") }
        }
        assertTrue(watches.watch(downloading, selected, rule))
        observe(failure.copy(retryableError = false)) { error("Policy refusals are outside the engine error trigger") }
        assertEquals(LocalCompletionWatches.Outcome.STOPPED, watches.outcomes.value[key])
        assertTrue(watches.watch(downloading, selected, rule))
        observe(failure) { LocalCompletionObservation(failure, listOf(1), false) }
        assertEquals(LocalCompletionWatches.Outcome.FILES_CHANGED, watches.outcomes.value[key])
        assertTrue(watches.watch(downloading, selected, rule))
        observe(failure) { LocalCompletionObservation(failure.copy(nativeReviewToken = "replacement"), selected, false) }
        assertEquals(LocalCompletionWatches.Outcome.FAILURE_UNVERIFIED, watches.outcomes.value[key])
        assertTrue(watches.watch(downloading, selected, rule))
        observe(failure) { LocalCompletionObservation(failure, selected, false) }
        assertEquals(LocalCompletionWatches.Outcome.FAILURE_DELIVERY_BLOCKED, watches.outcomes.value[key])
        observe(failure) { error("An unconfirmed notification cannot replay") }
    }
}
