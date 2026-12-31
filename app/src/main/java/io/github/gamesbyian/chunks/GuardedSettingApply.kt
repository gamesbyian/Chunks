package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One confirmed client-setting change at a time, under exact-client authority. [ClientSettingEdit]
 * permits one write per invocation, so a second activation of the same confirmation before
 * recomposition must be rejected here, synchronously, before any coroutine starts. The authority
 * is a [Witness] captured before the reviewed reading was taken (saved-credential generation,
 * privacy policy and lifecycle) plus the caller's selected client and the section's presence. It
 * is checked before launch and re-checked by [RemoteWriteOwnerFence] up to the wire write, so a
 * change at any point after the reviewed read, including before a saved confirmation callback
 * is invoked without recomposition, refuses the write before dispatch.
 */
internal class GuardedSettingApply internal constructor(private val ownerCurrent: () -> Boolean) {
    private val inFlight = AtomicBoolean(false)
    internal val shown = AtomicBoolean(true)

    /** The authority under which one reviewed reading was taken. */
    internal inner class Witness internal constructor() {
        private val credentialEpoch = RemoteCredentialLock.capture()
        private val policyEpoch = TransferPrivacyPolicyStore.revision
        private val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
        fun current(): Boolean = shown.get() && ownerCurrent() && RemoteCredentialLock.current(credentialEpoch) &&
            policyEpoch == TransferPrivacyPolicyStore.revision &&
            lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision
    }

    /** Capture before reading the values a person will review; pair the witness with that reading. */
    fun capture(): Witness = Witness()

    /**
     * Starts [edit] only if no change is in flight and [stillReviewed] holds; returns whether it
     * started. [begin] runs before the coroutine starts; [settle] runs once with the outcome;
     * [release] always runs last.
     */
    fun <S : Any> start(
        scope: CoroutineScope, witness: Witness?, stillReviewed: () -> Boolean, begin: () -> Unit,
        edit: suspend () -> SettingEditOutcome<S>,
        settle: (SettingEditOutcome<S>) -> Unit, release: () -> Unit
    ): Boolean {
        if (!inFlight.compareAndSet(false, true)) return false
        // Lost authority also empties the reviewed reading, so it must be told apart from a review
        // that was merely replaced: the first is refused aloud, the second is ignored.
        val lost = witness != null && !witness.current()
        if (!lost && !stillReviewed()) {
            inFlight.set(false)
            return false
        }
        begin()
        if (witness == null || !witness.current()) {
            try {
                settle(SettingEditOutcome.Refused(CHANGED))
            } finally {
                inFlight.set(false)
                release()
            }
            return true
        }
        val authority = { witness.current() }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val outcome = try {
                    withContext(RemoteWriteOwnerFence(authority)) { edit() }
                } catch (cancel: CancellationException) {
                    // The fence refuses before dispatch; only cancellation of the section propagates.
                    if (!currentCoroutineContext().isActive) throw cancel
                    SettingEditOutcome.Refused(CHANGED)
                } catch (_: Exception) {
                    SettingEditOutcome.Uncertain(tr("common.the_clients_reply_was_lost_refresh_before",
                        "The client's reply was lost; refresh before trying again"))
                }
                settle(outcome)
            } finally {
                inFlight.set(false)
                release()
            }
        }
        return true
    }

    private companion object {
        val CHANGED: String get() = tr("common.the_selected_connection_changed_nothing_was_written",
            "The selected connection changed; nothing was written")
    }
}

@Composable
internal fun rememberGuardedSettingApply(key: Any, ownerCurrent: () -> Boolean): GuardedSettingApply {
    val latestOwner = androidx.compose.runtime.rememberUpdatedState(ownerCurrent)
    val guard = remember(key) { GuardedSettingApply { latestOwner.value() } }
    DisposableEffect(guard) { onDispose { guard.shown.set(false) } }
    return guard
}


/** The current read and its authority belong to the same refresh, including when an old callback runs. */
internal class ReviewedSettingRead<S : Any>(private val guard: GuardedSettingApply) {
    private class Observation<S>(val value: S?, val witness: GuardedSettingApply.Witness)

    var revision by mutableIntStateOf(0)
        private set
    var loading by mutableStateOf(true)
        private set
    private var observation by mutableStateOf<Observation<S>?>(null)

    val current: S? get() = observation?.takeIf { it.witness.current() }?.value
    val witness: GuardedSettingApply.Witness? get() = observation?.witness
    val absent: Boolean get() = observation?.let { it.value == null && it.witness.current() } == true

    fun refresh() {
        observation = null
        loading = true
        revision++
    }

    suspend fun read(revision: Int, load: suspend () -> S?) {
        val started = guard.capture()
        try {
            val observed = withTimeoutOrNull(45_000) { Observation(load(), started) }
            if (revision == this.revision && observed != null && started.current()) observation = observed
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // A private client reply could not be confirmed.
        } finally {
            if (revision == this.revision) loading = false
        }
    }
}

@Composable
internal fun <S : Any> rememberReviewedSettingRead(
    guard: GuardedSettingApply, resetReview: () -> Unit = {}, load: suspend () -> S?
): ReviewedSettingRead<S> {
    val read = remember(guard) { ReviewedSettingRead<S>(guard) }
    val revision = read.revision
    LaunchedEffect(read, revision) {
        resetReview()
        read.read(revision, load)
    }
    return read
}
