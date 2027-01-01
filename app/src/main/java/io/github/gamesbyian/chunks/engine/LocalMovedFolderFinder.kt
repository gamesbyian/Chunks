package io.github.gamesbyian.chunks.engine

import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.RecoveryFrontier
import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.RecoveryRanking
import java.nio.file.attribute.BasicFileAttributes

/**
 * Read-only first stage of "Find files to restore transfer" (TRANSFER-FILE-RECOVERY) for a
 * Local job whose whole folder was moved outside Chunks: the files are gone from the job's
 * folder, and the same layout (same internal names) exists under another folder inside the
 * Local Places. It reads directory listings and file sizes only, within a bounded budget, never
 * follows a link outside its root, and opens, renames or deletes nothing.
 *
 * [RecoveryRanking] decides which folder is read next; the budget, and what counts as a candidate,
 * stay the same whatever it says.
 *
 * A candidate is only a *plausible* location: sizes and names never certify content. The
 * engine's piece recheck after an approved rebind is what establishes verified pieces.
 */
internal object LocalMovedFolderFinder {
    const val MAX_DIRECTORIES = 4_000
    const val MAX_DEPTH = 6
    const val MAX_CANDIDATES = 8
    private const val MAX_LISTED_ENTRIES = 50_000

    data class Entry(val path: String, val length: Long)

    /** Size and modification time of one present file, so a later step can tell it changed. */
    data class Seen(val path: String, val length: Long, val modified: Long)

    /** Attached by the engine to a candidate from one exact stopped registration and Place. */
    data class RebindReview(
        val nativeReviewToken: String,
        val original: File,
        val originalResolved: File,
        val destinationResolved: File,
        val identity: io.github.gamesbyian.chunks.model.TorrentIdentity
    )

    data class Candidate(
        /** The folder that would become the transfer's save folder. */
        val saveFolder: File,
        val present: Int,
        val complete: Int,
        val total: Int,
        val seen: List<Seen>,
        val rebindReview: RebindReview? = null
    )

    sealed interface Result {
        /** Some files are still where the transfer expects them: not a moved folder. */
        data class NotMoved(val presentAtOriginal: Int, val total: Int) : Result
        data class Found(val candidates: List<Candidate>, val truncated: Boolean) : Result
        data class NoneFound(val truncated: Boolean) : Result
        data class Unknown(val reason: String) : Result
    }

    fun find(
        originalFolder: File,
        entries: List<Entry>,
        searchRoots: List<File>,
        hints: RecoveryHints = RecoveryHints(),
        known: Collection<LocalBackingIdentity> = emptyList(),
        cancelled: () -> Boolean = { false }
    ): Result = find(originalFolder, entries, searchRoots, MAX_LISTED_ENTRIES, hints, known, cancelled = cancelled)

