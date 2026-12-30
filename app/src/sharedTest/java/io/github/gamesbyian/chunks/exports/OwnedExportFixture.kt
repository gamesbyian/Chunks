package io.github.gamesbyian.chunks.exports

import android.content.Context
import android.net.Uri

/** Publishes test bytes for a real provider reader without opening Android's chooser. */
internal fun publishOwnedExportFixture(context: Context, name: String, bytes: ByteArray): Uri =
    OwnedDiagnosticExportProvider.prepare(context, name, bytes).handoff()
