package io.github.gamesbyian.chunks.storage

import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import org.robolectric.Robolectric

/** A directory served as Android's own storage does: a taken name gets a number, and an ID is the path. */
class WritableTreeProvider : DocumentsProvider() {
    /** Ways other storage apps misbehave. */
    enum class Fault { NONE, REUSES_A_FILE, NO_RENAME, RENAMES_DIFFERENTLY }

    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        cursor(projection).apply { row(this, documentId) }
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        cursor(projection).apply {
            (file(parentDocumentId).listFiles() ?: throw FileNotFoundException(parentDocumentId)).forEach { row(this, "$parentDocumentId/${it.name}") }
            duplicateListingFor?.takeIf { it.substringBeforeLast('/') == parentDocumentId }?.let { row(this, it) }
        }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        opened += mode to documentId
        if (writesOnce && "r" in mode && "w" in mode) throw FileNotFoundException("no such mode")
        return ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
    }
    override fun isChildDocument(parentDocumentId: String, documentId: String) = documentId.startsWith("$parentDocumentId/")

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val folder = file(parentDocumentId)
        if (fault == Fault.REUSES_A_FILE && mimeType != Document.MIME_TYPE_DIR)
            folder.listFiles()!!.firstOrNull { it.isFile }?.let { return "$parentDocumentId/${it.name}" }
        val made = unique(folder, displayName)
        check(if (mimeType == Document.MIME_TYPE_DIR) made.mkdir() else made.createNewFile())
        return "$parentDocumentId/${made.name}"
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val old = file(documentId)
        val to = unique(old.parentFile!!, if (fault == Fault.RENAMES_DIFFERENTLY) "$displayName.bin" else displayName)
        check(old.renameTo(to))
        return documentId.substringBeforeLast('/') + "/" + to.name
    }

    override fun deleteDocument(documentId: String) { check(file(documentId).delete()) }

    private fun unique(folder: File, name: String): File {
        val safe = SafFolderDelivery.shown(name)
        return (generateSequence(0) { it + 1 }).map { File(folder, if (it == 0) safe else "$safe ($it)") }.first { !it.exists() }
    }

    private fun file(id: String): File {
        val file = File(root, id.removePrefix("root").removePrefix("/")).canonicalFile
        if (!id.startsWith("root") || !file.path.startsWith(root.canonicalPath) || !file.exists()) throw FileNotFoundException(id)
        return file
    }

    private fun cursor(projection: Array<out String>?) =
        MatrixCursor((listOf("provider_extra") + (projection ?: COLUMNS).reversed()).toTypedArray())

    private fun row(cursor: MatrixCursor, id: String) {
        val file = file(id)
        var flags = if (file.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
        flags = flags or Document.FLAG_SUPPORTS_DELETE
        if (fault != Fault.NO_RENAME) flags = flags or Document.FLAG_SUPPORTS_RENAME
        cursor.addRow(cursor.columnNames.map { column ->
            when (column) {
                Document.COLUMN_DOCUMENT_ID -> id
                Document.COLUMN_DISPLAY_NAME -> if (id == "root") "My card" else file.name
                Document.COLUMN_MIME_TYPE -> if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                Document.COLUMN_SIZE -> if (file.isDirectory) null else file.length()
                Document.COLUMN_FLAGS -> flags
                else -> null
            }
        }.toTypedArray())
    }

    companion object {
        lateinit var root: File
        var fault = Fault.NONE
        var duplicateListingFor: String? = null
        /** As cloud drives do: a file can be written from its start, but not continued. */
        var writesOnce = false
        /** Every open, by mode. */
        val opened = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        private const val AUTHORITY = "io.github.gamesbyian.chunks.test.writable"
        private val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_FLAGS)

        fun install(dir: File): Uri {
            root = dir
            fault = Fault.NONE
            duplicateListingFor = null
            writesOnce = false
            opened.clear()
            Robolectric.buildContentProvider(WritableTreeProvider::class.java).create(ProviderInfo().apply {
                authority = AUTHORITY; exported = true; grantUriPermissions = true
                readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            })
            return DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root")
        }
    }
}
