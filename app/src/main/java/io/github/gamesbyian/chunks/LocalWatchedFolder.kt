package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

/** A read-only, device-local folder chosen independently of Discovery. */
internal class LocalWatchedFolder(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class Entry(val uri: Uri, val name: String, val sizeBytes: Long?) {
        override fun toString() = "LocalWatchedFolder.Entry(private)"
    }

    sealed interface Scan {
        data class Listed(val folderName: String, val files: List<Entry>, val truncated: Boolean) : Scan {
            override fun toString() = "LocalWatchedFolder.Scan.Listed(private)"
        }
        data object Unavailable : Scan
    }

    fun selected(): Uri? = preferences.getString("folder", null)?.let(Uri::parse)?.takeIf(::validTree)

    /** The folder picker can grant write access. Only persist read access. */
    fun choose(uri: Uri): Boolean {
        if (!validTree(uri)) return false
        return try {
            AndroidTreeReadGrants.whileUsing(app, uri) {
                if (!AndroidTreeReadGrants.hasRead(app, uri)) return@whileUsing false
                val previous = synchronized(selectionLock) {
                    val old = selected()
                    if (!preferences.edit().putString("folder", uri.toString()).commit()) return@whileUsing false
                    selectionGeneration++
                    old
                }
                if (previous != null && previous != uri) AndroidTreeReadGrants.releaseUnused(app, previous)
                true
            }
        } catch (_: RuntimeException) {
            false
        }
    }

    fun forget(): Boolean {
        val previous = synchronized(selectionLock) {
            val old = selected()
            if (!preferences.edit().remove("folder").commit()) return false
            selectionGeneration++
            old
        }
        if (previous != null) AndroidTreeReadGrants.releaseUnused(app, previous)
        return true
    }

    fun scan(folder: Uri): Scan {
        val generation = selectedGeneration(folder) ?: return Scan.Unavailable
        return try {
            val tree = SafMappedTree(app, folder)
            val root = tree.root(requireReportedId = true)?.takeIf { it.folder } ?: return Scan.Unavailable
            val listing = tree.children(root, MAX_ROWS)
            val ids = listing.nodes.groupingBy { it.id }.eachCount()
            val entries = listing.nodes.asSequence().filter { node ->
                node.id != root.id && ids[node.id] == 1 &&
                    !node.folder && node.name.endsWith(".torrent", ignoreCase = true) &&
                    readableName(node.name) &&
                    (node.size == null || node.size in 1L..TorrentLinkFetcher.MAX_BYTES.toLong())
            }.map { Entry(Uri.parse(it.uri), it.name, it.size) }
                .sortedWith(compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.name })
                .toList()
            if (selectedGeneration(folder) != generation || !AndroidTreeReadGrants.hasRead(app, folder)) Scan.Unavailable
            else Scan.Listed(
                root.name.takeIf(::readableName).orEmpty(),
                entries.take(MAX_MATCHES),
                listing.truncated || entries.size > MAX_MATCHES
            )
        } catch (_: IOException) {
            Scan.Unavailable
        } catch (_: RuntimeException) {
            Scan.Unavailable
        }
    }

    /** Re-admit the chosen item in the exact folder before opening the shared Add review. */
    fun review(
        folder: Uri,
        entry: Entry,
        mayRead: () -> Boolean = { true }
    ): ExternalAddSource.TorrentDocument? {
        if (!mayRead()) return null
        val generation = selectedGeneration(folder) ?: return null
        val fresh = scan(folder) as? Scan.Listed ?: return null
        if (entry !in fresh.files || selectedGeneration(folder) != generation || !mayRead()) return null
        return try {
            val read = SharedTorrentDocument.read(app.contentResolver, entry.uri)
            if (!mayRead() || selectedGeneration(folder) != generation ||
                !AndroidTreeReadGrants.hasRead(app, folder)) return null
            ExternalAddSource.TorrentDocument(entry.uri, PendingLocalAdd(read.preview, read.bytes))
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun selectedGeneration(folder: Uri): Long? = synchronized(selectionLock) {
        selectionGeneration.takeIf { selected() == folder }
    }

    private fun validTree(uri: Uri): Boolean =
        uri.scheme == "content" && !uri.authority.isNullOrBlank() && DocumentsContract.isTreeUri(uri)

    private fun readableName(name: String): Boolean =
        name.length in 1..MAX_NAME &&
            name.none { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }

    companion object {
        const val PREFS = "chunks_local_watched_folder_v1"
        const val MAX_MATCHES = 24
        private const val MAX_ROWS = 256
        private const val MAX_NAME = 256
        private val selectionLock = Any()
        private var selectionGeneration = 0L
    }
}
