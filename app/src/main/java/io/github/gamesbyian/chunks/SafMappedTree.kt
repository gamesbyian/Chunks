package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import io.github.gamesbyian.chunks.storage.DocumentTreeRow
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import io.github.gamesbyian.chunks.l10n.tr

/** A folder chosen with the Android folder picker, read through its documents provider. */
internal class SafMappedTree(
    private val context: Context, private val tree: Uri, private val directorySignal: CancellationSignal? = null
) : MappedTree {
    override fun forDirectoryRead(read: ProviderReadLane.Read): MappedTree =
        SafMappedTree(context, tree, read.documentSignal())

    private val resolver get() = context.contentResolver

    override fun root(): MappedTree.Node? = root(requireReportedId = true)

    fun root(requireReportedId: Boolean): MappedTree.Node? = provider {
        if (!AndroidTreeReadGrants.hasRead(context, tree)) return@provider null
        val id = DocumentsContract.getTreeDocumentId(tree)
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        resolver.query(uri, DocumentTreeRow.columns, null as android.os.Bundle?, directorySignal)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val row = DocumentTreeRow(c)
            val reportedId = row.id
            if (requireReportedId && reportedId != id) return@use null
            val root = node(reportedId ?: id, row)
            if (requireReportedId && c.moveToNext()) null else root
        }
    }

    /** Limits provider rows examined, including malformed rows lacking a document ID. */
    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing = provider {
        require(rowLimit > 0)
        checkActive()
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder.id), DocumentTreeRow.columns, null as android.os.Bundle?, directorySignal)?.use { c ->
            val row = DocumentTreeRow(c)
            val nodes = ArrayList<MappedTree.Node>()
            var examined = 0
            while (c.moveToNext()) {
                checkActive()
                if (examined == rowLimit) return@use MappedTree.Listing(nodes, examined, truncated = true)
                examined++
                row.id?.let { nodes.add(node(it, row)) }
            }
            MappedTree.Listing(nodes, examined, truncated = c.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
        } ?: throw IOException(tr("common.this_folder_could_not_be_listed", "This folder could not be listed"))
    }

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream = provider {
        val asset = resolver.openAssetFileDescriptor(Uri.parse(file.uri), "r")
            ?: throw FileNotFoundException(tr("saf_mapped_tree.not_readable", "not readable"))
        try {
            val declared = asset.declaredLength
            if (declared >= 0 && (offset > declared || length > declared - offset))
                throw IOException(tr("saf_mapped_tree.the_document_range_is_unavailable", "The document range is unavailable"))
            val start = Math.addExact(asset.startOffset, offset)
            val stream = ParcelFileDescriptor.AutoCloseInputStream(asset.parcelFileDescriptor)
            if (start != 0L) {
                try {
                    stream.channel.position(start)
                } catch (failure: IOException) {
                    if (asset.startOffset == 0L) throw MappedTree.NonSeekable()
                    throw failure
                }
            }
            // The mapper reads at most length bytes from this positioned descriptor.
            stream
        } catch (failure: Exception) {
            runCatching { asset.close() }
            throw failure
        }
    }

    /** Another app's provider can refuse with any runtime error; each is an unreadable folder, never a crash. */
    private inline fun <T> provider(read: () -> T): T = try { read() }
        catch (error: IllegalArgumentException) { throw IOException(tr("saf_mapped_tree.the_folders_app_refused_the_read",
            "The folder's app refused the read"), error) }
        catch (error: UnsupportedOperationException) { throw IOException(tr("saf_mapped_tree.the_folders_app_refused_the_read",
            "The folder's app refused the read"), error) }
        catch (error: android.os.OperationCanceledException) { throw IOException(tr("saf_mapped_tree.the_folder_read_was_cancelled",
            "The folder read was cancelled"), error) }

    private fun node(id: String, row: DocumentTreeRow): MappedTree.Node {
        val mime = row.mime
        return MappedTree.Node(id, row.name, mime == DocumentsContract.Document.MIME_TYPE_DIR, row.size,
            DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), mime)
    }
}
