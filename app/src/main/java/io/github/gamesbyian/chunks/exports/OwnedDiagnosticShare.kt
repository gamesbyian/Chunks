package io.github.gamesbyian.chunks.exports

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** User-initiated handoff only. The receiving app controls any final Save. */
internal object OwnedDiagnosticShare {
    /** Recheck the review on the main thread after I/O. Retire an unshared file even on cancellation. */
    suspend fun shareReviewed(
        context: Context, name: String, bytes: ByteArray, mime: String, label: String, current: () -> Boolean
    ) = withContext(Dispatchers.Main.immediate) {
        check(current())
        var prepared: OwnedDiagnosticExportProvider.PreparedExport? = null
        try {
            withContext(Dispatchers.IO) {
                prepared = OwnedDiagnosticExportProvider.prepare(context, name, bytes)
            }
            val export = requireNotNull(prepared)
            check(current())
            openChooser(context, export.uri, mime, label)
            export.handoff()
            Unit
        } finally {
            prepared?.let { export ->
                withContext(Dispatchers.IO + NonCancellable) { export.close() }
            }
        }
    }

    fun openChooser(context: Context, uri: Uri, mime: String, label: String) {
        require(uri.scheme == "content" && uri.authority == OwnedDiagnosticExportProvider.authority(context))
        val share = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(label, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(share, "Share $label"))
    }
}
