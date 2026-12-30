package io.github.gamesbyian.chunks

import android.os.CancellationSignal
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

/** Bound blocking provider calls even when a provider keeps running after the caller leaves. */
internal class ProviderReadLane(capacity: Int) {
    private val slots = Semaphore(capacity)

    class Read internal constructor(
        val checkActive: () -> Unit,
        private val stillActive: () -> Boolean,
        private val onCancel: (() -> Unit) -> Unit
    ) {
        val active: Boolean get() = stillActive()

        /** Only Android reads create a platform signal. The cancellation request may itself call Binder. */
        fun documentSignal(): CancellationSignal = CancellationSignal().also { signal ->
            onCancel {
                try {
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                        try { signal.cancel() } catch (_: RuntimeException) { /* Provider already unavailable. */ }
                    }
                } catch (_: RejectedExecutionException) { /* The read still owns its slot until it exits. */ }
            }
        }
    }

    /** Null means no worker was admitted. */
    suspend fun <T : Any> execute(read: (Read) -> T): T? {
        val operation = currentCoroutineContext()
        return suspendCancellableCoroutine { caller ->
            if (!slots.tryAcquire()) {
                caller.resume(null)
                return@suspendCancellableCoroutine
            }
            try {
                Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                    val completed = try {
                        operation.ensureActive()
                        Result.success(read(Read(operation::ensureActive, { caller.isActive }) { cancel ->
                            caller.invokeOnCancellation { cancel() }
                        }))
                    } catch (cancel: CancellationException) {
                        caller.cancel(cancel)
                        return@dispatch
                    } catch (failure: Throwable) {
                        Result.failure(failure)
                    } finally {
                        slots.release()
                    }
                    caller.resumeWith(completed)
                }
            } catch (_: RejectedExecutionException) {
                slots.release()
                caller.resume(null)
            }
        }
    }
}
