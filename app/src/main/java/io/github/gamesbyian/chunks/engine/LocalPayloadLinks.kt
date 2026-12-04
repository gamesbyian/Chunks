package io.github.gamesbyian.chunks.engine

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Paths

/**
 * F03.20: what one path is on disk, without following a final symbolic link. [mode] carries the POSIX file-type
 * bits (S_IFMT). Sizes are logical bytes.
 */
data class LocalLinkFacts(val device: Long, val inode: Long, val links: Long, val size: Long, val mode: Int) {
    val regular get() = mode and S_IFMT == S_IFREG
    val symlink get() = mode and S_IFMT == S_IFLNK

    internal companion object {
        const val S_IFMT = 0xF000
        const val S_IFREG = 0x8000
        const val S_IFLNK = 0xA000
    }
}

/** lstat for one absolute path: null when nothing is there; an exception when it cannot be told. */
fun interface LocalLinkStat {
    fun lstat(path: String): LocalLinkFacts?
}

/** The JVM's own "unix" attribute view (Linux, macOS). The app passes an android.system.Os adapter instead. */
object NioLinkStat : LocalLinkStat {
    override fun lstat(path: String): LocalLinkFacts? {
        val attrs = try {
            Files.readAttributes(Paths.get(path), "unix:dev,ino,nlink,size,mode", LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) { return null }
        return LocalLinkFacts((attrs["dev"] as Number).toLong(), (attrs["ino"] as Number).toLong(),
            (attrs["nlink"] as Number).toLong(), (attrs["size"] as Number).toLong(), (attrs["mode"] as Number).toInt())
    }
}

/**
 * F03.20: before Local delete-data, which of the job's files share their bytes with other names (hard links,
 * including another transfer's copy). Unlinking one name never deletes bytes another name still holds, so a shared
 * file frees nothing; only files whose every link is in this job are counted as freed. When any file cannot be
 * told, the result is [Review.Unknown] and no freed-space figure is given: unknown is never shown as unshared.
 * Point-in-time and read-only: no delete authority.
 */
object LocalPayloadLinks {
    const val MAX_PATHS = 100_000
    const val MAX_NAMED = 5

    sealed interface Review {
        /**
         * [present] of [files] exist. [linkedElsewhere] files have a hard link outside this job's own file list
         * ([linkedExamples] names up to [MAX_NAMED]); [sharedWith] are other transfers holding one of those links.
         */
        data class Known(val files: Int, val present: Int, val linkedElsewhere: Int, val linkedExamples: List<String>,
                         val sharedWith: List<String>, val freedBytes: Long, val keptBytes: Long) : Review
        data class Unknown(val reason: String) : Review
    }

    /** One other transfer's own absolute file paths, by its display name. */
    data class Other(val name: String, val paths: List<String>)

    fun review(root: String, relatives: List<String>, others: List<Other>, stat: LocalLinkStat): Review {
        if (relatives.isEmpty() || relatives.size > MAX_PATHS || others.sumOf { it.paths.size.toLong() } > MAX_PATHS)
            return Review.Unknown("Too many files to check")
        data class Key(val device: Long, val inode: Long)
        class Seen(val facts: LocalLinkFacts, val names: MutableList<String>)
        val seen = LinkedHashMap<Key, Seen>()
        var present = 0
        for (relative in relatives) {
            val facts = try { stat.lstat(java.io.File(root, relative).path) }
                catch (_: Exception) { return Review.Unknown("A file's links could not be read") } ?: continue
            if (facts.symlink) return Review.Unknown("A file is a symbolic link")
            if (!facts.regular) return Review.Unknown("A file is not a regular file")
            if (facts.links < 1 || facts.size < 0) return Review.Unknown("A file reported impossible link facts")
            present++
            val key = Key(facts.device, facts.inode)
            val old = seen[key]
            if (old == null) seen[key] = Seen(facts, mutableListOf(relative))
            else {
                // One inode named twice in one job: the facts must agree, and never more names than links.
                if (old.facts.size != facts.size || old.facts.links != facts.links || old.names.size.toLong() >= facts.links)
                    return Review.Unknown("Link facts changed while being read")
                old.names += relative
            }
        }
        val sharedWith = LinkedHashSet<String>()
        if (seen.values.any { it.facts.links > it.names.size }) {
            for (other in others) for (path in other.paths) {
                val facts = try { stat.lstat(path) } catch (_: Exception) {
                    return Review.Unknown("Another transfer's files could not be read")
                } ?: continue
                if (facts.regular && seen.containsKey(Key(facts.device, facts.inode))) { sharedWith += other.name; break }
            }
        }
        var freed = 0L; var kept = 0L; var linked = 0
        val examples = ArrayList<String>()
        for (entry in seen.values) {
            try {
                if (entry.facts.links > entry.names.size) {
                    kept = Math.addExact(kept, entry.facts.size); linked += entry.names.size
                    entry.names.forEach { if (examples.size < MAX_NAMED) examples += it }
                } else freed = Math.addExact(freed, entry.facts.size)
            } catch (_: ArithmeticException) { return Review.Unknown("File sizes cannot be added up") }
        }
        return Review.Known(relatives.size, present, linked, examples, sharedWith.toList(), freed, kept)
    }

    /** Plain words for the delete review. */
    fun describe(review: Review, bytes: (Long) -> String): String = when (review) {
        is Review.Unknown -> "Shared links could not be checked (${review.reason.lowercase()}), so the space this " +
            "frees is unknown. Files with other links keep their bytes under those other names."
        is Review.Known -> when {
            review.present == 0 -> "None of this transfer's files are in its folder now."
            review.linkedElsewhere == 0 -> "None of the ${review.present} files here has another link. " +
                "Deleting frees about ${bytes(review.freedBytes)}."
            else -> buildString {
                append("${review.linkedElsewhere} of ${review.present} files also have another name on this storage")
                if (review.sharedWith.isNotEmpty()) append(", including in " + review.sharedWith.joinToString { "\"$it\"" })
                append(": ").append(review.linkedExamples.joinToString())
                if (review.linkedElsewhere > review.linkedExamples.size) append(" and ${review.linkedElsewhere - review.linkedExamples.size} more")
                append(". Deleting removes only this transfer's names; the other names keep those bytes (")
                append(bytes(review.keptBytes)).append("), so this frees about ").append(bytes(review.freedBytes)).append('.')
            }
        }
    }
}
