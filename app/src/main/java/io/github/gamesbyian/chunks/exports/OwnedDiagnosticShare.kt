package io.github.gamesbyian.chunks.exports

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** User-initiated handoff only. The receiving app controls any final Save. */
internal object OwnedDiagnosticShare {
    /** Recheck the review on the main thread after I/O. Retire an unshared file even on cancellation. */
    suspend fun shareReviewed(
        context: Context, name: String, bytes: ByteArray, mime: String, label: String, current: () -> Boolean
    ) {
        // Stay on the reviewing Compose scope across the private document I/O.
        check(Looper.myLooper() == Looper.getMainLooper() && current())
        check(shareReviewedPrivateDocument(context, name, { bytes }, reviewStillCurrent = { true }) { uri ->
            check(Looper.myLooper() == Looper.getMainLooper() && current())
            openChooser(context, uri, mime, label)
        })
    }

    fun openChooser(context: Context, uri: Uri, mime: String, label: String) {
        require(uri.scheme == "content" && uri.authority == OwnedDiagnosticExportProvider.authority(context))
        val share = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(label, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(share, tr("exports.owned_diagnostic_share.share", "Share {label}", label)))
    }
}

/** Stage approved bytes once, then recheck their source separately from the chooser permission. */
internal suspend fun shareReviewedPrivateDocument(
    context: Context, filename: String, reviewedBytes: () -> ByteArray?, reviewStillCurrent: () -> Boolean,
    prepare: (Context, String, ByteArray) -> OwnedDiagnosticExportProvider.PreparedExport =
        { ctx, name, bytes -> OwnedDiagnosticExportProvider.prepare(ctx, name, bytes) },
    mayHandoff: () -> Boolean = { true },
    handoff: (Uri) -> Unit
): Boolean {
    var prepared: OwnedDiagnosticExportProvider.PreparedExport? = null
    try {
        val stillReviewed = withContext(Dispatchers.IO) {
            val bytes = reviewedBytes() ?: return@withContext false
            prepared = prepare(context, filename, bytes)
            reviewStillCurrent()
        }
        if (!stillReviewed) return false
        currentCoroutineContext().ensureActive()
        if (!mayHandoff()) return false
        val export = requireNotNull(prepared)
        handoff(export.uri)
        export.handoff()
        prepared = null
        return true
    } finally {
        prepared?.let { export ->
            withContext(NonCancellable + Dispatchers.IO) {
                try { export.close() } catch (_: java.io.IOException) {
                    android.util.Log.w("ChunksPrivateExport", "Pending private export cleanup could not be confirmed")
                }
            }
        }
    }
}
