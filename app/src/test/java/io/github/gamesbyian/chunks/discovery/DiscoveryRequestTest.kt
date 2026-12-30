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
    private val requests = DiscoveryRequests()
    private val states = requests.states

    @Test fun canceledSearchCannotClearTheReplacementBeforeItsReply() {
        runBlocking {
            withTimeout(5_000) {
                val oldStarted = CompletableDeferred<Unit>()
                val allowOldCleanup = CompletableDeferred<Unit>()
                val newReply = CompletableDeferred<FeedFetch>()
                val old = requests.start(this, gate, "one") { _, _ ->
                    try {
                        oldStarted.complete(Unit)
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { allowOldCleanup.await() }
                    }
                }
                requireNotNull(old)
                try {
                    oldStarted.await()
                    val replacement = requireNotNull(requests.start(this, gate, "one") { _, _ -> newReply.await() })
                    allowOldCleanup.complete(Unit)
                    old.join()

                    assertTrue(requests.isRunning("one"))
                    assertSame(FeedRefreshState.Refreshing, states["one"])
                    newReply.complete(FeedFetch.Refused("New search outcome"))
                    replacement.join()
                    assertEquals(FeedRefreshState.Failed("New search outcome", null), states["one"])
                    assertTrue(!requests.isRunning("one"))
                } finally {
                    allowOldCleanup.complete(Unit)
                }
            }
        }
    }

    @Test fun clearingSearchesCannotPublishLateRepliesOrRetireAFeed() = runBlocking {
        withTimeout(5_000) {
            val results = DiscoveryResults
            val started = CompletableDeferred<Unit>()
            val read = CompletableDeferred<FeedFetch>()
            val feed = requireNotNull(results.feeds.start(this, gate, "same") { _, _ -> awaitCancellation() })
            val search = requireNotNull(results.searches.start(this, gate, "same") { _, _ ->
                withContext(NonCancellable) {
                    started.complete(Unit)
                    read.await()
                }
            })
            try {
                started.await()
                results.searchQuery.value = "earlier query"
                results.clearSearch()
                assertSame(FeedRefreshState.Refreshing, results.states["same"])
                assertEquals(null, results.searchQuery.value)
                read.complete(FeedFetch.Refused("Late search"))
                search.join()
                assertTrue(results.searchStates.isEmpty())
                assertTrue(feed.isActive)
            } finally {
                read.complete(FeedFetch.Stopped)
                results.clear()
            }
        }
    }

    @Test fun disposedScreenCannotRegisterARequestThatWillNeverRun() {
        val disposedScope = CoroutineScope(Job().apply { cancel() })

        requests.start(disposedScope, gate, "one") { _, _ ->
            error("A disposed screen must not read a feed")
        }

        assertTrue(states.isEmpty())
        assertTrue(!requests.isRunning("one"))
    }

    @Test fun replyFromBeforeDiscoveryWasTurnedOffIsDiscardedAfterReenable() {
        runBlocking {
            withTimeout(5_000) {
                val reply = CompletableDeferred<FeedFetch>()
                val cached = FeedRefreshState.Updated("Old feed", emptyList(), 0L, false)
                val request = requireNotNull(requests.start(this, gate, "one", cached) { _, _ -> reply.await() })
                gate.setEnabled(false)
                gate.setEnabled(true)
                reply.complete(FeedFetch.Refused("Old request outcome"))
                request.join()

                assertTrue(states.isEmpty())
                assertTrue(!requests.isRunning("one"))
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
                val request = requests.start(this, gate, "one", original, source) { _, active ->
                    revoked.await()
                    assertTrue("The revoked key cannot follow another network hop", !active())
                    FeedFetch.Refused("Late old key refusal")
                }
                requireNotNull(request)
                source.revoke()
                revoked.complete(Unit)
                request.join()
                assertTrue(states.isEmpty())
                assertTrue(!requests.isRunning("one"))
            }
        }
    }
}
