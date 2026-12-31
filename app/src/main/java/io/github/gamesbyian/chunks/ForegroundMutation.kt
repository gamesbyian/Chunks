package io.github.gamesbyian.chunks

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Keep admission and settlement in the same screen or retained Add coroutine. */
internal fun CoroutineScope.launchMutation(
    admit: () -> Boolean,
    settle: () -> Unit,
    observe: (suspend () -> Unit)? = null,
    change: suspend CoroutineScope.() -> Unit
) = launch(start = CoroutineStart.UNDISPATCHED) {
    // Give the click its immediate latch, but take nothing from a scope that already left.
    ensureActive()
    if (!admit()) return@launch
    try {
        change()
    } finally {
        settle()
    }
    observe?.invoke()
}
