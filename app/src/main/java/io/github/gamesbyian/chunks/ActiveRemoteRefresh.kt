package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** When the connected rTorrent client was last read, whoever asked, and how many reads in a row have failed. */
internal class ActiveRemoteReads {
    var lastAttempt: Long? = null
        private set
    var failures = 0
        private set
    private var reading = false

    /** A read the previous composition was making was cancelled with it: neither a success nor a failure. */
    fun attached() { reading = false }

    fun dispatched(now: Long) { lastAttempt = now }

    fun observe(loading: Boolean, failed: Boolean, now: Long) {
        if (loading && !reading) lastAttempt = now
        if (!loading && reading) failures = if (failed) failures + 1 else 0
        reading = loading
    }
}

/** Current facts of the live composition, read when a tick asks and never captured. */
internal class ActiveRemoteState(
    val loading: () -> Boolean,
    val failed: () -> Boolean,
    val signInRefused: () -> Boolean,
    val hasListing: () -> Boolean,
    /** The transfer list is on screen, no Connect or credential change is running and no inline review would be lost. */
    val mayRead: () -> Boolean
)

/**
 * O210: the connected rTorrent client follows the same saved refresh choice as every other client. This only decides
 * when the existing fenced [refresh] runs. Manual stops this timer, never the read that settles an uncertain write.
 * [reads] is retained with the session, so recreating the screen neither reads again early nor forgets a retry delay.
 */
@Composable
internal fun ActiveRemoteRefresh(session: Any?, reads: ActiveRemoteReads, state: ActiveRemoteState, refresh: () -> Unit) {
    val mode = rememberRemoteInventoryRefresh()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current by rememberUpdatedState(state)
    val latestRefresh by rememberUpdatedState(refresh)
    LaunchedEffect(session, reads, lifecycle, mode) {
        if (session == null) return@LaunchedEffect
        reads.attached()
        launch {
            snapshotFlow { current.loading() to current.failed() }.collect { (loading, failed) ->
                reads.observe(loading, failed, SystemClock.elapsedRealtime())
            }
        }
        // Manual stops only the timer: a manual read that works still ends the retry delay.
        if (mode?.periodMillis == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (current.mayRead() && mode.due(current.loading(), reads.failures, current.hasListing(),
                        reads.lastAttempt, now, current.signInRefused())) {
                    reads.dispatched(now)
                    latestRefresh()
                }
                delay(SavedProfileAutoRead.TICK_MS)
            }
        }
    }
}
