package io.github.gamesbyian.chunks.discovery

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryRequestTest {
    private val gate = DiscoveryGate(object : DiscoveryGate.Store {
        override fun read() = DiscoveryGate.Settings(enabled = true)
        override fun write(settings: DiscoveryGate.Settings) = true
    })
    private val jobs = mutableMapOf<String, Job>()
    private val states = mutableMapOf<String, FeedRefreshState>()

    @Test fun canceledSearchCannotClearTheReplacementBeforeItsReply() {
        runBlocking {
            withTimeout(5_000) {
                val oldStarted = CompletableDeferred<Unit>()
                val allowOldCleanup = CompletableDeferred<Unit>()
                val newReply = CompletableDeferred<FeedFetch>()
                launchDiscoveryRequest(gate, jobs, "search:one", states, "one", null) { _, _ ->
                    try {
                        oldStarted.complete(Unit)
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { allowOldCleanup.await() }
                    }
                }
                val old = jobs.getValue("search:one")
                try {
                    oldStarted.await()
                    launchDiscoveryRequest(gate, jobs, "search:one", states, "one", null) { _, _ -> newReply.await() }
                    val replacement = jobs.getValue("search:one")
                    allowOldCleanup.complete(Unit)
                    old.join()

                    assertSame(replacement, jobs["search:one"])
                    assertSame(FeedRefreshState.Refreshing, states["one"])
                    newReply.complete(FeedFetch.Refused("New search outcome"))
                    replacement.join()
                    assertEquals(FeedRefreshState.Failed("New search outcome", null), states["one"])
                    assertTrue(jobs.isEmpty())
                } finally {
                    allowOldCleanup.complete(Unit)
                }
            }
        }
    }

    @Test fun disposedScreenCannotRegisterARequestThatWillNeverRun() {
        val disposedScope = CoroutineScope(Job().apply { cancel() })

        disposedScope.launchDiscoveryRequest(gate, jobs, "one", states, "one", null) { _, _ ->
            error("A disposed screen must not read a feed")
        }

        assertTrue(states.isEmpty())
        assertTrue(jobs.isEmpty())
    }

    @Test fun replyFromBeforeDiscoveryWasTurnedOffIsDiscardedAfterReenable() {
        runBlocking {
            withTimeout(5_000) {
                val reply = CompletableDeferred<FeedFetch>()
                val cached = FeedRefreshState.Updated("Old feed", emptyList(), 0L, false)
                launchDiscoveryRequest(gate, jobs, "one", states, "one", cached) { _, _ -> reply.await() }
                val request = jobs.getValue("one")
                gate.setEnabled(false)
                gate.setEnabled(true)
                reply.complete(FeedFetch.Refused("Old request outcome"))
                request.join()

                assertTrue(states.isEmpty())
                assertTrue(jobs.isEmpty())
            }
        }
    }

    @Test fun revokedSourceBlocksLateResultsAndCachedRestoration() {
        runBlocking {
            withTimeout(5_000) {
                val source = FeedSubscriptionStore.SourceTicket(
                    FeedSubscription("one", "Indexer", "https://indexer.example/api", 0))
                val original = FeedRefreshState.Updated("Original title", emptyList(), 0L, false)
                val revoked = CompletableDeferred<Unit>()
                launchDiscoveryRequest(gate, jobs, "one", states, "one", original, source) { _, active ->
                    revoked.await()
                    assertTrue("The revoked key cannot follow another network hop", !active())
                    FeedFetch.Refused("Late old key refusal")
                }
                val request = jobs.getValue("one")
                source.revoke()
                revoked.complete(Unit)
                request.join()
                assertTrue(states.isEmpty())
                assertTrue(jobs.isEmpty())
            }
        }
    }
}
