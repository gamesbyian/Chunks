package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import io.github.gamesbyian.chunks.LocalWatchdogPolicy.Ended
import io.github.gamesbyian.chunks.LocalWatchdogPolicy.Watch
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F12.11 policy: a Start is sent only after a verified engine or disk error on a transfer seen running, at most
 * three times and ten minutes apart, while online. A safety refusal, a Pause, an unconfirmed Start or a lost result
 * never leads to another one.
 */
class LocalWatchdogTest {
    private val hash = "a".repeat(40)
    private val min = 60_000L
    private val registration = "fixture-generation"

    @Test fun reportUsesExactUtcTimesAndWithholdsADeadlineAfterTheWatchEnds() {
        val last = Instant.parse("2026-12-08T12:12:34.567Z").toEpochMilli()
        val watch = Watch(armed = true, attempts = 1, failingSince = last - min, lastAttemptAt = last,
            unmeteredOnly = true, notifyWhenEnded = true)
        assertEquals("Waiting for opportunity\nRetries used · 1 of 3\nNetwork requirement · Unmetered connection\n" +
            "End notice preference · On\nLast retry · 2026-12-08T12:12:34.567Z\n" +
            "Earliest retry assessment · 2026-12-08T12:32:34.567Z", watchdogReceipt(watch, "Waiting for opportunity"))
        assertFalse(watchdogReceipt(watch.copy(ended = Ended.UNCERTAIN), "Unconfirmed").contains("Earliest"))
        assertFalse(watchdogReceipt(watch.copy(pending = true), "Pending").contains("Earliest"))
    }

    @Test fun retryHistoryKeepsItsCauseAndSurvivesTheJournalFormat() {
        val journal = Journal(mapOf(hash to Watch(nativeRegistration = registration, armed = true)))
        LocalWatchdog.tick(journal, { _, _ -> LocalCommandOutcome.VERIFIED }, listOf(failed), 0, { true })
        val waiting = journal.saved.getValue(hash)
        assertEquals(failed.error, waiting.cause)
        assertEquals(10 * min, waiting.nextAttemptAt)
        LocalWatchdog.tick(journal, { _, _ -> LocalCommandOutcome.UNCERTAIN }, listOf(failed), 10 * min, { true })
        val ended = journal.saved.getValue(hash)
        assertEquals(listOf(LocalWatchdogPolicy.Attempt(10 * min, LocalCommandOutcome.UNCERTAIN)), ended.history)
        assertEquals(null, ended.nextAttemptAt)
        assertTrue(watchdogReceipt(ended, "Ended").endsWith("Retry 1970-01-01T00:10:00Z · not confirmed"))
    }

    private fun status(stopped: Boolean, error: String? = null, retryable: Boolean = error != null, uploadOnly: Boolean = false) =
        LocalTransferStatus(infoHash = hash, name = "fixture", state = LocalTransferState.DOWNLOADING, stopped = stopped,
            progressPpm = 100_000, wantedBytes = 100, doneBytes = 10, payloadDownloadedBytes = 10, payloadUploadedBytes = 0,
            peers = 1, savePath = "/data", error = error, uploadOnly = uploadOnly, retryableError = retryable,
            nativeReviewToken = registration)

    private class Journal(var saved: Map<String, Watch> = emptyMap(), var failWrites: Int = 0) : LocalWatchdogJournal {
        val writes = ArrayList<Map<String, Watch>>()
        override fun read() = saved
        override fun write(watches: Map<String, Watch>): Boolean {
            if (failWrites > 0) { failWrites--; return false }
            saved = watches; writes += watches; return true
        }
    }

    private val running = status(stopped = false)
    private val failed = status(stopped = true, error = "Not a directory")

