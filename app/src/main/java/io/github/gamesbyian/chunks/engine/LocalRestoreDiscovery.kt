package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Read-only restore eligibility check. An ambiguous or unreadable path reaches strict engine preflight. */
internal object LocalRestoreDiscovery {
    fun shouldAttemptRestore(
        directory: File,
        openDirectory: (Path) -> DirectoryStream<Path> = Files::newDirectoryStream
    ): Boolean = try {
        val path = directory.toPath()
        val parent = path.parent ?: return true
        val entries = try {
            openDirectory(path)
        } catch (_: NoSuchFileException) {
            // Distinguish a missing child from a missing parent or a broken link.
            return !Files.isDirectory(parent) || !Files.notExists(path, NOFOLLOW_LINKS)
        }
        entries.use { listing ->
            listing.any {
                val name = it.fileName.toString()
                name.endsWith(".resume") || name.contains(".resume-event.") || name == LocalResumeDatabase.DIRECTORY
            }
        }
    } catch (_: Exception) { true }
}
