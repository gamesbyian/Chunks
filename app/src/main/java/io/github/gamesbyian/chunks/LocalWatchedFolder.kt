package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.isBidiFormattingControl
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import java.security.MessageDigest
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A read-only, device-local folder chosen independently of Discovery. */
internal class LocalWatchedFolder(
    context: Context,
    private val preferences: SharedPreferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
) {
    private val app = context.applicationContext

    data class Entry(val uri: Uri, val name: String, val sizeBytes: Long?, val generation: Long) {
        override fun toString() = "LocalWatchedFolder.Entry(private)"
    }

    sealed interface Scan {
        data class Listed(
            val folderName: String, val files: List<Entry>, val truncated: Boolean, val generation: Long,
            val pending: Set<Entry> = emptySet()
        ) : Scan {
            override fun toString() = "LocalWatchedFolder.Scan.Listed(private)"
        }
        data object Unavailable : Scan
        data object Busy : Scan
    }

    data class BackgroundStatus(val enabled: Boolean, val waiting: Int, val checked: Boolean?, val notices: Boolean = false)

    fun selected(): Uri? = preferences.getString("folder", null)?.let(Uri::parse)?.takeIf(::validTree)

    /** The folder picker can grant write access. Only persist read access. */
    fun choose(uri: Uri): Boolean {
        if (!validTree(uri)) return false
        return try {
            AndroidTreeReadGrants.whileUsing(app, uri) {
                if (!AndroidTreeReadGrants.hasRead(app, uri)) return@whileUsing false
                val previous = synchronized(selectionLock) {
                    val old = selected()
                    val edit = preferences.edit().putString("folder", uri.toString())
                    selectionGeneration++
                    if (old != uri || preferences in unconfirmedBackground) {
                        LocalWatchedFolderBackground.cancel(app)
                        edit.clearBackground()
                    }
                    if (!commitBackgroundEdit(edit)) return@whileUsing false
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
            selectionGeneration++
            LocalWatchedFolderBackground.cancel(app)
            if (!commitBackgroundEdit(preferences.edit().remove("folder").clearBackground())) return false
            old
        }
        if (previous != null) AndroidTreeReadGrants.releaseUnused(app, previous)
        return true
    }

    suspend fun scan(folder: Uri, mayRead: () -> Boolean = { true }): Scan =
        scan(folder, includePending = true, mayRead = mayRead)

    private suspend fun scan(folder: Uri, includePending: Boolean, mayRead: () -> Boolean): Scan =
        directoryReads.execute { read -> scanFolder(folder, includePending, mayRead, read) } ?: Scan.Busy

    private fun scanFolder(folder: Uri, includePending: Boolean, mayRead: () -> Boolean, read: ProviderReadLane.Read): Scan {
        val generation = selectedGeneration(folder) ?: return Scan.Unavailable
        fun active(): Boolean {
            read.checkActive()
            return mayRead() && selectedGeneration(folder) == generation && AndroidTreeReadGrants.hasRead(app, folder)
        }
        return try {
            if (!active()) return Scan.Unavailable
            val tree = SafMappedTree(app, folder).forDirectoryRead(read)
            val root = tree.root()?.takeIf { it.folder } ?: return Scan.Unavailable
            if (!active()) return Scan.Unavailable
            val listing = tree.children(root, MAX_ROWS, read.checkActive)
            val ids = listing.nodes.groupingBy { it.id }.eachCount()
            val entries = listing.nodes.asSequence().filter { node ->
                node.id != root.id && ids[node.id] == 1 &&
                    !node.folder && node.name.endsWith(".torrent", ignoreCase = true) &&
                    readableName(node.name) &&
                    (node.size == null || node.size in 1L..TorrentLinkFetcher.MAX_BYTES.toLong())
            }.sortedWith(compareBy<MappedTree.Node, String>(String.CASE_INSENSITIVE_ORDER) { it.name })
                .take(MAX_MATCHES + 1).toList()
            val visible = entries.take(MAX_MATCHES).map { Entry(Uri.parse(it.uri), it.name, it.size, generation) }
            val waiting = if (includePending) synchronized(selectionLock) {
                if (backgroundEnabled()) preferences.getStringSet(WAITING, null).orEmpty().toSet() else emptySet()
            } else emptySet()
            val pending = if (waiting.isEmpty()) emptySet() else {
                val digest = MessageDigest.getInstance("SHA-256")
                visible.filterTo(mutableSetOf()) { digest.keyFor(it) in waiting }
            }
            if (!active()) Scan.Unavailable
            else Scan.Listed(
                root.name.takeIf(::readableName).orEmpty(),
                visible,
                listing.truncated || entries.size > MAX_MATCHES,
                generation, pending
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            Scan.Unavailable
        } catch (_: RuntimeException) {
            Scan.Unavailable
        }
    }

    fun backgroundStatus(folder: Uri): BackgroundStatus = synchronized(selectionLock) {
        if (selected() != folder || !backgroundEnabled()) {
            return@synchronized BackgroundStatus(false, 0, null)
        }
        val checked = if (preferences.contains(CHECKED)) preferences.getBoolean(CHECKED, false) else null
        BackgroundStatus(true, preferences.getStringSet(WAITING, null).orEmpty().size, checked, preferences.getBoolean(NOTICES, false))
    }

    fun <T> withBackgroundSelection(block: (Uri?) -> T): T = synchronized(selectionLock) {
        block(selected()?.takeIf { backgroundEnabled() })
    }

    fun observeBackground(folder: Uri, onChanged: (BackgroundStatus) -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == BACKGROUND || key == NOTICES || key == WAITING || key == CHECKED) onChanged(backgroundStatus(folder))
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onChanged(backgroundStatus(folder))
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun setBackground(folder: Uri, enabled: Boolean): Boolean = synchronized(selectionLock) {
        if (selected() != folder || (enabled && !AndroidTreeReadGrants.hasRead(app, folder))) {
            return@synchronized false
        }
        selectionGeneration++
        if (!enabled) LocalWatchedFolderBackground.cancel(app)
        commitBackgroundEdit(preferences.edit().clearBackground().putBoolean(BACKGROUND, enabled))
    }

    fun setNotices(folder: Uri, enabled: Boolean): Boolean = synchronized(selectionLock) {
        if (selected() != folder || !backgroundEnabled()) return false
        if (enabled && (!LocalWatchedFolderBackground.allowed(app) ||
                !AndroidTreeReadGrants.hasRead(app, folder) || !WatchedFolderNotice.available(app))) return false
        selectionGeneration++
        if (!enabled) WatchedFolderNotice.clear(app)
        val saved = commitBackgroundEdit(preferences.edit().putBoolean(NOTICES, enabled))
        if (!saved) LocalWatchedFolderBackground.cancel(app)
        saved
    }

    /** A background check lists candidate documents. Reading metainfo still requires manual review. */
    suspend fun checkInBackground(mayRead: () -> Boolean) {
        val (folder, generation) = synchronized(selectionLock) {
            val tree = selected() ?: return
            if (!backgroundEnabled() || !mayRead()) return
            tree to selectionGeneration
        }
        fun active() = mayRead() && synchronized(selectionLock) {
            generation == selectionGeneration && selected() == folder && backgroundEnabled()
        }
        val scan = scan(folder, includePending = false, mayRead = ::active)
        if (scan == Scan.Busy) return
        val entries = (scan as? Scan.Listed)?.takeUnless { it.truncated }?.files?.let(::digestKeys)
        val operation = currentCoroutineContext()
        synchronized(selectionLock) {
            operation.ensureActive()
            if (!active()) return
            val complete = entries?.takeIf { AndroidTreeReadGrants.hasRead(app, folder) }
            val edit = preferences.edit().putBoolean(CHECKED, complete != null)
            var arrivals = 0
            if (complete != null) {
                val previous = preferences.getStringSet(BASELINE, null)
                val waiting = preferences.getStringSet(WAITING, null).orEmpty()
                val found = if (previous == null) emptySet() else complete - previous
                arrivals = found.size
                edit.putStringSet(BASELINE, complete).putStringSet(WAITING, (waiting intersect complete) + found)
            }
            if (!edit.commit()) return
            if (complete != null && preferences.getStringSet(WAITING, null).isNullOrEmpty()) {
                WatchedFolderNotice.clear(app)
            } else if (arrivals > 0 && preferences.getBoolean(NOTICES, false)) {
                WatchedFolderNotice.post(app, arrivals) { active() && AndroidTreeReadGrants.hasRead(app, folder) }
            }
        }
    }

    fun markSeen(folder: Uri, listing: Scan.Listed, entry: Entry): Boolean =
        markReviewed(folder, listing, setOf(entry))

    fun markReviewed(folder: Uri, listing: Scan.Listed, entries: Set<Entry>): Boolean = synchronized(selectionLock) {
        if (entries.size !in 1..MAX_MATCHES || !listing.pending.containsAll(entries) ||
            !listing.files.containsAll(entries) || selectedGeneration(folder) != listing.generation ||
            !backgroundEnabled() || !AndroidTreeReadGrants.hasRead(app, folder)) return false
        val waiting = preferences.getStringSet(WAITING, null).orEmpty()
        val keys = digestKeys(entries)
        if (keys.size != entries.size || !waiting.containsAll(keys)) return false
        val remaining = waiting - keys
        if (!preferences.edit().putStringSet(WAITING, remaining).commit()) return false
        if (remaining.isEmpty()) WatchedFolderNotice.clear(app)
        true
    }

    fun canReviewNames(folder: Uri, listing: Scan.Listed): Boolean =
        selectedGeneration(folder) == listing.generation && AndroidTreeReadGrants.hasRead(app, folder)

    /** Re-admit the chosen item in the exact folder before opening the shared Add review. */
    suspend fun review(
        folder: Uri,
        entry: Entry,
        mayRead: () -> Boolean = { true }
    ): ExternalAddSource.TorrentDocument? {
        if (!mayRead()) return null
        val generation = selectedGeneration(folder) ?: return null
        if (entry.generation != generation) return null
        val fresh = scan(folder, includePending = false) { mayRead() && selectedGeneration(folder) == generation } as? Scan.Listed ?: return null
        if (entry !in fresh.files || selectedGeneration(folder) != generation || !mayRead()) return null
        return try {
            val read = SharedTorrentDocument.preparePickedLocal(app.contentResolver, entry.uri,
                current = { mayRead() && selectedGeneration(folder) == generation }) { document ->
                PendingLocalAdd(document.preview, document.bytes,
                    watchedOrigin = WatchedOrigin.eligible(folder, entry, document))
            }
            currentCoroutineContext().ensureActive()
            if (entry.sizeBytes != null && entry.sizeBytes != read.bytes.size.toLong()) return null
            if (!mayRead() || selectedGeneration(folder) != generation ||
                !AndroidTreeReadGrants.hasRead(app, folder)) return null
            ExternalAddSource.TorrentDocument(entry.uri, read)
        } catch (cancelled: CancellationException) {
            throw cancelled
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
            name.none { it.isISOControl() || it.isBidiFormattingControl() }

    private fun digestKeys(entries: Collection<Entry>): Set<String> {
        val digest = MessageDigest.getInstance("SHA-256")
        return entries.mapTo(HashSet()) { digest.keyFor(it) }
    }

    private fun MessageDigest.keyFor(entry: Entry): String =
        digest("${entry.uri}\u0000${entry.name}\u0000${entry.sizeBytes}".toByteArray(Charsets.UTF_8)).toHexString()

    private fun SharedPreferences.Editor.clearBackground() =
        remove(BACKGROUND).remove(NOTICES).remove(BASELINE).remove(WAITING).remove(CHECKED)

    /** Both helpers are called with the selection lock. A failed commit may have changed the process cache. */
    private fun backgroundEnabled(): Boolean = preferences !in unconfirmedBackground && preferences.getBoolean(BACKGROUND, false)

    private fun commitBackgroundEdit(edit: SharedPreferences.Editor): Boolean {
        unconfirmedBackground[preferences] = Unit
        val saved = try { edit.commit() } catch (_: RuntimeException) { false }
        if (saved) unconfirmedBackground.remove(preferences)
        return saved
    }

    companion object {
        const val PREFS = "chunks_local_watched_folder_v1"
        const val MAX_MATCHES = 24
        private const val MAX_ROWS = 256
        private const val MAX_NAME = 256
        private const val NOTICES = "arrival_notices"
        private const val BACKGROUND = "check_in_background"
        private const val BASELINE = "background_known"
        private const val WAITING = "background_waiting"
        private const val CHECKED = "background_check_complete"
        private val selectionLock = Any()
        private val directoryReads = ProviderReadLane(2)
        private val unconfirmedBackground = WeakHashMap<SharedPreferences, Unit>()
        private var selectionGeneration = 0L
    }
}
