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

    private fun extension(base: String): String {
        val ext = base.substringAfterLast('.', "")
        // Preserve case mappings influenced by surrounding Unicode characters.
        return if (ext.any { it.code > 127 }) base.lowercase().substringAfterLast('.', "") else ext.lowercase()
    }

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

    fun suggest(filename: String): Suggestion = withHints(filename, ::describe)

    /** Count franchise hints for every row and explain only examples the catalog can show. */
    internal inline fun catalogHint(filename: String, example: (Suggestion) -> Unit): String? =
        withHints(filename) { category, collection, ext ->
            if (category != "Unsorted") example(describe(category, collection, ext))
            collection
        }

    private inline fun <T> withHints(filename: String, use: (String, String?, String) -> T): T {
        val base = basename(filename)
        val readable = readableName(base)
        val ext = extension(base)
        val category = if (episode.containsMatchIn(readable)) "TV" else extensionCategory(ext) ?: "Unsorted"
        return use(category, franchise(readable), ext)
    }

    private fun describe(category: String, collection: String?, extension: String): Suggestion {
        val reasons = buildList {
            if (category == "TV") add("Recognized season/episode pattern")
            if (extension.isNotEmpty()) add("File extension: $extension")
            if (collection != null) add("Recognized collection name")
        }
        return Suggestion(category, collection, when (category) {
            "TV" -> 92
            "Unsorted" -> 0
            else -> 70
        }, reasons)
    }
}
