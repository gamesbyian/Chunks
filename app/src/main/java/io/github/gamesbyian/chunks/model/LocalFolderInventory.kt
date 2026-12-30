package io.github.gamesbyian.chunks.model

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Bounded read-only survey of Chunks' own on-local download folder.
 *
 * Counts logical file sizes, including payload left behind after session-only
 * removal. This is NOT allocated filesystem blocks, unique inode usage, a
 * server quota, or a reliable measure of bytes currently owned by libtorrent.
 * Symlinks are NEVER followed; failures and size/entry limits make the
 * observation explicitly incomplete rather than implying a complete total.
 */
data class LocalFolderInventory(
    val logicalBytes: Long?,
    val regularFiles: Int,
    val complete: Boolean
)

object LocalFolderInventoryProbe {
    const val MAX_ENTRIES = 50_000

    fun measure(folder: File?, maxEntries: Int = MAX_ENTRIES, checkCurrent: () -> Unit = {}): LocalFolderInventory {
        val walk = BoundedStorageWalk(maxEntries, checkCurrent)
        val root = folder?.toPath()
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            return LocalFolderInventory(null, 0, false)

        var bytes: Long? = 0L
        var files = 0
        val complete = try {
            walk.measure(root) { _, attrs ->
                files++
                bytes = bytes?.let {
                    try { Math.addExact(it, attrs.size()) }
                    catch (_: ArithmeticException) { null }
                }
                bytes != null
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        return LocalFolderInventory(bytes, files, complete)
    }
}

/** One budget across a survey's roots, without following symbolic links. */
internal class BoundedStorageWalk(private val maxEntries: Int, private val checkCurrent: () -> Unit) {
    private var visited = 0
    val remaining: Boolean get() = visited < maxEntries

    init { require(maxEntries > 0) }

    fun measure(root: Path, directoryCurrent: (Path) -> Boolean = { true },
                regularFile: (Path, BasicFileAttributes) -> Boolean): Boolean {
        checkCurrent()
        if (!remaining) return false
        var complete = true
        fun admit(): Boolean {
            checkCurrent()
            if (++visited <= maxEntries) return true
            complete = false
            return false
        }
        Files.walkFileTree(root, emptySet<FileVisitOption>(), MAX_DEPTH, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!admit()) return FileVisitResult.TERMINATE
                if (directoryCurrent(dir)) return FileVisitResult.CONTINUE
                complete = false
                return FileVisitResult.SKIP_SUBTREE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!admit()) return FileVisitResult.TERMINATE
                if (!attrs.isRegularFile || !regularFile(file, attrs)) complete = false
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                complete = false
                return if (admit()) FileVisitResult.CONTINUE else FileVisitResult.TERMINATE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) complete = false
                return FileVisitResult.CONTINUE
            }
        })
        checkCurrent()
        return complete
    }

    private companion object { const val MAX_DEPTH = 32 }
}
