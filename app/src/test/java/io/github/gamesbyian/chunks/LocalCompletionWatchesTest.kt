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

    @Test fun sparseWatchesStillRequireOneExactRowBeforeIndependentVerification() {
        val watches = LocalCompletionWatches()
        assertTrue(watches.watch(downloading, selected))
        val key = LocalCompletionWatches.key(complete)
        val others = (1..4_096).map { index -> complete.copy(infoHash = index.toString(16).padStart(40, '0')) }
        val originalCentre = watches.centre.value
        watches.observe(others + listOf(complete, complete), {
            error("An ambiguous watched row must not be verified")
        }) {
            error("An ambiguous watched row must not deliver")
        }
        assertSame(originalCentre, watches.centre.value)
        assertEquals(LocalCompletionWatches.Outcome.WATCHING, watches.outcomes.value[key])
        var reads = 0
        watches.observe(others + complete, { request -> reads++; readCompletion(request) }) { it == 1 }
        assertEquals(1, reads)
        assertEquals(LocalCompletionWatches.Outcome.DELIVERED, watches.outcomes.value[key])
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

    @Test fun watchDoesNotFollowAChangedFolderOrAnotherV2TopicAtTheSameLocator() {
        val id = io.github.gamesbyian.chunks.model.TorrentIdentity(null, downloading.infoHash + "b".repeat(24))
        val start = downloading.copy(verifiedV2Identity = id)
        val end = complete.copy(verifiedV2Identity = id)
        assertFalse(LocalCompletionWatches.canWatch(start.copy(identityUnresolved = true)))
        for (changed in listOf(end.copy(savePath = "/changed"),
            end.copy(verifiedV2Identity = id.copy(v2 = downloading.infoHash + "c".repeat(24))),
            end.copy(identityUnresolved = true), complete)) {
            val watches = LocalCompletionWatches()
            assertTrue(watches.watch(start, selected))
            watches.observe(listOf(end), { LocalCompletionObservation(changed, selected, true) }) {
                error("Cannot deliver for a changed registration")
            }
            assertNotEquals(LocalCompletionWatches.Outcome.DELIVERED, watches.outcomes.value[LocalCompletionWatches.key(start)])
        }
    }

    @Test fun engineErrorRuleRejectsOtherSelectionsPolicyStopsAndHandoffs() {
        val rule = LocalCompletionWatches.Rule("Error", onError = true)
        assertThrows(IllegalArgumentException::class.java) { rule.copy(offerHandoff = true) }
        val key = LocalCompletionWatches.key(downloading)
        val failure = downloading.copy(error = "Disk full", stopped = true, retryableError = true)
        val watches = LocalCompletionWatches()
        fun observe(row: LocalTransferStatus, files: List<Int>, token: String = key.generation) {
            assertTrue(watches.watch(downloading, selected, rule))
            watches.observe(listOf(row), readCompletion = { error("No completion") },
                readFailure = { LocalCompletionObservation(row.copy(nativeReviewToken = token), files, false) },
                deliverFailure = { error("No notification") }) { error("No completion") }
        }
        observe(failure.copy(retryableError = false), selected)
        assertEquals(LocalCompletionWatches.Outcome.STOPPED, watches.outcomes.value[key])
        observe(failure, listOf(1))
        assertEquals(LocalCompletionWatches.Outcome.FILES_CHANGED, watches.outcomes.value[key])
        observe(failure, selected, "replacement")
        assertEquals(LocalCompletionWatches.Outcome.FAILURE_UNVERIFIED, watches.outcomes.value[key])
        observe(complete, selected)
        assertEquals(LocalCompletionWatches.Outcome.FINISHED_WITHOUT_FAILURE, watches.outcomes.value[key])
    }

    @Test fun activeEditsAndBulkCopyCannotSwitchTheReviewedEvent() {
        val watches = LocalCompletionWatches()
        val failure = LocalCompletionWatches.Rule("Error", onError = true)
        val delivery = LocalCompletionWatches.Rule("Completion", offerHandoff = true)
        assertTrue(watches.watch(downloading, selected, failure))
        assertTrue(watches.watch(downloading.copy(nativeReviewToken = "other"), selected, delivery))
        val (errorReview, deliveryReview) = watches.centre.value.map { requireNotNull(watches.reviewRule(it.id)) }
        assertFalse(watches.copySettings(deliveryReview, listOf(errorReview)))
        assertFalse(watches.copySettings(errorReview, listOf(deliveryReview)))
        assertFalse(watches.revise(errorReview, delivery))
        assertTrue(watches.revise(errorReview, failure.copy(requireCharging = true)))
        assertEquals(deliveryReview, watches.reviewRule(deliveryReview.id))
        val revised = watches.centre.value.single { it.onError }
        assertEquals(failure.copy(requireCharging = true), watches.reviewRule(revised.id)?.rule)
    }
}
