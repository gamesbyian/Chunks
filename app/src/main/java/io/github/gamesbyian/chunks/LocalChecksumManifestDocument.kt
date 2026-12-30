package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** A provider can retain an already-open pipe or ignore cancellation while opening it. */
internal object LocalChecksumManifestDocument {
    private val reads = ProviderReadLane(2)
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
        val result = reads.execute { read ->
            val signal = read.documentSignal()
            val value = try {
                val resolver = context.contentResolver
                resolver.acquireUnstableContentProviderClient(uri)?.use { provider ->
                    provider.openAssetFile(uri, "r", signal)?.use { asset ->
                        asset.createInputStream().use { input -> inspect(input) { !read.active } }
                    }
                } ?: unavailable()
            } catch (_: java.io.IOException) { unavailable() }
            catch (_: android.os.RemoteException) { unavailable() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: RuntimeException) { unavailable() }
            // A missing document is a completed nullable result, not a refused slot.
            Result.success(value)
        }
        if (result == null) busy else result.getOrThrow()
    }

    private fun unavailable() =
        LocalChecksumManifest.ReviewResult.Refused("The selected checksum document could not be opened or read.")
}
