package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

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
        resolver.query(uri, COLUMNS, null as android.os.Bundle?, directorySignal)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val reportedId = c.getString(0)
            if (requireReportedId && reportedId != id) return@use null
            val root = node(reportedId ?: id, c)
            if (requireReportedId && c.moveToNext()) null else root
        }
    }

    /** Limits provider rows examined, including malformed rows lacking a document ID. */
    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing = provider {
        require(rowLimit > 0)
        checkActive()
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder.id), COLUMNS, null as android.os.Bundle?, directorySignal)?.use { c ->
            val nodes = ArrayList<MappedTree.Node>()
            var examined = 0
            while (c.moveToNext()) {
                checkActive()
                if (examined == rowLimit) return@use MappedTree.Listing(nodes, examined, truncated = true)
                examined++
                c.getString(0)?.let { nodes.add(node(it, c)) }
            }
            MappedTree.Listing(nodes, examined, truncated = c.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
        } ?: throw IOException("This folder could not be listed")
    }

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream = provider {
        val asset = resolver.openAssetFileDescriptor(Uri.parse(file.uri), "r")
            ?: throw FileNotFoundException("not readable")
        try {
            val declared = asset.declaredLength
            if (declared >= 0 && (offset > declared || length > declared - offset))
                throw IOException("The document range is unavailable")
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
        catch (error: IllegalArgumentException) { throw IOException("The folder's app refused the read", error) }
        catch (error: UnsupportedOperationException) { throw IOException("The folder's app refused the read", error) }
        catch (error: android.os.OperationCanceledException) { throw IOException("The folder read was cancelled", error) }

    private fun node(id: String, c: android.database.Cursor): MappedTree.Node {
        val mime = c.getString(2)
        return MappedTree.Node(id, c.getString(1).orEmpty(), mime == DocumentsContract.Document.MIME_TYPE_DIR,
            if (c.isNull(3)) null else c.getLong(3), DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), mime)
    }

    private companion object {
        val COLUMNS = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
    }
}
