package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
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

/**
 * One confirmed client-setting change at a time, under exact-client authority. [ClientSettingEdit]
 * permits one write per invocation, so a second activation of the same confirmation before
 * recomposition must be rejected here, synchronously, before any coroutine starts. The authority
 * captured at confirmation (the caller's selected client, saved-credential generation, privacy
 * policy and lifecycle, and the section's presence) is re-checked by [RemoteWriteOwnerFence] up to
 * the wire write; a change refuses the write before dispatch.
 */
internal class GuardedSettingApply internal constructor(private val ownerCurrent: () -> Boolean) {
    private val inFlight = AtomicBoolean(false)
    internal val shown = AtomicBoolean(true)

    /**
     * Starts [edit] only if no change is in flight and [stillReviewed] holds; returns whether it
     * started. [begin] runs before the coroutine starts; [settle] runs once with the outcome;
     * [release] always runs last.
     */
    fun <S : Any> start(
        scope: CoroutineScope, stillReviewed: () -> Boolean, begin: () -> Unit,
        edit: suspend () -> SettingEditOutcome<S>,
        settle: (SettingEditOutcome<S>) -> Unit, release: () -> Unit
    ): Boolean {
        if (!inFlight.compareAndSet(false, true)) return false
        if (!stillReviewed()) {
            inFlight.set(false)
            return false
        }
        val credentialEpoch = RemoteCredentialLock.capture()
        val policyEpoch = TransferPrivacyPolicyStore.revision
        val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
        val authority = {
            shown.get() && ownerCurrent() && RemoteCredentialLock.current(credentialEpoch) &&
                policyEpoch == TransferPrivacyPolicyStore.revision &&
                lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision
        }
        begin()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val outcome = try {
                    withContext(RemoteWriteOwnerFence(authority)) { edit() }
                } catch (cancel: CancellationException) {
                    // The fence refuses before dispatch; only cancellation of the section propagates.
                    if (!currentCoroutineContext().isActive) throw cancel
                    SettingEditOutcome.Refused("The selected connection changed; nothing was written")
                } catch (_: Exception) {
                    SettingEditOutcome.Uncertain("The client's reply was lost; refresh before trying again")
                }
                settle(outcome)
            } finally {
                inFlight.set(false)
                release()
            }
        }
        return true
    }
}

@Composable
internal fun rememberGuardedSettingApply(key: Any, ownerCurrent: () -> Boolean): GuardedSettingApply {
    val latestOwner = androidx.compose.runtime.rememberUpdatedState(ownerCurrent)
    val guard = remember(key) { GuardedSettingApply { latestOwner.value() } }
    DisposableEffect(guard) { onDispose { guard.shown.set(false) } }
    return guard
}
