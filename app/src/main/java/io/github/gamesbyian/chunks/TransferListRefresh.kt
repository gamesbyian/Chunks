package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay

/** One refresh that a person asked for. Automatic reads never show here. */
internal class ListRefresh(private val read: () -> Unit = {}) {
    var active by mutableStateOf(false)
        private set
    /** The last requested refresh, until the next one: how many clients could not be read. */
    var failed by mutableStateOf<Int?>(null)
        private set

    fun start() {
        if (active) return
        failed = null
        active = true
        read()
    }

    internal fun settled(failures: Int) {
        if (!active) return
        active = false
        failed = failures
    }

    internal fun forget() { failed = null }
}

@Composable
internal fun rememberListRefresh(reading: Boolean, failed: Int, read: () -> Unit): ListRefresh {
    val latestRead by rememberUpdatedState(read)
    val refresh = remember { ListRefresh { latestRead() } }
    val failures by rememberUpdatedState(failed)
    LaunchedEffect(refresh.active, reading) {
        if (refresh.active && !reading) {
            // Long enough to be seen, and for the device's own list to be read again.
            delay(700)
            refresh.settled(failures)
        }
    }
    LaunchedEffect(refresh.failed) {
        if (refresh.failed != null) { delay(4_000); refresh.forget() }
    }
    return refresh
}

/** The list viewport. Pulling it down is the same refresh as the toolbar button. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ListRefreshBox(refresh: ListRefresh, modifier: Modifier, content: @Composable BoxScope.() -> Unit) =
    PullToRefreshBox(isRefreshing = refresh.active, onRefresh = refresh::start, modifier = modifier, content = content)
