package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import kotlinx.coroutines.withTimeoutOrNull

/** A provider can retain an already-open pipe or ignore cancellation while opening it. */
internal object LocalChecksumManifestDocument {
    private const val TIMEOUT_MILLIS = 20_000L

    suspend fun review(
        context: Context,
        uri: Uri,
        algorithm: LocalChecksumComparison.Algorithm,
        inventory: List<LocalTransferFile>
    ): LocalChecksumManifest.ReviewResult = withTimeoutOrNull(TIMEOUT_MILLIS) {
        ProviderDocumentRead.read<LocalChecksumManifest.ReviewResult>(context.contentResolver, uri, ::unavailable,
            { LocalChecksumManifest.ReviewResult.Refused("Earlier document reads are still waiting for their providers.") },
            exactRaw = true) { input, read ->
            LocalChecksumManifest.review(input, algorithm, inventory) { !read.active }
        }
    } ?: LocalChecksumManifest.ReviewResult.Refused("The checksum document's provider took too long to respond.")

    suspend fun deliveryDigest(context: Context, uri: Uri, expectedSize: Long, current: () -> Boolean): String? {
        if (!current() || uri.scheme != "content" || uri.authority.isNullOrBlank()) return null
        return withTimeoutOrNull(TIMEOUT_MILLIS) {
            ProviderDocumentRead.read<String?>(context.contentResolver, uri, { null }, { null }, exactRaw = true) { stream, read ->
                deliveryDocumentDigest(stream, expectedSize) { read.active && current() }
            }
        }
    }

    private fun unavailable() =
        LocalChecksumManifest.ReviewResult.Refused("The selected checksum document could not be opened or read.")
}
