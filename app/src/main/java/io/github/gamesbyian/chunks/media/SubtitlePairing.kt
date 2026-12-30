package io.github.gamesbyian.chunks.media

/** Resolve each sidecar once against the videos in its own directory. */
internal class SubtitlePairing<T>(roster: List<T>, private val path: (T) -> String) {
    private val folders by lazy {
        roster.filter { file ->
            val extension = extension(path(file))
            extension in PlexNameAnalyzer.videoExtensions || extension in PlexNameAnalyzer.subtitleExtensions
        }.groupBy { folder(path(it)) }
    }
    private val pairs = mutableMapOf<String, Map<String, List<Pair<T, String>>>>()

    fun forVideo(video: String): List<Pair<T, String>> {
        if (extension(video) !in PlexNameAnalyzer.videoExtensions) return emptyList()
        val siblings = pairs.getOrPut(folder(video)) {
            val files = folders[folder(video)].orEmpty()
            val videos = files.map(path).filter { extension(it) in PlexNameAnalyzer.videoExtensions }
            buildMap<String, MutableList<Pair<T, String>>> {
                for (file in files) {
                    val name = path(file)
                    if (extension(name) !in PlexNameAnalyzer.subtitleExtensions) continue
                    val (stem, tag) = match(name, videos) ?: continue
                    getOrPut(stem) { mutableListOf() }.add(file to tag)
                }
            }
        }
        return siblings[video.substringBeforeLast('.')].orEmpty()
    }

    companion object {
        private val language = Regex("[.][a-z]{2,3}([.](forced|sdh))?")
        private fun extension(path: String) = path.substringAfterLast('.', "").lowercase()
        private fun folder(path: String) = path.substring(0, path.lastIndexOf('/') + 1)

        /** The exact original stem and language suffix, if no second video could own the sidecar. */
        fun match(path: String, videos: List<String>): Pair<String, String>? {
            val stem = path.substringBeforeLast('.')
            if (path in videos) return stem to ""
            var match: Pair<String, String>? = null
            for (video in videos) {
                val base = video.substringBeforeLast('.')
                if (!stem.startsWith(base, ignoreCase = true)) continue
                val tag = stem.substring(base.length)
                if (tag.isNotEmpty() && !language.matches(tag.lowercase())) continue
                if (match != null) return null
                match = base to tag
            }
            return match?.takeIf { (base, tag) ->
                stem.startsWith(base) && (tag.isEmpty() || language.matches(tag))
            }
        }
    }
}