    @Test fun aWatchArmsOnlyWhenSeenRunningAndWaitsTheCooldown() {
        var w = LocalWatchdogPolicy.plan(mapOf(hash to Watch(nativeRegistration = registration)), listOf(failed), 0, { true })
        assertTrue("never retried before it was seen running", w.start.isEmpty())
        assertFalse(w.next.getValue(hash).armed)
        w = LocalWatchdogPolicy.plan(mapOf(hash to Watch(nativeRegistration = registration)), listOf(running), 0, { true })
        assertTrue(w.next.getValue(hash).armed)
        w = LocalWatchdogPolicy.plan(w.next, listOf(failed), 1_000, { true })
        assertEquals(1_000L, w.next.getValue(hash).failingSince)
        assertTrue(w.start.isEmpty())
        assertTrue(LocalWatchdogPolicy.plan(w.next, listOf(failed), 1_000 + 9 * min, { error("No network check before the retry window") }).start.isEmpty())
        assertTrue("offline waits", LocalWatchdogPolicy.plan(w.next, listOf(failed), 1_000 + 11 * min, { false }).start.isEmpty())
        assertEquals(listOf(LocalWatchdogPolicy.Retry(hash, failed)),
            LocalWatchdogPolicy.plan(w.next, listOf(failed), 1_000 + 10 * min, { true }).start)
    }

    @Test fun aSafetyRefusalOrAPauseIsNeverUndone() {
        val armed = mapOf(hash to Watch(nativeRegistration = registration, armed = true))
        val refusal = status(stopped = true, error = "Restored path admission: changed", retryable = false)
        var plan = LocalWatchdogPolicy.plan(armed, listOf(refusal), 0, { true })
        assertFalse(plan.next.getValue(hash).armed)
        assertTrue(LocalWatchdogPolicy.plan(plan.next, listOf(refusal), 60 * min, { true }).start.isEmpty())
        // A person's Pause (no error) disarms.
        plan = LocalWatchdogPolicy.plan(armed, listOf(status(stopped = true)), 0, { true })
        assertFalse(plan.next.getValue(hash).armed)
        // A disk-full write error leaves the job upload-only; a Pause after that is someone's choice.
        val uploadOnly = status(stopped = false, error = "No space left on device", uploadOnly = true)
        plan = LocalWatchdogPolicy.plan(armed, listOf(uploadOnly), 0, { true })
        assertEquals(false, plan.next.getValue(hash).failedStopped)
        val pausedLater = status(stopped = true, error = "No space left on device", uploadOnly = true)
        plan = LocalWatchdogPolicy.plan(plan.next, listOf(pausedLater), 20 * min, { true })
        assertTrue(plan.start.isEmpty())
        assertFalse(plan.next.getValue(hash).armed)
    }

    @Test fun theTickJournalsBeforeSendingAndEndsOnAnythingButAVerifiedStart() {
        val failing = Watch(nativeRegistration = registration, armed = true, failingSince = 0, failedStopped = true)
        for ((outcome, ended) in listOf(LocalCommandOutcome.UNCERTAIN to Ended.UNCERTAIN, LocalCommandOutcome.REFUSED to Ended.REFUSED)) {
            val journal = Journal(mapOf(hash to failing))
            var sent = 0
            LocalWatchdog.tick(journal, { _, _ -> sent++; assertTrue("journaled first", journal.saved.getValue(hash).pending); outcome },
                listOf(failed), 11 * min, { true })
            assertEquals(1, sent)
            assertEquals(ended, journal.saved.getValue(hash).ended)
            LocalWatchdog.tick(journal, { _, _ -> sent++; LocalCommandOutcome.VERIFIED }, listOf(failed), 60 * min, { true })
            assertEquals("an ended watch sends nothing", 1, sent)
        }
        val unwritable = Journal(mapOf(hash to failing), failWrites = 1)
        var sent = 0
        LocalWatchdog.tick(unwritable, { _, _ -> sent++; LocalCommandOutcome.VERIFIED }, listOf(failed), 11 * min, { true })
        assertEquals("nothing is sent without a durable mark", 0, sent)
        // A pending mark left by process death is never sent again; only what is seen settles it.
        val lost = Journal(mapOf(hash to failing.copy(pending = true, attempts = 1, lastAttemptAt = 11 * min)))
        LocalWatchdog.tick(lost, { _, _ -> sent++; LocalCommandOutcome.VERIFIED }, listOf(failed), 30 * min, { true })
        assertEquals(0, sent)
        assertEquals(Ended.UNCERTAIN, lost.saved.getValue(hash).ended)
        val recovered = Journal(mapOf(hash to failing.copy(pending = true, attempts = 1, lastAttemptAt = 11 * min)))
        LocalWatchdog.tick(recovered, { _, _ -> sent++; LocalCommandOutcome.VERIFIED }, listOf(running), 30 * min, { true })
        assertNull(recovered.saved.getValue(hash).ended)
        assertFalse(recovered.saved.getValue(hash).pending)
    }

