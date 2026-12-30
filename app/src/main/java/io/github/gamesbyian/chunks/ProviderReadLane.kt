package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import java.io.InputStream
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

/** One read-only descriptor lifetime for bounded documents explicitly chosen for review. */
internal object ProviderDocumentRead {
    private val reads = ProviderReadLane(2)

    suspend fun <T> read(
        resolver: ContentResolver, uri: Uri, unavailable: () -> T, busy: () -> T,
        exactRaw: Boolean = false, inspect: (InputStream, ProviderReadLane.Read) -> T
    ): T {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) return unavailable()
        val result = reads.execute { read ->
            val signal = read.documentSignal()
            fun inspectAsset(asset: AssetFileDescriptor?): T {
                if (asset == null) return unavailable()
                return asset.use { descriptor ->
                    descriptor.createInputStream().use { input -> inspect(input, read) }
                }
            }
            val value = try {
                if (exactRaw) {
                    val provider = resolver.acquireUnstableContentProviderClient(uri)
                        ?: return@execute Result.success(unavailable())
                    provider.use { inspectAsset(it.openAssetFile(uri, "r", signal)) }
                } else {
                    // Preserve the resolver’s ordinary document representation, including a
                    // provider that serves read-only content through openTypedAssetFile.
                    inspectAsset(resolver.openAssetFileDescriptor(uri, "r", signal))
                }
            } catch (_: java.io.IOException) { unavailable() }
            catch (_: android.os.RemoteException) { unavailable() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: RuntimeException) { unavailable() }
            // A completed nullable inspection must not look like a rejected worker slot.
            Result.success(value)
        }
        return if (result == null) busy() else result.getOrThrow()
    }
}
