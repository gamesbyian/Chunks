package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.PinnedRegularFile
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalPayloadCollisionSurvey
import java.io.File
import java.io.FileDescriptor

/** Read-only proof for a reviewed native path and an already open Android document. */
internal object LocalReattachmentBackingProof {
    class Place private constructor(
        private val supplied: File,
        val root: File,
        private val device: Long,
        private val inode: Long
    ) {
        fun current(): Boolean = try {
            val stat = Os.lstat(supplied.path)
            OsConstants.S_ISDIR(stat.st_mode) && stat.st_dev == device && stat.st_ino == inode &&
                supplied.canonicalFile == root
        } catch (_: Exception) { false }

        companion object {
            fun observe(root: File): Place? = try {
                val stat = Os.lstat(root.path)
                if (!root.isAbsolute || root.toPath().any { it.toString() == ".." } ||
                    !OsConstants.S_ISDIR(stat.st_mode) || stat.st_ino <= 0) null
                else Place(root, root.canonicalFile, stat.st_dev, stat.st_ino).takeIf(Place::current)
            } catch (_: Exception) { null }
        }
    }

    /**
     * Repeat with a fresh descriptor immediately before dispatch and compare the returned pin.
     * The caller still owns the Place review, piece proof, reservations and writer fence.
     */
    fun observe(place: Place, relativePath: String, size: Long, document: FileDescriptor): LocalPinnedReadIdentity? {
        if (size < 0 || LocalPayloadCollisionSurvey.relativePathProblem(relativePath) != null) return null
        return try {
            val target = File(place.root, relativePath)
            val selected = Os.fstat(document)
            val identity = LocalPinnedReadIdentity.from(selected)
            if (selected.st_nlink != 1L || identity.inode <= 0 || identity.size != size ||
                !identity.matches(selected) || !samePath(place, relativePath, target, identity)) return null

            val native = PinnedRegularFile.open(target)
            try {
                if (identity.matchesExclusive(native) && identity.matchesExclusive(document) &&
                    samePath(place, relativePath, target, identity)) identity else null
            } finally { Os.close(native) }
        } catch (_: Exception) { null }
    }

    private fun LocalPinnedReadIdentity.matchesExclusive(fd: FileDescriptor): Boolean {
        val stat = Os.fstat(fd)
        return stat.st_nlink == 1L && matches(stat)
    }

    /** Called inside the native mutation fence. No provider access or payload reads here. */
    fun stillCurrent(place: Place, relativePath: String, identity: LocalPinnedReadIdentity): Boolean = try {
        val file = File(place.root, relativePath)
        place.current() && file.canonicalFile == file && Os.lstat(file.path).let {
            it.st_nlink == 1L && identity.matches(it)
        } && place.current()
    } catch (_: Exception) { false }

    private fun samePath(place: Place, relativePath: String, target: File, identity: LocalPinnedReadIdentity): Boolean {
        if (!place.current() || target.canonicalFile != target ||
            LocalPayloadCollisionSurvey.inspect(place.root, listOf(relativePath)) is
            LocalPayloadCollisionSurvey.Result.Unknown) return false
        val stat = Os.lstat(target.path)
        return stat.st_nlink == 1L && identity.matches(stat) && place.current()
    }
}
