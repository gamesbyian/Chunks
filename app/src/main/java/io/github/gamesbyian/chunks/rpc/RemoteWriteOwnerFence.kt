package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import io.github.gamesbyian.chunks.l10n.tr

/** Revocable exact-client authority, checked on the caller and at each wire dispatch. */
internal class RemoteWriteOwnerFence(private val ownerCurrent: () -> Boolean) :
    AbstractCoroutineContextElement(Key) {
    class OwnerChanged : CancellationException(tr("rpc.remote_write_owner_fence.remote_write_owner_changed", "Remote write owner changed"))

    fun ensureCurrent() {
        if (!ownerCurrent()) throw OwnerChanged()
    }

    companion object Key : CoroutineContext.Key<RemoteWriteOwnerFence> {
        suspend fun check() {
            val context = currentCoroutineContext()
            context.ensureActive()
            context[Key]?.ensureCurrent()
        }
    }
}