    internal fun find(
        originalFolder: File,
        entries: List<Entry>,
        searchRoots: List<File>,
        maxListedEntries: Int,
        hints: RecoveryHints = RecoveryHints(),
        known: Collection<LocalBackingIdentity> = emptyList(),
        visiting: (File) -> Unit = {},
        cancelled: () -> Boolean = { false }
    ): Result {
        require(maxListedEntries in 1..MAX_LISTED_ENTRIES)
        if (entries.isEmpty()) return Result.Unknown(tr("engine.local_moved_folder_finder.the_transfer_has_no_files_to_look",
            "The transfer has no files to look for"))
        val atOriginal = try { entries.count { File(originalFolder, it.path).exists() } } catch (_: Exception) {
            return Result.Unknown(tr("engine.local_moved_folder_finder.the_original_folder_could_not_be_read",
                "The original folder could not be read"))
        }
        if (atOriginal > 0) return Result.NotMoved(atOriginal, entries.size)
        // The first path component every entry shares: a multi-file torrent's own folder, or the
        // single file. A candidate save folder must contain it.
        val anchor = entries.first().path.substringBefore('/')
        val originalCanonical = canonical(originalFolder)
        val candidates = ArrayList<Candidate>()
        var visited = 0
        var remainingEntries = maxListedEntries
        var truncated = false
        val queue = RecoveryFrontier<Folder>()
        val ranking = RecoveryRanking(hints.copy(files = entries.map { it.path to it.length }, original = originalCanonical))
        val roots = searchRoots.mapNotNull { root -> canonical(root)?.let { root to it } }.distinctBy { it.second }
        roots.forEach { (dir, path) -> ranking.folder(path).let { queue.add(Folder(dir, 0, it), it) } }
        val rootPaths = roots.map { it.second }
        while (queue.isNotEmpty()) {
            if (cancelled()) return Result.Unknown(tr("common.search_stopped", "Search stopped"))
            if (visited >= MAX_DIRECTORIES) { truncated = true; break }
            val (dir, depth, score) = queue.next()
            visited++
            visiting(dir)
            val here = canonical(dir) ?: continue
            // Never follow a link out of the searched Places.
            if (rootPaths.none { here == it || here.startsWith("$it/") }) continue
            if (here != originalCanonical && File(dir, anchor).exists()) {
                evaluate(dir, entries)?.let { candidates += it }
                if (candidates.size >= MAX_CANDIDATES) { truncated = true; break }
            }
            if (depth >= MAX_DEPTH) continue
            if (remainingEntries == 0) { truncated = true; continue }
            val children = ArrayList<Pair<File, Int>>()
            try {
                Files.newDirectoryStream(dir.toPath()).use { listed ->
                    val iterator = listed.iterator()
                    while (remainingEntries > 0) {
                        if (cancelled()) return Result.Unknown(tr("common.search_stopped", "Search stopped"))
                        if (!iterator.hasNext()) break
                        val child = iterator.next().toFile()
                        remainingEntries--
                        val seen = attributes(child)
                        if (seen?.isDirectory == true) {
                            val modified = seen.lastModifiedTime().toMillis()
                            // Java reports the modification time again where the system has no creation time.
                            val born = seen.creationTime().toMillis().takeIf { it != modified }
                            children += child to ranking.folder("$here/${child.name}", score, modified, born)
                        }
                    }
                    if (remainingEntries == 0) truncated = true
                }
            } catch (_: IOException) {
                truncated = true
            } catch (_: DirectoryIteratorException) {
                truncated = true
            } catch (_: SecurityException) {
                truncated = true
            }
            children.sortedBy { it.first.name }.forEach { (child, rank) -> queue.add(Folder(child, depth + 1, rank), rank) }
        }
        return if (candidates.isEmpty()) Result.NoneFound(truncated)
        else Result.Found(candidates.sortedWith(compareByDescending<Candidate> { it.complete }.thenByDescending { it.present }
            .thenByDescending { candidate -> if (known.isEmpty()) 0 else candidate.seen.count { same(File(candidate.saveFolder, it.path), known) } }),
            truncated)
    }

    private data class Folder(val dir: File, val depth: Int, val score: Int)

    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    } catch (_: Exception) { null }

    /** A file the transfer used before, renamed on the same volume. Ids are reused, so this only orders choices. */
    private fun same(file: File, known: Collection<LocalBackingIdentity>) = LocalBackingIdentity.of(file.toPath()) in known

    /**
     * A folder is a candidate when at least one expected file is there, none is larger than
     * expected or of the wrong kind, and every present file stays inside the folder.
     */
    fun evaluate(saveFolder: File, entries: List<Entry>): Candidate? = try { evaluateOrNull(saveFolder, entries) } catch (_: Exception) { null }

    private fun evaluateOrNull(saveFolder: File, entries: List<Entry>): Candidate? {
        val base = canonical(saveFolder) ?: return null
        val seen = ArrayList<Seen>()
        var complete = 0
        for (entry in entries) {
            val file = File(saveFolder, entry.path)
            if (!file.exists()) continue
            if (!file.isFile) return null
            val inside = canonical(file) ?: return null
            if (!inside.startsWith("$base/")) return null
            val length = file.length()
            if (length > entry.length) return null
            if (length == entry.length) complete++
            seen += Seen(entry.path, length, file.lastModified())
        }
        return if (seen.isEmpty()) null else Candidate(saveFolder, seen.size, complete, entries.size, seen)
    }

    private fun canonical(file: File): String? = try { file.canonicalPath } catch (_: Exception) { null }
}