    @Test fun onlyNewDurablyEndedOptedInWatchesRequestNotification() {
        val due = Watch(nativeRegistration = registration, armed = true, failingSince = 0, failedStopped = true, notifyWhenEnded = true)
        fun tick(journal: Journal, outcome: LocalCommandOutcome = LocalCommandOutcome.REFUSED) =
            LocalWatchdog.tick(journal, { _, _ -> outcome }, listOf(failed), 11 * min, { true })
        for ((initial, reason) in listOf(due to Ended.REFUSED, due.copy(pending = true) to Ended.UNCERTAIN,
            due.copy(attempts = LocalWatchdogPolicy.MAX_ATTEMPTS) to Ended.GAVE_UP)) {
            val journal = Journal(mapOf(hash to initial))
            assertEquals(1, tick(journal).endedWithNotice)
            assertEquals(reason, journal.saved.getValue(hash).ended)
            assertEquals(0, tick(Journal(journal.saved)).endedWithNotice)
        }
        assertEquals(0, tick(Journal(mapOf(hash to due.copy(notifyWhenEnded = false)))).endedWithNotice)
        assertEquals(0, tick(Journal(mapOf(hash to due.copy(pending = true)), failWrites = 1)).endedWithNotice)
        assertEquals(0, tick(Journal(mapOf(hash to due)), LocalCommandOutcome.NOT_FOUND).endedWithNotice)
        val journal = Journal(mapOf(hash to due))
        val uncertainWrite = LocalWatchdog.tick(journal, { _, _ ->
            journal.failWrites = 1
            LocalCommandOutcome.UNCERTAIN
        }, listOf(failed), 11 * min, { true })
        assertEquals(0, uncertainWrite.endedWithNotice)
        assertTrue(journal.saved.getValue(hash).pending)
        assertEquals(1, tick(journal).endedWithNotice)
    }

    @Test fun sameHashReplacementAndOlderUnboundWatchesCannotInheritRetryAuthority() {
        val replacement = failed.copy(nativeReviewToken = "new-live-registration")
        for ((original, pending) in listOf(registration to false, registration to true, null to false)) {
            val prior = Watch(nativeRegistration = original, armed = true, failingSince = 0, failedStopped = true,
                pending = pending, attempts = 1, lastAttemptAt = min, notifyWhenEnded = true)
            val journal = Journal(mapOf(hash to prior))
            var dispatched = false
            val blocked = LocalWatchdog.tick(journal, { _, _ -> dispatched = true; LocalCommandOutcome.VERIFIED },
                listOf(replacement), 20 * min, online = { true })
            assertEquals(LocalWatchdog.TickResult(0, 0), blocked)
            assertFalse(dispatched)
            assertEquals(Ended.REVIEW_REQUIRED, journal.saved.getValue(hash).ended)
            assertEquals("Unresolved previous attempt remains visible", pending, journal.saved.getValue(hash).pending)
            assertEquals(min, journal.saved.getValue(hash).lastAttemptAt)
            assertFalse(LocalWatchdog.unwatch(journal, hash, "stale-registration"))
            assertTrue(LocalWatchdog.watch(journal, hash, replacement.nativeReviewToken))
            assertEquals(Watch(notifyWhenEnded = true, nativeRegistration = replacement.nativeReviewToken),
                journal.saved.getValue(hash))
        }
    }

