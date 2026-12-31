package io.github.gamesbyian.chunks.create

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import io.github.gamesbyian.chunks.ProviderReadLane
import java.io.IOException
import java.util.BitSet

/**
 * The files a user picked for Create & Share, read through Android's document
 * providers only (no storage permission, no path guessing). Listing is
 * read-only; bytes are read later, once, by [TorrentMetainfoBuilder].
 */
internal class CreateTorrentSource private constructor(
    val name: String, val catalog: List<TorrentMetainfoBuilder.Entry>, private val omitted: BitSet,
    selectedBytes: Long?
) {
    constructor(name: String, entries: List<TorrentMetainfoBuilder.Entry>) : this(name, entries.toList(), BitSet(), null)

    // Positions in the provider listing, never a name search or a second folder scan.
    val selectedCount = catalog.size - omitted.cardinality()
    val totalBytes = selectedBytes ?: catalog.sumOf { it.sizeBytes }
    val entries by lazy { if (omitted.isEmpty) catalog else includedEntries(selectedCount) }

    fun included(index: Int) = index in catalog.indices && !omitted[index]

    fun includedEntries(limit: Int, offset: Int = 0): List<TorrentMetainfoBuilder.Entry> {
        if (offset >= selectedCount) return emptyList()
        val count = minOf(selectedCount - offset, limit)
        if (omitted.isEmpty) return catalog.subList(offset, offset + count)
        return buildList(count) {
            var index = omitted.nextClearBit(0)
            repeat(offset) { index = omitted.nextClearBit(index + 1) }
            repeat(count) {
                add(catalog[index])
                index = omitted.nextClearBit(index + 1)
            }
        }
    }

    fun withFile(index: Int, include: Boolean): CreateTorrentSource {
        require(index in catalog.indices)
        if (included(index) == include) return this
        require(include || selectedCount > 1)
        val next = BitSet().apply {
            or(omitted)
            set(index, !include)
        }
        val size = catalog[index].sizeBytes
        return CreateTorrentSource(name, catalog, next, if (include) totalBytes + size else totalBytes - size)
    }

    fun only(index: Int): CreateTorrentSource {
        require(index in catalog.indices)
        if (selectedCount == 1 && included(index)) return this
        val next = BitSet(catalog.size).apply {
            set(0, catalog.size)
            clear(index)
        }
        return CreateTorrentSource(name, catalog, next, catalog[index].sizeBytes)
    }

    companion object {
        private val listings = ProviderReadLane(2)
        private val documentColumns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        private val childColumns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE
        )

        private data class Child(val id: String, val name: String, val folder: Boolean, val size: Long)

        private suspend fun listed(read: (ProviderReadLane.Read) -> CreateTorrentSource): CreateTorrentSource =
            listings.execute(read) ?: throw IOException("Other folders or files are still being read. Try again.")

        /** One picked file becomes a single-file torrent named after it. */
        suspend fun fromDocument(context: Context, uri: Uri): CreateTorrentSource = listed { read ->
            val resolver = context.contentResolver
            var name: String? = null
            var size = -1L
            resolver.query(uri, documentColumns, null as android.os.Bundle?, read.documentSignal())?.use { c ->
                read.checkActive()
                if (c.moveToFirst()) {
                    name = c.getString(0)
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
            read.checkActive()
            val fileName = requireNotNull(name?.takeIf { it.isNotBlank() }) { "This file has no name the provider will share" }
            require(size >= 0) { "This file's provider does not report its size" }
            CreateTorrentSource(fileName, listOf(TorrentMetainfoBuilder.Entry(listOf(fileName), size) {
                requireNotNull(resolver.openInputStream(uri)) { "The file could not be opened" }
            }))
        }

        /**
         * A picked folder becomes a multi-file torrent named after the folder,
         * with every file below it in a stable (name-sorted) order.
         */
        suspend fun fromTree(context: Context, treeUri: Uri): CreateTorrentSource = listed { read ->
            val resolver = context.contentResolver
            val signal = read.documentSignal()
            val rootId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootName = displayName(context, DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId), signal)
                ?: "Shared folder"
            val entries = ArrayList<TorrentMetainfoBuilder.Entry>()
            fun walk(documentId: String, path: List<String>) {
                read.checkActive()
                require(path.size < 64) { "Folders are nested too deeply" }
                val rows = ArrayList<Child>()
                var fileRows = 0
                resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId),
                    childColumns, null as android.os.Bundle?, signal)?.use { c ->
                    while (true) {
                        read.checkActive()
                        if (!c.moveToNext()) break
                        val folder = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                        if (!folder) {
                            fileRows++
                            require(fileRows <= TorrentMetainfoBuilder.MAX_FILES - entries.size) {
                                "More than ${TorrentMetainfoBuilder.MAX_FILES} files"
                            }
                        }
                        rows += Child(c.getString(0), c.getString(1).orEmpty(), folder, if (c.isNull(3)) -1L else c.getLong(3))
                    }
                    if (c.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
                        throw IOException("The folder is still loading. Try again when the file list is ready.")
                } ?: error("This folder could not be listed")
                rows.sortBy { it.name }
                for ((id, childName, folder, size) in rows) {
                    read.checkActive()
                    val childPath = path + childName
                    if (folder) walk(id, childPath)
                    else {
                        require(size >= 0) { "The provider does not report the size of ${childPath.joinToString("/")}" }
                        require(entries.size < TorrentMetainfoBuilder.MAX_FILES) { "More than ${TorrentMetainfoBuilder.MAX_FILES} files" }
                        val document = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        entries += TorrentMetainfoBuilder.Entry(childPath, size) {
                            requireNotNull(resolver.openInputStream(document)) { "${childPath.joinToString("/")} could not be opened" }
                        }
                    }
                }
            }
            walk(rootId, emptyList())
            require(entries.isNotEmpty()) { "This folder has no files" }
            CreateTorrentSource(rootName, entries)
        }

        private fun displayName(context: Context, uri: Uri, signal: CancellationSignal): String? =
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null as android.os.Bundle?, signal)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
    }
}
