package io.github.gamesbyian.chunks.discovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Runs one foreground Discover request. The caller owns both maps on its dispatcher. */
internal fun CoroutineScope.launchDiscoveryRequest(
    gate: DiscoveryGate,
    jobs: MutableMap<String, Job>,
    jobKey: String,
    states: MutableMap<String, FeedRefreshState>,
    sourceId: String,
    previous: FeedRefreshState.Updated?,
    source: FeedSubscriptionStore.SourceTicket? = null,
    restore: suspend (FeedFetch.Fetched) -> Set<Int> = { emptySet() },
    read: suspend (DiscoveryGate.Ticket, () -> Boolean) -> FeedFetch
) {
    val ticket = gate.begin() ?: return
    // Run registration on the caller dispatcher before the first suspension.
    // Canceled scopes fail before registering any retained state.
    launch(start = CoroutineStart.UNDISPATCHED) {
        coroutineContext.ensureActive()
        val owner = coroutineContext.job
        val previousJob = jobs.put(jobKey, owner)
        states[sourceId] = FeedRefreshState.Refreshing
        try {
            previousJob?.cancel()
            fun allowed() = owner.isActive && source?.current != false
            if (!allowed()) return@launch
            val result = read(ticket, ::allowed)
            val matches = if (result is FeedFetch.Fetched && allowed() && gate.stillAllowed(ticket))
                restore(result) else emptySet()
            if (jobs[jobKey] !== owner || !gate.stillAllowed(ticket)) return@launch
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
            if (jobs[jobKey] === owner) {
                jobs.remove(jobKey)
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
