package io.github.gamesbyian.chunks.create

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.gamesbyian.chunks.ProviderReadLane
import io.github.gamesbyian.chunks.storage.DocumentTreeRow
import io.github.gamesbyian.chunks.storage.openableDocumentMetadata
import io.github.gamesbyian.chunks.storage.openableDocumentName
import java.io.IOException
import java.util.BitSet
import io.github.gamesbyian.chunks.l10n.tr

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
        private data class Child(val id: String, val name: String, val folder: Boolean, val size: Long)

        private suspend fun listed(read: (ProviderReadLane.Read) -> CreateTorrentSource): CreateTorrentSource =
            listings.execute(read) ?: throw IOException(tr("create.create_torrent_source.other_folders_or_files_are_still_being",
                "Other folders or files are still being read. Try again."))

        /** One picked file becomes a single-file torrent named after it. */
        suspend fun fromDocument(context: Context, uri: Uri): CreateTorrentSource = listed { read ->
            val resolver = context.contentResolver
            val metadata = resolver.openableDocumentMetadata(uri, read.documentSignal())
            read.checkActive()
            val fileName = requireNotNull(metadata?.name?.takeIf { it.isNotBlank() }) { tr("create.create_torrent_source.this_file_has_no_name_the_provider",
                "This file has no name the provider will share") }
            val size = metadata?.size
            require(size != null && size >= 0) { tr("create.create_torrent_source.this_files_provider_does_not_report_its",
                "This file's provider does not report its size") }
            CreateTorrentSource(fileName, listOf(TorrentMetainfoBuilder.Entry(listOf(fileName), size) {
                requireNotNull(resolver.openInputStream(uri)) { tr("create.create_torrent_source.the_file_could_not_be_opened",
                    "The file could not be opened") }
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
            val rootName = resolver.openableDocumentName(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId), signal
            )
                ?: tr("create.create_torrent_source.shared_folder", "Shared folder")
            val entries = ArrayList<TorrentMetainfoBuilder.Entry>()
            fun walk(documentId: String, path: List<String>) {
                read.checkActive()
                require(path.size < 64) { tr("create.create_torrent_source.folders_are_nested_too_deeply", "Folders are nested too deeply") }
                val rows = ArrayList<Child>()
                var fileRows = 0
                resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId),
                    DocumentTreeRow.columns, null as android.os.Bundle?, signal)?.use { c ->
                    val row = DocumentTreeRow(c)
                    while (true) {
                        read.checkActive()
                        if (!c.moveToNext()) break
                        val folder = row.folder
                        if (!folder) {
                            fileRows++
                            require(fileRows <= TorrentMetainfoBuilder.MAX_FILES - entries.size) {
                                tr("create.create_torrent_source.more_than_files",
                                    "More than {maxFILES} files",
                                    TorrentMetainfoBuilder.MAX_FILES)
                            }
                        }
                        rows += Child(requireNotNull(row.id), row.name, folder, row.size ?: -1L)
                    }
                    if (c.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
                        throw IOException(tr("create.create_torrent_source.the_folder_is_still_loading_try_again",
                            "The folder is still loading. Try again when the file list is ready."))
                } ?: error(tr("common.this_folder_could_not_be_listed", "This folder could not be listed"))
                rows.sortBy { it.name }
                for ((id, childName, folder, size) in rows) {
                    read.checkActive()
                    val childPath = path + childName
                    if (folder) walk(id, childPath)
                    else {
                        require(size >= 0) { tr("create.create_torrent_source.the_provider_does_not_report_the_size",
                            "The provider does not report the size of {childPath}",
                            childPath.joinToString("/")) }
                        require(entries.size < TorrentMetainfoBuilder.MAX_FILES) { tr("create.create_torrent_source.more_than_files",
                            "More than {maxFILES} files",
                            TorrentMetainfoBuilder.MAX_FILES) }
                        val document = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        entries += TorrentMetainfoBuilder.Entry(childPath, size) {
                            requireNotNull(resolver.openInputStream(document)) { tr("create.create_torrent_source.could_not_be_opened",
                                "{childPath} could not be opened",
                                childPath.joinToString("/")) }
                        }
                    }
                }
            }
            walk(rootId, emptyList())
            require(entries.isNotEmpty()) { tr("create.create_torrent_source.this_folder_has_no_files", "This folder has no files") }
            CreateTorrentSource(rootName, entries)
        }
    }
}
