package io.github.gamesbyian.chunks.storage

import android.database.Cursor
import android.provider.DocumentsContract.Document

/** Column positions for the current row of a DocumentsProvider cursor. Never retains or copies the row itself. */
internal class DocumentTreeRow(private val cursor: Cursor) {
    private val idIndex = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
    private val nameIndex = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
    private val mimeIndex = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
    private val sizeIndex = cursor.getColumnIndex(Document.COLUMN_SIZE)
    private val flagsIndex = cursor.getColumnIndex(Document.COLUMN_FLAGS)

    val id: String? get() = if (idIndex >= 0) cursor.getString(idIndex) else null
    val name: String get() = cursor.getString(nameIndex).orEmpty()
    val mime: String? get() = cursor.getString(mimeIndex)
    val folder: Boolean get() = mime == Document.MIME_TYPE_DIR
    val size: Long? get() = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null
    val flags: Int get() = if (flagsIndex >= 0) cursor.getInt(flagsIndex) else 0

    companion object {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        val writableColumns = columns + Document.COLUMN_FLAGS
    }
}
