package io.github.gamesbyian.chunks.exports

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import io.github.gamesbyian.chunks.shareReviewedPrivateDocument

/** User-initiated handoff only. The receiving app controls any final Save. */
internal object OwnedDiagnosticShare {
    /** Recheck the review on the main thread after I/O. Retire an unshared file even on cancellation. */
    suspend fun shareReviewed(
        context: Context, name: String, bytes: ByteArray, mime: String, label: String, current: () -> Boolean
    ) {
        // Stay on the reviewing Compose scope across the private document I/O.
        check(Looper.myLooper() == Looper.getMainLooper() && current())
        check(shareReviewedPrivateDocument(context, name, { bytes }) { uri ->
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
        context.startActivity(Intent.createChooser(share, "Share $label"))
    }
}
