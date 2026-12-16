package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalBackingIdentity
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import java.io.File
import java.io.FileDescriptor

/**
 * Turns a matching renamed-file check into a reviewed in-place reattachment
 * (TRANSFER-FILE-RECOVERY, Local per-file mapping admission).
 *
 * The selected Android document is bound to exactly one regular file inside the transfer's
 * own Place by device, inode and length; a same-content copy elsewhere proves content only and
 * is refused. Immediately before dispatch the grant is reopened and the backing identity and
 * complete-piece comparison are repeated. The engine then commits the map without moving,
 * renaming, creating or deleting any file, and its own stopped recheck decides verification.
 */
internal object LocalFileReattachment {
    sealed interface Outcome {
        val message: String
        data class Reattached(val path: String, val verified: Boolean, val progressPpm: Int?) : Outcome {
            override val message get() = if (verified)
                "Reattached. The transfer now uses $path and every piece of it verified. It stays stopped until you Start it."
            else "Reattached $path, but its pieces did not all verify. The transfer stays stopped; Start is refused until Recheck files verifies it."
        }
        data class Refused(override val message: String) : Outcome
        data class Uncertain(override val message: String) : Outcome
    }

    private const val MAX_DEPTH = 8
    private const val MAX_ENTRIES = 20_000

    fun reattach(
        resolver: ContentResolver, review: LocalRenamedFileCheck.Review, documents: List<Uri>,
        port: () -> LocalDetailsPort?, cancelled: () -> Boolean = { false }
    ): Outcome {
        val status = port()?.status(review.hash)?.takeIf { it.stopped && review.current(port()) }
            ?: return Outcome.Refused(LocalRenamedFileCheck.Result.CHANGED.message)
        val place = LocalReattachmentBackingProof.Place.observe(File(status.savePath))
            ?: return Outcome.Refused("The transfer's folder cannot be confirmed")
        val document = documents.firstOrNull()?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }
            ?: return Outcome.Refused("The selected file is unavailable")
        val (relative, selected) = resolver.openFileDescriptor(document, "r")?.use { parcel ->
            val path = candidate(place, parcel.fileDescriptor, review.window.length, cancelled) ?: return@use null
            val pin = LocalReattachmentBackingProof.observe(place, path, review.window.length, parcel.fileDescriptor)
                ?: return@use null
            path to pin
        } ?: return Outcome.Refused(
            "The selected file must be a single, unshared file inside this transfer's folder. A copy elsewhere is not used.")
        // Repeat the complete-piece comparison against a freshly opened grant.
        val checked = LocalRenamedFileCheck.check(resolver, document, review, port, documents.drop(1), selected, cancelled)
        if (checked != LocalRenamedFileCheck.Result.MATCH) return Outcome.Refused(review.message(checked))
        // The identity of the last bound descriptor is what the engine must find at its commit.
        val bound = resolver.openFileDescriptor(document, "r")?.use { parcel ->
            LocalReattachmentBackingProof.observe(place, relative, review.window.length, parcel.fileDescriptor)
                ?.takeIf { it == selected }?.let { LocalBackingIdentity(it.dev, it.inode, it.size) }
        }
        if (bound == null || cancelled()) return Outcome.Refused("The selected file changed. Check it again.")
        val fresh = port()?.status(review.hash)
        if (fresh == null || !review.current(port()) || fresh.nativeReviewToken != status.nativeReviewToken)
            return Outcome.Refused(LocalRenamedFileCheck.Result.CHANGED.message)
        val engine = port() ?: return Outcome.Refused(LocalRenamedFileCheck.Result.CHANGED.message)
        return when (val result = engine.relinkFiles(review.hash, status.nativeReviewToken, status.savePath,
            mapOf(review.window.index to relative), mapOf(review.window.index to bound)) {
                !cancelled() && LocalReattachmentBackingProof.stillCurrent(place, relative, selected)
            }) {
            is LocalFileRelink.Relinked -> Outcome.Reattached(relative, result.verified, result.status?.progressPpm)
            is LocalFileRelink.Refused -> Outcome.Refused(result.reason)
            is LocalFileRelink.Uncertain -> Outcome.Uncertain(result.reason)
        }
    }

    /**
     * The Place-relative path of the one regular file whose device and inode equal the opened
     * descriptor's, found by a bounded walk that never follows links. Null when absent, shared
     * (more than one link) or the walk exceeds its budget.
     */
    internal fun candidate(place: LocalReattachmentBackingProof.Place, fd: FileDescriptor, length: Long,
                           cancelled: () -> Boolean = { false }): String? {
        val selected = Os.fstat(fd)
        if (!OsConstants.S_ISREG(selected.st_mode) || selected.st_size != length || selected.st_nlink != 1L) return null
        var seen = 0
        var queue = listOf(place.root to "")
        for (depth in 0..MAX_DEPTH) {
            val next = ArrayList<Pair<File, String>>()
            for ((folder, prefix) in queue) {
                val names = folder.list() ?: continue
                for (name in names.sorted()) {
                    if (cancelled() || ++seen > MAX_ENTRIES) return null
                    val child = File(folder, name)
                    val stat = try { Os.lstat(child.path) } catch (_: Exception) { continue }
                    val path = if (prefix.isEmpty()) name else "$prefix/$name"
                    when {
                        OsConstants.S_ISREG(stat.st_mode) && stat.st_dev == selected.st_dev &&
                            stat.st_ino == selected.st_ino -> return path.takeIf { place.current() }
                        OsConstants.S_ISDIR(stat.st_mode) && depth < MAX_DEPTH -> next += child to path
                    }
                }
            }
            queue = next
        }
        return null
    }
}
