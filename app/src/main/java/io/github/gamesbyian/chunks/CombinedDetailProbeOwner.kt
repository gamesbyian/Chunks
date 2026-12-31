package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.model.EnvironmentCapabilities
import io.github.gamesbyian.chunks.model.EnvironmentCapabilitySnapshot
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.RemoteProbe
import io.github.gamesbyian.chunks.rpc.RemoteStallEvidence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Screen-lifetime owner of two independently supersedable, read-only probes.
 * Call bind/request and observe the results on the screen's main dispatcher.
 * A rendered callback carries the immutable binding that offered it, never
 * a freshly issued ticket for an old RPC lambda. Reconnect, focus, privacy
 * epoch and freshness changes invalidate even a binding that later reappears.
 */
internal class CombinedDetailProbeOwner(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO
) {
    internal class Binding internal constructor(
        val session: Any,
        val environment: EnvironmentId,
        val focus: UnifiedTransferKey,
        val privacyEpoch: String
    )

    private var binding: Binding? = null
    private val capability = Probe<EnvironmentCapabilitySnapshot>()
    private val stall = Probe<RemoteStallEvidence>()

    fun bind(
        session: Any?,
        environment: EnvironmentId?,
        focus: UnifiedTransferKey?,
        authorized: Boolean,
        privacyEpoch: String
    ): Binding? {
        val previous = binding
        val valid = authorized && session != null && environment != null &&
            focus != null && focus.environment == environment
        if (valid && previous != null && previous.session === session &&
            previous.environment == environment && previous.focus == focus &&
            previous.privacyEpoch == privacyEpoch) return previous
        val next = if (valid) Binding(requireNotNull(session), requireNotNull(environment),
            requireNotNull(focus), privacyEpoch) else null
        binding = next
        return next
    }

    private class Request(val binding: Binding)

    private class Probe<T> {
        var job: Job? = null
        var pending by mutableStateOf<Request?>(null)
        var evidence by mutableStateOf<Pair<Binding, T>?>(null)
        var failure by mutableStateOf<Pair<Binding, String>?>(null)

        fun retire(binding: Binding) {
            if (pending?.binding === binding) {
                pending = null
                val old = job
                job = null
                old?.cancel()
            }
            if (evidence?.first === binding) evidence = null
            if (failure?.first === binding) failure = null
        }
    }

    /** Called by the composition when this binding leaves, even if the same account returns later. */
    fun retire(rendered: Binding) {
        if (binding === rendered) binding = null
        capability.retire(rendered)
        stall.retire(rendered)
    }

    val capabilitySnapshot get() = capability.evidence?.takeIf { it.first === binding }?.second
    val capabilityInProgress get() = capability.pending?.let { it.binding === binding } == true
    val capabilityError get() = capability.failure?.takeIf { it.first === binding }?.second
    val stallReport get() = stall.evidence?.takeIf { it.first === binding }?.second
    val stallInProgress get() = stall.pending?.let { it.binding === binding } == true
    val stallError get() = stall.failure?.takeIf { it.first === binding }?.second

    fun requestCapabilities(rendered: Binding?, probe: suspend () -> RemoteProbe) {
        request(rendered, capability,
            tr("combined_detail_probe_owner.the_client_capability_check_timed_out_no",
                "The client capability check timed out; no methods were verified."),
            tr("combined_detail_probe_owner.the_signed_in_remote_client_did_not",
                "The signed-in remote client did not complete the read-only check.")) { key ->
            EnvironmentCapabilities.fromProbe(key.environment, probe(), System.currentTimeMillis())
        }
    }

    fun requestStall(rendered: Binding?, inspect: suspend (String) -> RemoteStallEvidence) {
        request(rendered, stall,
            tr("combined_detail_probe_owner.the_exact_transfer_check_timed_out_its",
                "The exact transfer check timed out. Its current state is unknown."),
            tr("combined_detail_probe_owner.the_signed_in_remote_client_could_not",
                "The signed-in remote client could not finish the exact transfer check.")) { key ->
            inspect(key.focus.infoHash)
        }
    }

    private fun <T> request(
        rendered: Binding?,
        state: Probe<T>,
        timeoutMessage: String,
        failureMessage: String,
        read: suspend (Binding) -> T
    ) {
        // Reject an old callback BEFORE beginning a request: it must not
        // supersede an already pending request on the newly bound client.
        if (rendered == null || rendered !== binding) return
        val request = Request(rendered)
        val previous = state.job
        state.pending = request
        state.evidence = null
        state.failure = null
        fun current() = binding === rendered && state.pending === request
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!current()) return@launch
                val observed = withContext(io) {
                    withTimeout(15_000L) { read(rendered) }
                }
                if (current()) state.evidence = rendered to observed
            } catch (cancel: CancellationException) {
                if (cancel !is TimeoutCancellationException) throw cancel
                if (current()) state.failure = rendered to timeoutMessage
            } catch (_: Exception) {
                // Fixed copy only: RPC errors may contain private paths,
                // tracker URLs or credentials.
                if (current()) state.failure = rendered to failureMessage
            } finally {
                if (state.pending === request) {
                    state.pending = null
                    state.job = null
                }
            }
        }
        state.job = job
        previous?.cancel()
        job.start()
    }
}
