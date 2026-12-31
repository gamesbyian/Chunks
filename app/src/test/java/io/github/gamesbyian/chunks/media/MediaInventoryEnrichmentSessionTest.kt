package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runners.model.MultipleFailureException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MediaInventoryEnrichmentSessionTest {
    private val local = MediaTransferKey("local|" + "a".repeat(40))
    private val secondProfile = MediaTransferKey("rtorrent:other|" + "a".repeat(40))
    private val ownerJob = SupervisorJob()
    private val scope = CoroutineScope(ownerJob + Dispatchers.Unconfined)
    private val sessions = mutableListOf<MediaInventoryEnrichmentSession>()
    private val responses = mutableListOf<CompletableDeferred<Unit>>()

    private fun newSession(
        enrich: suspend (Collection<Pair<MediaTransferKey, String>>, (MediaTransferKey) -> Boolean) -> Unit,
        onClosed: (MediaInventoryEnrichmentSession) -> Unit = {}
    ) = MediaInventoryEnrichmentSession(scope, enrich, onClosed).also(sessions::add)

    private fun inventory(vararg rows: Pair<MediaTransferKey, String>): AuthorizedMediaInventorySnapshot {
        val sources = rows.map { (key, name) ->
            val environment = EnvironmentId(key.value.substringBefore('|'))
            val identity = UnifiedTransferKey.restore(environment, key.value.substringAfter('|'))
            EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, 1L,
                listOf(UnifiedTransferObservation(identity, name, name, null, null, null, null, null, null)))
        }
        return AuthorizedMediaInventorySnapshot.build(sources, sources.associate { it.environment to it.environment.value }, "test")
    }

    private fun heldResponse() = CompletableDeferred<Unit>().also(responses::add)

    @After fun tearDown(): Unit = runBlocking { retireOwnedMedia() }

    private suspend fun retireOwnedMedia() {
        val failures = mutableListOf<Throwable>()
        for (session in sessions.asReversed()) {
            runCatching(session::close).exceptionOrNull()?.let(failures::add)
        }
        // Revoke first. A simulated provider can ignore cancellation until
        // the test releases it, including when the assertion body fails.
        ownerJob.cancel()
        responses.forEach { it.complete(Unit) }
        runCatching {
            withTimeout(5_000) { ownerJob.join() }
            assertWorkerRetired()
        }.exceptionOrNull()?.let(failures::add)
        MultipleFailureException.assertEmpty(failures)
    }

    private fun assertWorkerRetired() {
        assertTrue("Owning test left a media worker", ownerJob.isCompleted && ownerJob.children.none())
    }

    @Test fun teardownRevokesAndDrainsAProviderThatIgnoresCancellation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = heldResponse()
        val committed = AtomicReference<Boolean?>()
        val session = newSession(enrich = { entries, witness ->
            started.complete(Unit)
            withContext(NonCancellable) {
                release.await()
                committed.set(witness(entries.single().first))
            }
        })
        session.replace(inventory(local to "Held response")) { true }
        withTimeout(5_000) { started.await() }
        assertTrue("The intentionally held response owns a live child", ownerJob.children.any { it.isActive })
        val retained = runCatching(::assertWorkerRetired).exceptionOrNull()
        assertTrue("An active provider must fail the owning fixture postcondition", retained is AssertionError)
        retireOwnedMedia()
        assertWorkerRetired()
        assertEquals(false, committed.get())
    }

    @Test fun fullInventoryRunsWithoutAnyComposedRowsAndRechecksCurrentWitness() {
        val allowed = AtomicBoolean(true)
        val seen = mutableListOf<String>()
        val session = newSession(
            enrich = { entries, witness ->
                entries.forEach { (key, name) ->
                    if (witness(key)) seen.add(name)
                }
            })
        session.replace(inventory(local to "Hackers.1995", secondProfile to "Away.We.Go.2009")) {
            allowed.get()
        }
        assertEquals(listOf("Hackers.1995", "Away.We.Go.2009"), seen)
        allowed.set(false)
        session.refresh()
        assertEquals("Settings refresh must not borrow a revoked profile", 2, seen.size)
        session.close()
        session.refresh()
        assertEquals(2, seen.size)
    }

    @Test fun oldProfileCannotCommitAfterReplacementEvenIfHttpIgnoresCancellation() = runBlocking {
        val initial = CompletableDeferred<Unit>()
        val finish = heldResponse()
        val observed = mutableListOf<MediaTransferKey>()
        val session = newSession(
            enrich = { entries, witness ->
                if (entries.first().first == local) {
                    initial.complete(Unit)
                    try { finish.await() } catch (_: kotlinx.coroutines.CancellationException) {
                        // Model a blocking external client returning after cancellation.
                    }
                }
                if (witness(entries.first().first)) observed.add(entries.first().first)
            })
        session.replace(inventory(local to "Hackers.1995")) { true }
        initial.await()
        session.replace(inventory(secondProfile to "Away.We.Go.2009")) { true }
        finish.complete(Unit)
        assertEquals(listOf(secondProfile), observed)
        session.close()
    }

    @Test fun multipleRefreshesCannotLoseLastAuthorizedRetryWhileOldHttpUnwinds() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val finishHttp = heldResponse()
        val events = mutableListOf<String>()
        var attempts = 0
        val session = newSession(
            enrich = { entries, witness ->
                attempts++
                if (attempts == 1) {
                    events.add("old-enter")
                    firstStarted.complete(Unit)
                    // Model blocking HTTPS that ignores cancellation until its
                    // own completion. The controller's exact-key pending latch
                    // is still held throughout this period.
                    withContext(NonCancellable) { finishHttp.await() }
                    events.add("old-return")
                } else if (witness(entries.single().first)) {
                    events.add("authorized-retry")
                }
            })
        session.replace(inventory(local to "Babylon.5.S02E07")) { true }
        firstStarted.await()
        // A consent/network transition, followed by a quick second inventory
        // refresh, must not race the previous provider's in-flight exact key.
        session.refresh()
        session.refresh()
        assertEquals(listOf("old-enter"), events)
        assertEquals(1, attempts)
        finishHttp.complete(Unit)
        assertEquals(listOf("old-enter", "old-return", "authorized-retry"), events)
        assertEquals("Only the latest pending request should run", 2, attempts)
        session.close()
    }

    @Test fun repeatedHeartbeatsDoNotStarveTailOfLongAuthorizedFullInventoryScan() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val releaseSlowRequest = heldResponse()
        val events = mutableListOf<String>()
        var passes = 0
        val session = newSession(
            enrich = { entries, witness ->
                passes++
                if (passes == 1) {
                    events.add("first-pass-start")
                    started.complete(Unit)
                    // An earlier provider HTTP request may ignore cancellation
                    // while dozens of inventory/status heartbeat ticks arrive.
                    withContext(NonCancellable) { releaseSlowRequest.await() }
                }
                entries.forEach { (key, name) ->
                    if (witness(key)) events.add("pass$passes:$name")
                }
            })
        session.replace(inventory(local to "Beginning", secondProfile to "Tail")) { true }
        started.await()
        repeat(100) { session.refresh() }
        assertEquals("No heartbeat can interrupt an otherwise authorized scan", 1, passes)
        assertEquals(listOf("first-pass-start"), events)
        releaseSlowRequest.complete(Unit)
        assertEquals("All rows in the original scan must finish first, then one catch-up",
            listOf("first-pass-start", "pass1:Beginning", "pass1:Tail",
                "pass2:Beginning", "pass2:Tail"), events)
        assertEquals("A hundred ticks must coalesce to one bounded extra pass", 2, passes)
        session.close()
    }

    @Test fun settingsRefreshRevokesBlockedHttpEvenIfConsentIsReenabledBeforeReturn() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val unblock = heldResponse()
        var attempts = 0
        val accepted = mutableListOf<String>()
        val session = newSession(
            enrich = { entries, witness ->
                attempts++
                if (attempts == 1) {
                    started.complete(Unit)
                    withContext(NonCancellable) { unblock.await() }
                }
                entries.forEach { (key, name) -> if (witness(key)) accepted.add(name) }
            })
        val consent = AtomicBoolean(true)
        session.replace(inventory(local to "Old HTTP body")) { consent.get() }
        started.await()
        session.refresh() // routine heartbeat is pending, not revoking
        consent.set(false)
        session.refreshRevoking() // app settings must cancel the old generation
        consent.set(true)
        unblock.complete(Unit)
        assertEquals("An old provider callback cannot commit after consent ABA",
            listOf("Old HTTP body"), accepted)
        assertEquals(2, attempts)
        session.close()
    }

    @Test fun inventoryReplacementPreemptsQueuedHeartbeatAndNeverReplaysOldAccount() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val releaseSlowRequest = heldResponse()
        val seen = mutableListOf<String>()
        val session = newSession(
            enrich = { entries, witness ->
                if (entries.first().first == local) {
                    started.complete(Unit)
                    withContext(NonCancellable) { releaseSlowRequest.await() }
                }
                entries.forEach { (key, name) -> if (witness(key)) seen.add(name) }
            })
        session.replace(inventory(local to "Old private account")) { true }
        started.await()
        repeat(4) { session.refresh() }
        session.replace(inventory(secondProfile to "Current exact account")) { true }
        releaseSlowRequest.complete(Unit)
        assertEquals(listOf("Current exact account"), seen)
        session.close()
    }

    @Test fun explicitCloseRevokesInFlightWorkAndCannotBeReopened() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val release = heldResponse()
        var attempted = false
        var closedCount = 0
        val session = newSession(
            enrich = { entries, witness ->
                ready.complete(Unit)
                try { release.await() } catch (_: kotlinx.coroutines.CancellationException) {}
                attempted = witness(entries.single().first)
            },
            onClosed = { closedCount++ })
        session.replace(inventory(local to "Hackers.1995")) { true }
        ready.await()
        session.close()
        release.complete(Unit)
        session.replace(inventory(secondProfile to "Another.Title")) { true }
        session.refresh()
        session.close()
        assertFalse(attempted)
        assertEquals(1, closedCount)
    }

    @Test fun emptyOrThrowingAuthorizationFailsClosed() {
        var calls = 0
        var authorized = 0
        val session = newSession(
            enrich = { entries, witness ->
                calls++
                authorized += entries.count { witness(it.first) }
            })
        session.replace(inventory(local to "Hackers.1995", local to "Duplicate")) { error("Locked") }
        assertEquals(0, calls)
        session.replace(inventory(local to "Hackers.1995")) { error("Locked") }
        assertEquals(1, calls)
        assertEquals(0, authorized)
        session.replace(null) { true }
        session.refresh()
        assertEquals(1, calls)
        session.close()
    }
}
