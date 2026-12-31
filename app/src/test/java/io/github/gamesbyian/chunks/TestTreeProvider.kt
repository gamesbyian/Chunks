package io.github.gamesbyian.chunks

import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import org.robolectric.Robolectric

/**
 * A plain directory served as an Android documents provider, the way an SMB, WebDAV
 * or SFTP app serves a share. Document IDs are "root" and "root/<relative path>";
 * a tree URI for "root" is the whole share.
 */
class TestTreeProvider : DocumentsProvider() {
    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID))
            .apply { addRow(arrayOf("share", "root")) }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        cursor(projection).apply {
            row(this, documentId)
            if (documentId == "root") onRootRead()
        }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        cursor(projection).apply {
            onChildrenRead()
            (file(parentDocumentId).listFiles() ?: throw FileNotFoundException(parentDocumentId)).sortedBy { it.name }
                .forEach { row(this, "$parentDocumentId/${it.name}") }
        }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun isChildDocument(parentDocumentId: String, documentId: String) =
        documentId.startsWith("$parentDocumentId/")

    private fun file(id: String): File {
        if (id != "root" && !id.startsWith("root/")) throw FileNotFoundException(id)
        val f = File(root, id.removePrefix("root").removePrefix("/")).canonicalFile
        if (f != root.canonicalFile && !f.path.startsWith(root.canonicalPath + File.separator)) throw FileNotFoundException(id)
        return f
    }

    private fun cursor(projection: Array<out String>?): MatrixCursor {
        val columns = projection ?: COLUMNS
        return MatrixCursor(if (reorderProjection) (listOf("provider_extra") + columns.reversed()).toTypedArray() else columns)
    }

    private fun row(c: MatrixCursor, id: String) {
        val f = file(id)
        c.addRow(c.columnNames.map { column ->
            when (column) {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
                DocumentsContract.Document.COLUMN_DISPLAY_NAME -> if (id == "root") root.name else f.name
                DocumentsContract.Document.COLUMN_MIME_TYPE ->
                    if (f.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                DocumentsContract.Document.COLUMN_SIZE -> if (f.isDirectory) null else f.length()
                else -> null
            }
        }.toTypedArray())
    }

    companion object {
        const val AUTHORITY = "io.github.gamesbyian.chunks.test.tree"
        lateinit var root: File
        private var reorderProjection = false
        private var onRootRead: () -> Unit = {}
        private var onChildrenRead: () -> Unit = {}
        private val COLUMNS = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)

        /** Registers the provider over [dir] and returns the tree URI of the whole share. */
        fun install(
            dir: File, reorderColumns: Boolean = false, afterRootRead: () -> Unit = {}, onChildrenQuery: () -> Unit = {}
        ): android.net.Uri {
            root = dir
            reorderProjection = reorderColumns
            onRootRead = afterRootRead
            onChildrenRead = onChildrenQuery
            Robolectric.buildContentProvider(TestTreeProvider::class.java).create(ProviderInfo().apply {
                authority = AUTHORITY; exported = true; grantUriPermissions = true
                readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            })
            return DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root")
        }
    }
}
