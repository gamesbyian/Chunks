package io.github.gamesbyian.chunks.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.provider.OpenableColumns

/** Metadata for one already authorized openable document. Keep the caller's column order. */
internal fun openableDocumentCursor(projection: Array<out String>?, name: String, size: Long): Cursor {
    val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return MatrixCursor(columns, 1).apply {
        val row = newRow()
        for (column in columns) row.add(when (column) {
            OpenableColumns.DISPLAY_NAME -> name
            OpenableColumns.SIZE -> size
            else -> null
        })
    }
}
