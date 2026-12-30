package io.github.gamesbyian.chunks.discovery

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Main-dispatcher owner of one foreground result space: feed refreshes or indexer searches. */
internal class DiscoveryRequests {
    val states = mutableStateMapOf<String, FeedRefreshState>()
    private val jobs = mutableMapOf<String, Job>()

    fun isRunning(sourceId: String): Boolean = jobs[sourceId]?.isActive == true

    fun retire(sourceId: String) {
        val owner = jobs.remove(sourceId)
        states.remove(sourceId)
        owner?.cancel()
    }

    fun clear() {
        val active = jobs.values.toList()
        jobs.clear()
        states.clear()
        active.forEach { it.cancel() }
    }

    fun start(
        scope: CoroutineScope,
        gate: DiscoveryGate,
        sourceId: String,
        previous: FeedRefreshState.Updated? = null,
        source: FeedSubscriptionStore.SourceTicket? = null,
        restore: suspend (FeedFetch.Fetched) -> Set<Int> = { emptySet() },
        read: suspend (DiscoveryGate.Ticket, () -> Boolean) -> FeedFetch
    ): Job? {
        val ticket = gate.begin() ?: return null
        // Run registration on the caller dispatcher before the first suspension.
        // Canceled scopes fail before registering any retained state.
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.ensureActive()
            val owner = coroutineContext.job
            val previousJob = jobs.put(sourceId, owner)
            states[sourceId] = FeedRefreshState.Refreshing
            try {
                previousJob?.cancel()
                fun allowed() = owner.isActive && source?.current != false
                if (!allowed()) return@launch
                val result = read(ticket, ::allowed)
                val matches = if (result is FeedFetch.Fetched && allowed() && gate.stillAllowed(ticket))
                    restore(result) else emptySet()
                if (jobs[sourceId] !== owner || !allowed() || !gate.stillAllowed(ticket)) return@launch
                val publish = {
                    when (result) {
                        is FeedFetch.Fetched -> states[sourceId] = FeedRefreshState.Updated(
                            result.parse.feedTitle, result.parse.entries, result.fetchedAtMillis, result.parse.truncated, source, matches)
                        is FeedFetch.Refused -> states[sourceId] = FeedRefreshState.Failed(result.message, previous, source)
                        FeedFetch.Stopped -> { states.remove(sourceId); Unit }
                    }
                }
                if (source != null) source.publish(publish) else publish()
            } finally {
                // A canceled request can finish after a replacement starts for this source.
                if (jobs[sourceId] === owner) {
                    jobs.remove(sourceId)
                    if (states[sourceId] == FeedRefreshState.Refreshing) {
                        states.remove(sourceId)
                        if (previous != null && gate.stillAllowed(ticket)) {
                            if (source != null) source.publish { states[sourceId] = previous }
                            else states[sourceId] = previous
                        }
                    }
                }
            }
        }
    }
}
