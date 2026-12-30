package io.github.gamesbyian.chunks.organize

/**
 * Local-only, non-mutating classifier. Filename hints are weak evidence;
 * category confidence is intentionally NOT authorization to move files.
 */
data class Suggestion(
    val category: String,
    val collection: String?,
    val confidence: Int,
    val reasons: List<String>
)

object Classifier {
    private val episode = Regex("""(?i)\bS(\d{1,2})E(\d{1,3})\b""")
    private val normalizedSeparators = Regex("[._-]+")
    private val starTrek = Regex("""(?i)\bstar\s+trek\b""")
    private val spiderMan = Regex("""(?i)\bspider\s*man\b""")
    private val comics = setOf("cbz", "cbr", "cb7")
    private val books = setOf("epub", "mobi", "azw3", "pdf")
    private val music = setOf("flac", "mp3", "ogg", "m4a", "opus")
    private val video = setOf("mkv", "mp4", "avi", "mov", "webm")

    private fun basename(path: String) = path.substringAfterLast('/').substringAfterLast('\\')

    private fun readableName(base: String) = base.replace(normalizedSeparators, " ")

    private fun extension(base: String) = base.lowercase().substringAfterLast('.', "")

    private fun extensionCategory(ext: String): String? = when (ext) {
        in comics -> "Comics"
        in books -> "Books"
        in music -> "Music"
        in video -> "Video"
        else -> null
    }

    private fun franchise(readable: String): String? = when {
        starTrek.containsMatchIn(readable) -> "Star Trek"
        spiderMan.containsMatchIn(readable) -> "Spider-Man"
        else -> null
    }

    internal fun collectionHint(filename: String): String? = franchise(readableName(basename(filename)))

    internal fun needsSorting(filename: String): Boolean {
        val base = basename(filename)
        return extensionCategory(extension(base)) == null && !episode.containsMatchIn(readableName(base))
    }

    fun suggest(filename: String): Suggestion {
        val base = basename(filename)
        val readable = readableName(base)
        val collection = franchise(readable)
        val ext = extension(base)
        val hasEpisode = episode.containsMatchIn(readable)
        val category = if (hasEpisode) "TV" else extensionCategory(ext) ?: "Unsorted"
        val reasons = buildList {
            if (hasEpisode) add("Recognized season/episode pattern")
            if (ext.isNotEmpty()) add("File extension: $ext")
            if (collection != null) add("Recognized collection name")
        }
        return Suggestion(category, collection, when {
            hasEpisode -> 92
            category == "Unsorted" -> 0
            else -> 70
        }, reasons)
    }
}