    @Test fun aRevokedWatchCannotBeDispatchedOrResurrectedDuringAnotherRetry() {
        val other = "b".repeat(40)
        val added = "c".repeat(40)
        val due = Watch(nativeRegistration = registration, armed = true, failingSince = 0, failedStopped = true)
        val journal = Journal(linkedMapOf(hash to due, other to due))
        val sent = ArrayList<String>()
        LocalWatchdog.tick(journal, { review, _ ->
            val exact = review.infoHash
            sent += exact
            if (exact == hash) {
                assertTrue(LocalWatchdog.unwatch(journal, other, registration))
                assertTrue(LocalWatchdog.unwatch(journal, hash, registration))
                assertTrue(LocalWatchdog.watch(journal, added, registration))
            }
            LocalCommandOutcome.VERIFIED
        }, listOf(failed, failed.copy(infoHash = other)), 11 * min, { true })
        assertEquals(listOf(hash), sent)
        assertEquals(mapOf(added to Watch(nativeRegistration = registration)), journal.saved)
    }

    @Test fun unmeteredWatchWaitsWithoutSpendingAnAttemptAndRechecksAtDispatch() {
        val due = Watch(nativeRegistration = registration, armed = true, failingSince = 0, failedStopped = true, unmeteredOnly = true)
        val journal = Journal(mapOf(hash to due))
        var sent = 0
        val port = LocalWatchdog.Port { _, _ -> sent++; LocalCommandOutcome.VERIFIED }
        val held = LocalWatchdog.tick(journal, port, listOf(failed), 11 * min, { true }) { false }
        assertEquals(1, held.waiting)
        assertEquals(due, journal.saved[hash])
        assertTrue(journal.writes.isEmpty())

        var reads = 0
        LocalWatchdog.tick(journal, port, listOf(failed), 12 * min, { true }) { ++reads == 1 }
        assertEquals("an unmetered connection lost during journaling must not start", 0, sent)
        assertEquals(due, journal.saved[hash])

        var lastGate = 0
        val deferredAtNativeDispatch = LocalWatchdog.tick(journal, { _, permits ->
            if (permits()) { sent++; LocalCommandOutcome.VERIFIED } else null
        }, listOf(failed), 13 * min, { true }) { ++lastGate < 3 }
        assertEquals(1, deferredAtNativeDispatch.waiting)
        assertEquals(due, journal.saved[hash])
        assertEquals(0, sent)

        LocalWatchdog.tick(journal, port, listOf(failed), 14 * min, { true }) { true }
        assertEquals(1, sent)
        assertEquals(true, journal.saved[hash]?.unmeteredOnly)
    }

    @Test fun attemptsAreCappedThenResetAfterAStableHour() {
        val journal = Journal(mapOf(hash to Watch(nativeRegistration = registration, armed = true)))
        var now = 0L
        var sent = 0
        repeat(LocalWatchdogPolicy.MAX_ATTEMPTS) {
            LocalWatchdog.tick(journal, { _, _ -> LocalCommandOutcome.VERIFIED }, listOf(running), now, { true })
            now += min
            LocalWatchdog.tick(journal, { _, _ -> LocalCommandOutcome.VERIFIED }, listOf(failed), now, { true })
            assertEquals(now + (10L shl it) * min, journal.saved.getValue(hash).nextAttemptAt)
            now += 41 * min
            LocalWatchdog.tick(journal, { _, _ -> sent++; LocalCommandOutcome.VERIFIED }, listOf(failed), now, { true })
        }
        assertEquals(3, sent)
        LocalWatchdog.tick(journal, { _, _ -> LocalCommandOutcome.VERIFIED }, listOf(running), now, { true })
        val result = LocalWatchdog.tick(journal, { _, _ -> sent++; LocalCommandOutcome.VERIFIED }, listOf(failed), now + min, { true })
        assertEquals("capped", 3, sent)
        assertEquals(Ended.GAVE_UP, journal.saved.getValue(hash).ended)
        assertEquals(0, result.waiting)

        val stable = Journal(mapOf(hash to Watch(nativeRegistration = registration, armed = true, attempts = 3, lastAttemptAt = 0)))
        LocalWatchdog.tick(stable, { _, _ -> LocalCommandOutcome.VERIFIED }, listOf(running), LocalWatchdogPolicy.STABLE_MS, { true })
        assertEquals("an hour running counts as recovered", 0, stable.saved.getValue(hash).attempts)
    }

