package io.github.gamesbyian.chunks.combined

import android.os.SystemClock
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.CombinedSavedProfile
import io.github.gamesbyian.chunks.RemoteInventoryRefresh
import io.github.gamesbyian.chunks.SavedListingResponseFence
import io.github.gamesbyian.chunks.SavedProfileAutoRead
import io.github.gamesbyian.chunks.SavedServerListing
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.retainedSavedListings
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The read-only lists of the other saved rTorrent accounts: which are under way, which are kept and when
 * each is next due. Automatic restore and the person's buttons share this one fenced path. It signs in to
 * nothing, sends no command, and drops any answer whose account, roster or privacy grant changed meanwhile.
 */
internal class SavedServerReader(
    private val listingsState: MutableState<Map<EnvironmentId, SavedServerListing>>,
    /** Only configured, privacy-open, verified accounts that aren't signed in, each with its exact scope. */
    private val active: () -> Map<EnvironmentId, String>,
    private val scope: CoroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val onSettled: () -> Unit = {}
) {
    var listings by listingsState
        private set
    private val fence = SavedListingResponseFence()
    // Last read attempt per exact profile and account scope, automatic or tapped.
    private val attempts = mutableMapOf<SavedProfileAutoRead.Key, Long>()

    /** A read under way when an earlier screen left was cancelled with it, and must not block the next one. */
    fun retainAfterReturn() { listings = retainedSavedListings(listings) }

    /** [replace] starts a newer read even while an older one is still under way. */
    fun load(profiles: List<CombinedSavedProfile>, replace: Boolean = false) {
        profiles.forEach { profile ->
            val id = EnvironmentId(profile.id)
            val load = profile.listOnly ?: return@forEach
            val identity = profile.aliasScope ?: return@forEach
            if (active()[id] != identity || !replace && listings[id]?.loading == true) return@forEach
            val key = SavedProfileAutoRead.Key(id, identity)
            attempts[key] = elapsed()
            val ticket = fence.begin(SavedListingResponseFence.Source(id, identity))
            val previous = listings[id]?.takeIf { it.sourceAliasScope == identity }
                ?: SavedServerListing(sourceAliasScope = identity)
            listings = listings + (id to previous.copy(loading = true, error = null))
            scope.launch {
                // Profile removal or a lock may occur between the tap and dispatch.
                if (!fence.accepts(ticket, active())) return@launch
                val next = try {
                    val list = withContext(io) { withTimeout(45_000) { load() } }
                    SavedServerListing(list, wallClock(), sourceAliasScope = identity)
                } catch (cancel: CancellationException) {
                    if (cancel is TimeoutCancellationException) previous.failedAgain(cancel, attempts[key])
                    else throw cancel
                } catch (failure: Exception) {
                    // Keep last-known rows, never claim the failed read is live.
                    previous.failedAgain(failure, attempts[key])
                }
                // A slow answer from another account, or from before a lock, may neither
                // replace current rows nor bring hidden content back.
                if (fence.accepts(ticket, active())) {
                    listings = listings + (id to next)
                    onSettled()
                }
            }
        }
    }

    /**
     * A profile with changed credentials or endpoint, or a locked gate, leaves no rows or status here.
     * While the privacy modes are still being read, what an unchanged verified profile had is kept unshown.
     */
    fun retire(evidencePending: Boolean, verified: Map<EnvironmentId, String>) {
        val open = active()
        fence.retireOutside(open)
        listings = listings.filter { (id, listing) ->
            open[id]?.let { it == listing.sourceAliasScope }
                ?: (evidencePending && verified[id] != null && verified[id] == listing.sourceAliasScope)
        }
    }

    /** Those of [loadable] whose automatic read is due at [now] on the elapsed clock. */
    fun due(loadable: List<CombinedSavedProfile>, now: Long, mode: RemoteInventoryRefresh): List<CombinedSavedProfile> =
        loadable.filter { profile ->
            val identity = profile.aliasScope ?: return@filter false
            val key = SavedProfileAutoRead.Key(EnvironmentId(profile.id), identity)
            val listing = listings[key.environment]?.takeIf { it.sourceAliasScope == identity }
            SavedProfileAutoRead.due(listing, attempts[key], now, mode)
        }
}
