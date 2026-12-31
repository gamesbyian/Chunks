package io.github.gamesbyian.chunks.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.text.Normalizer
import java.util.Locale

/**
 * Non-mutating, point-in-time survey of candidate libtorrent payload paths.
 * A clear result is NOT a write authorization: it cannot defeat races after
 * inspection and does not prove that the selected root is owned by Chunks.
 *
 * Existing regular files at a declared torrent path are reported as
 * ExistingPaths for UI visibility, not automatically refused: selecting the
 * root authorizes libtorrent's ordinary hash-check, reuse and replacement.
 * Existing non-regular targets must be refused. Paths that cannot be inspected
 * or whose *payload* parents traverse symbolic links are UNKNOWN. System
 * directory aliases in the selected root's ancestors are resolved to their
 * real path before inspecting children (including Android /data/user aliases).
 */
internal object LocalPayloadCollisionSurvey {
    internal sealed interface Result {
        data class ClearAtObservation(val checked: Int) : Result
        data class ExistingPaths(val paths: List<String>, val total: Int) : Result
        data class Unknown(val problem: String) : Result
    }

    // Validate the native metadata count BEFORE allocating a Java/Kotlin path
    // list. The survey's maxPaths check would otherwise occur too late.
    const val MAX_NATIVE_PATHS = 100_000

    fun supportsNativeFileCount(count: Int): Boolean = count in 1..MAX_NATIVE_PATHS

    /** Conservative namespace equivalence, shared by survey, writer claims and Remove. */
    internal fun aliasKey(path: String): String = Normalizer.normalize(path, Normalizer.Form.NFKC)
        .uppercase(Locale.ROOT).lowercase(Locale.ROOT)

    internal fun relativePathProblem(path: String): String? {
        if (path.length > 4096) return "Torrent payload path is too long"
        if (path.isBlank() || path.startsWith('/') || path.contains('\\') ||
            path.any { it.code < 32 || it.code == 127 }) return "Torrent contains an ambiguous payload path"
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." })
            return "Torrent payload path is not a relative child"
        return null
    }

    /** A file roster cannot also use a file as the directory of another member. */
    internal fun hasFileAncestor(path: String, files: Set<String>): Boolean {
        var separator = path.indexOf('/')
        while (separator > 0) {
            if (path.substring(0, separator) in files) return true
            separator = path.indexOf('/', separator + 1)
        }
        return false
    }

    /** Compare the namespace of already surveyed paths across native jobs.
     *  Resolve OS-managed root aliases and conservatively fold case/Unicode.
     *  Null is unknown, never evidence of disjoint ownership.
     */
    sealed interface Ownership {
        data class Known(val keys: Set<String>) : Ownership
        data class Unknown(val problem: String) : Ownership
    }

    fun ownershipKeys(root: File, relativePaths: List<String>): Set<String>? =
        (ownership(root, relativePaths) as? Ownership.Known)?.keys

    fun ownership(root: File, relativePaths: List<String>, requireSingleLinks: Boolean = false): Ownership {
        if (!root.isAbsolute || relativePaths.isEmpty()) return Ownership.Unknown("Unsafe payload path")
        val survey = inspect(root, relativePaths, requireSingleLinks = requireSingleLinks)
        if (survey is Result.Unknown) return Ownership.Unknown(survey.problem)
        return try {
            val lexical = root.toPath().toAbsolutePath()
            if (Files.isSymbolicLink(lexical) ||
                !Files.isDirectory(lexical, LinkOption.NOFOLLOW_LINKS))
                return Ownership.Unknown("Download root is unavailable or indirect")
            val real = lexical.toRealPath()
            Ownership.Known(relativePaths.mapTo(HashSet()) { relative -> aliasKey(real.resolve(relative).toString()) })
        } catch (_: Exception) { Ownership.Unknown("Payload ownership could not be observed") }
    }

    fun inspect(root: File, relativePaths: List<String>, maxPaths: Int = MAX_NATIVE_PATHS,
        requireSingleLinks: Boolean = false): Result {
        if (maxPaths <= 0 || relativePaths.size > maxPaths)
            return Result.Unknown("Payload path count is unsupported")
        val base = try {
            val supplied = root.toPath().toAbsolutePath()
            // Normalizing a lexical link/../child can select a different
            // directory from the one reached when the OS follows that link.
            if (supplied.any { it.toString() == ".." })
                return Result.Unknown("Download root contains parent traversal")
            val lexical = supplied.normalize()
            // The chosen directory itself must not be a symlink. Its ancestor
            // aliases can be OS-managed (/data/user/0 on Android), however:
            // inspecting lexical descendants would miss the real destination.
            if (!Files.isDirectory(lexical, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(lexical))
                return Result.Unknown("Download root is unavailable or indirect")
            lexical.toRealPath().also { actual ->
                if (!Files.isDirectory(actual, LinkOption.NOFOLLOW_LINKS))
                    return Result.Unknown("Resolved download root is unavailable")
            }
        } catch (_: Exception) { return Result.Unknown("Download root cannot be inspected") }
        // Case-sensitive local device storage may distinguish these lexical names,
        // while FAT/exFAT and providers may map them to a single file. Reject
        // a conservative case-folded and Unicode-normalized namespace, not
        // only byte-identical names. Actual provider rules can vary.
        val declaredFiles = HashSet<String>()
        for (relative in relativePaths) {
            relativePathProblem(relative)?.let { return Result.Unknown(it) }
            if (!declaredFiles.add(aliasKey(relative)))
                return Result.Unknown("Torrent declares potentially aliased payload paths")
        }
        for (relative in relativePaths) {
            var slash = relative.indexOf('/')
            while (slash >= 0) {
                if (declaredFiles.contains(aliasKey(relative.substring(0, slash))))
                    return Result.Unknown("Torrent declares a file as another file's parent")
                slash = relative.indexOf('/', slash + 1)
            }
        }
        val collisions = ArrayList<String>()
        var total = 0
        for (relative in relativePaths) {
            val segments = relative.split('/')
            try {
                var path: Path = base
                for ((index, segment) in segments.withIndex()) {
                    path = path.resolve(segment)
                    if (!path.startsWith(base))
                        return Result.Unknown("Torrent payload path escapes download root")
                    val attributes = try {
                        path.readPayloadAttributes()
                    } catch (_: IOException) {
                        return Result.Unknown("Payload path existence cannot be determined")
                    } ?: continue
                    if (attributes.isSymbolicLink)
                        return Result.Unknown("Torrent payload path crosses a symbolic link")
                    if (index < segments.lastIndex) {
                        if (!attributes.isDirectory)
                            return Result.Unknown("Torrent payload parent is not a directory")
                    } else {
                        if (!attributes.isRegularFile)
                            return Result.Unknown("Torrent payload target is not a regular file")
                        if (requireSingleLinks) {
                            val links = PayloadLinkCount.of(path)
                            if (links == null || links < 1)
                                return Result.Unknown("A payload file's hardlink count could not be read")
                            if (links > 1)
                                return Result.Unknown("A payload file has multiple hardlinks")
                        }
                        total++
                        if (collisions.size < 20) collisions += relative
                    }
                }
            } catch (_: Exception) {
                return Result.Unknown("Torrent payload path cannot be inspected")
            }
        }
        return if (total == 0) Result.ClearAtObservation(relativePaths.size)
        else Result.ExistingPaths(collisions, total)
    }
}

/** Only a missing path counts as absent. Other failures leave the observation unknown. */
internal fun Path.readPayloadAttributes(): BasicFileAttributes? = try {
    Files.readAttributes(this, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}