    @Test fun aRemovedTransferTakesItsWatchAndAWaitingRetryKeepsTheServiceUp() {
        val journal = Journal(mapOf(hash to Watch(nativeRegistration = registration, armed = true)))
        LocalWatchdog.tick(journal, { _, _ -> LocalCommandOutcome.VERIFIED }, emptyList(), 0, { true })
        assertEquals(emptyMap<String, Watch>(), journal.saved)
        val waiting = Journal(mapOf(hash to Watch(nativeRegistration = registration, armed = true)))
        val result = LocalWatchdog.tick(waiting, { _, _ -> LocalCommandOutcome.VERIFIED }, listOf(failed), 0, { true })
        assertEquals(1, result.waiting)
        assertEquals(LocalServicePoll.Waiting(1), LocalServicePoll.classify(listOf(failed), result.waiting))
        assertEquals(LocalServicePoll.Idle, LocalServicePoll.classify(listOf(failed), 0))
    }

    @Test fun verifiedWatchRequiresEveryDigestBeforeDispatchAndNeverReplaysAnUncertainStart() {
        val digest = hash + "b".repeat(24)
        for (owner in listOf(TorrentIdentity(null, digest), TorrentIdentity(hash, digest))) {
            val target = failed.copy(verifiedV2Identity = owner)
            val key = target.localRecordIdentity()
            val due = Watch(nativeRegistration = registration, armed = true, failingSince = 0, failedStopped = true)
            val journal = Journal(mapOf(key to due, hash to due))
            var calls = 0
            val port = LocalWatchdog.Port { row, _ ->
                assertEquals(target, row)
                assertTrue(journal.saved.getValue(key).pending)
                calls++
                LocalCommandOutcome.UNCERTAIN
            }
            LocalWatchdog.tick(journal, port, listOf(target), 11 * min, { true })
            assertEquals(1, calls)
            assertEquals(Ended.UNCERTAIN, journal.saved.getValue(key).ended)
            assertEquals(Ended.REVIEW_REQUIRED, journal.saved.getValue(hash).ended)
            LocalWatchdog.tick(journal, port, listOf(target), 90 * min, { true })
            assertEquals(1, calls)
        }
    }

    @Test fun unresolvedReplacedOrAmbiguousOwnersCannotResolvePendingReceipts() {
        val digest = hash + "b".repeat(24)
        for (owner in listOf(TorrentIdentity(null, digest), TorrentIdentity(hash, digest))) {
            val same = running.copy(verifiedV2Identity = owner)
            val key = same.localRecordIdentity()
            val changed = same.copy(verifiedV2Identity = owner.copy(v2 = digest.dropLast(1) + "c"))
            val pending = Watch(nativeRegistration = registration, pending = true, attempts = 1)
            for (rows in listOf(listOf(changed), listOf(same, changed), listOf(running),
                listOf(same.copy(identityUnresolved = true)), listOf(same.copy(nativeReviewToken = "new")))) {
                val plan = LocalWatchdogPolicy.plan(mapOf(key to pending), rows, 90 * min, { true })
                assertTrue(plan.start.isEmpty())
                assertTrue(plan.next.getValue(key).pending)
                assertEquals(Ended.REVIEW_REQUIRED, plan.next.getValue(key).ended)
            }
            val result = LocalWatchdogPolicy.plan(mapOf(key to pending), listOf(same), 90 * min, { true })
            assertFalse(result.next.getValue(key).pending)
            assertTrue(result.next.getValue(key).armed)
        }
    }
}
