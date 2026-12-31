package io.github.gamesbyian.chunks.storage

import android.content.ContentResolver
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.OpenableColumns

private val nameColumn = arrayOf(OpenableColumns.DISPLAY_NAME)
private val sizeColumn = arrayOf(OpenableColumns.SIZE)
private val metadataColumns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)

internal data class OpenableDocumentMetadata(val name: String?, val size: Long?)

internal fun ContentResolver.openableDocumentName(uri: Uri, signal: CancellationSignal? = null): String? =
    openableRow(uri, nameColumn, signal) { it.openableName() }

internal fun ContentResolver.openableDocumentSize(uri: Uri): Long? =
    openableRow(uri, sizeColumn, null) { it.openableSize() }

internal fun ContentResolver.openableDocumentMetadata(
    uri: Uri, signal: CancellationSignal
): OpenableDocumentMetadata? = openableRow(uri, metadataColumns, signal) {
    OpenableDocumentMetadata(it.openableName(), it.openableSize())
}

private inline fun <T> ContentResolver.openableRow(
    uri: Uri, columns: Array<String>, signal: CancellationSignal?, read: (Cursor) -> T
): T? {
    val cursor = if (signal == null) query(uri, columns, null, null, null)
        else query(uri, columns, null as Bundle?, signal)
    return cursor?.use { if (it.moveToFirst()) read(it) else null }
}

internal fun Cursor.openableName(): String? {
    val index = getColumnIndex(OpenableColumns.DISPLAY_NAME)
    return if (index >= 0) getString(index) else null
}

private fun Cursor.openableSize(): Long? {
    val index = getColumnIndex(OpenableColumns.SIZE)
    return if (index >= 0 && !isNull(index)) getLong(index) else null
}

/** Metadata for one already authorized openable document. Keep the caller's column order. */
internal fun openableDocumentCursor(projection: Array<out String>?, name: String, size: Long): Cursor {
    val columns = projection ?: metadataColumns
    return MatrixCursor(columns, 1).apply {
        val row = newRow()
        for (column in columns) row.add(when (column) {
            OpenableColumns.DISPLAY_NAME -> name
            OpenableColumns.SIZE -> size
            else -> null
        })
    }
}
