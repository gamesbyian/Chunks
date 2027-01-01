package io.github.gamesbyian.chunks.local

import io.github.gamesbyian.chunks.launchMutation
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.LocalAddAttemptSession
import io.github.gamesbyian.chunks.LocalDeviceInventory
import io.github.gamesbyian.chunks.LocalMutationFence
import io.github.gamesbyian.chunks.UniversalAddExecutionScope
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr
import kotlinx.coroutines.CoroutineScope

/**
 * The on-device screen's operational state: its outcome text, whether a change is under way, and the one
 * way it changes the engine. Every pane shares it.
 */
internal class LocalActionState(
    private val inventory: LocalDeviceInventory,
    private val screenScope: () -> CoroutineScope,
    /** An accepted Add keeps this scope, so leaving the screen does not cancel it. */
    private val addScope: () -> CoroutineScope?,
    private val addAttempt: () -> LocalAddAttemptSession?
) {
    // Screens delegate to these state objects, which stay the same across compositions.
    val messageState = mutableStateOf<String?>(null)
    var message by messageState
    /** The latest outcome that needs attention. Chosen where the outcome is known, never guessed from text. */
    val problemOutcomeState = mutableStateOf<String?>(null)
    var problemOutcome by problemOutcomeState

    val busyState = mutableStateOf(false)
    var busy by busyState

    fun noteProblem(text: String) {
        message = text
        problemOutcome = text
    }

    /** The admission gate is process-wide: leaving and returning must not revive controls before a fresh read. */
    fun mutate(
        retainAddAfterNavigation: Boolean = false,
        onBlocked: (() -> Unit)? = null,
        operation: suspend () -> Unit
    ) {
        val executionScope = if (retainAddAfterNavigation)
            UniversalAddExecutionScope.select(addScope(), screenScope()) else screenScope()
        val adding = addAttempt()?.takeIf { retainAddAfterNavigation }
        executionScope.launchMutation(
            admit = {
                if (busy || inventory.frame.stale || !LocalMutationFence.revision.beginMutation()) {
                    message = tr("local_engine_screen.a_prior_native_action_needs_a_fresh",
                        "A prior native action needs a fresh confirmed transfer list before another change.")
                    onBlocked?.invoke()
                    false
                } else true
            },
            settle = {
                LocalMutationFence.revision.settledMutation()
                inventory.markStale()
                adding?.attention = problemOutcome != null && problemOutcome == message
                adding?.working = false
                busy = false
            }
        ) {
            // A new native mutation invalidates cross-command growth attribution.
            inventory.invalidateForMutation()
            busy = true
            adding?.working = true
            adding?.attention = false
            operation()
        }
    }
}
