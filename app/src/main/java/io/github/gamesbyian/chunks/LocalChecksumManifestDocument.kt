package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** A provider can retain an already-open pipe or ignore cancellation while opening it. */
internal object LocalChecksumManifestDocument {
    private val reads = Semaphore(2)
    private const val TIMEOUT_MILLIS = 20_000L

    suspend fun review(
        context: Context,
        uri: Uri,
        algorithm: LocalChecksumComparison.Algorithm,
        inventory: List<LocalTransferFile>
    ): LocalChecksumManifest.ReviewResult = read<LocalChecksumManifest.ReviewResult>(context, uri, ::unavailable,
        LocalChecksumManifest.ReviewResult.Refused("Earlier document reads are still waiting for their providers.")) { input, cancelled ->
        LocalChecksumManifest.review(input, algorithm, inventory, cancelled)
    } ?: LocalChecksumManifest.ReviewResult.Refused("The checksum document's provider took too long to respond.")

    suspend fun deliveryDigest(context: Context, uri: Uri, expectedSize: Long, current: () -> Boolean): String? {
        if (!current() || uri.scheme != "content" || uri.authority.isNullOrBlank()) return null
        return read<String?>(context, uri, { null }, null) { stream, cancelled ->
            deliveryDocumentDigest(stream, expectedSize) { !cancelled() && current() }
        }
    }

    private suspend fun <T> read(context: Context, uri: Uri, unavailable: () -> T, busy: T,
        inspect: (java.io.InputStream, () -> Boolean) -> T): T? = withTimeoutOrNull(TIMEOUT_MILLIS) {
        suspendCancellableCoroutine<T> { caller ->
            if (!reads.tryAcquire()) {
                caller.resume(busy)
                return@suspendCancellableCoroutine
            }
            val signal = CancellationSignal()
            caller.invokeOnCancellation {
                // Cancelling an open can cross Binder. Keep that call off the UI thread.
                Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                    try { signal.cancel() } catch (_: RuntimeException) {
                        // The caller already stopped waiting. A held read keeps its capacity slot.
                    }
                }
            }
            try {
                Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                    val result = try {
                        if (!caller.isActive) return@dispatch
                        val resolver = context.contentResolver
                        resolver.acquireUnstableContentProviderClient(uri)?.use { provider ->
                            provider.openAssetFile(uri, "r", signal)?.use { asset ->
                                asset.createInputStream().use { input ->
                                    inspect(input) { !caller.isActive }
                                }
                            }
                        } ?: unavailable()
                    } catch (_: java.io.IOException) { unavailable() }
                    catch (_: android.os.RemoteException) { unavailable() }
                    catch (cancel: CancellationException) { caller.cancel(cancel); return@dispatch }
                    catch (_: RuntimeException) { unavailable() }
                    finally { reads.release() }
                    // An absent caller cannot publish a review from a late result.
                    caller.resume(result)
                }
            } catch (_: RejectedExecutionException) {
                reads.release()
                caller.resume(unavailable())
            }
        }
    }

    private fun unavailable() =
        LocalChecksumManifest.ReviewResult.Refused("The selected checksum document could not be opened or read.")
}
