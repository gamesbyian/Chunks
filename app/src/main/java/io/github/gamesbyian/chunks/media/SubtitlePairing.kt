package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.fileLabelExtension
import java.util.TreeMap

/** Resolve each sidecar once against the videos in its own directory. */
internal class SubtitlePairing<T>(roster: List<T>, path: (T) -> String) {
    private data class Member<T>(val file: T, val name: String, val video: Boolean)

    private val folders by lazy(LazyThreadSafetyMode.NONE) {
        buildMap<String, MutableList<Member<T>>> {
            for (file in roster) {
                val name = path(file)
                val suffix = extension(name)
                val video = suffix in PlexNameAnalyzer.videoExtensions
                if (video || suffix in PlexNameAnalyzer.subtitleExtensions)
                    getOrPut(folder(name)) { mutableListOf() }.add(Member(file, name, video))
            }
        }
    }
    private val pairs = mutableMapOf<String, Map<String, List<Pair<T, String>>>>()

    fun forVideo(video: String): List<Pair<T, String>> {
        if (extension(video) !in PlexNameAnalyzer.videoExtensions) return emptyList()
        val directory = folder(video)
        val siblings = pairs.getOrPut(directory) {
            val files = folders[directory].orEmpty()
            val videos = VideoStems()
            for (file in files) if (file.video) videos.add(file.name)
            buildMap<String, MutableList<Pair<T, String>>> {
                for (file in files) {
                    if (file.video) continue
                    val (stem, tag) = videos.match(file.name) ?: continue
                    getOrPut(stem) { mutableListOf() }.add(file.file to tag)
                }
            }
        }
        return siblings[video.substringBeforeLast('.')].orEmpty()
    }

    /** Exact names and case-insensitive ambiguity share the same index for one reviewed folder. */
    class VideoStems {
        private class Stem(val spelling: String, var ambiguous: Boolean = false)
        private val exact = HashSet<String>()
        private val stems = TreeMap<String, Stem>(String.CASE_INSENSITIVE_ORDER)

        fun add(path: String) {
            exact.add(path)
            val spelling = path.substringBeforeLast('.')
            stems.putIfAbsent(spelling, Stem(spelling))?.ambiguous = true
        }

        fun match(path: String): Pair<String, String>? {
            val stem = path.substringBeforeLast('.')
            if (path in exact) return stem to ""
            var matchedBase: String? = null
            var matchedTag = ""
            var endOfBase = stem.length
            // A sidecar can end at the video stem or append one language and one optional qualifier.
            for (suffixParts in 0..2) {
                val tag = stem.substring(endOfBase)
                if (tag.isEmpty() || language.matches(tag.lowercase())) {
                    val candidate = stems[stem.substring(0, endOfBase)]
                    if (candidate != null) {
                        if (candidate.ambiguous || matchedBase != null) return null
                        matchedBase = candidate.spelling
                        matchedTag = tag
                    }
                }
                endOfBase = stem.lastIndexOf('.', endOfBase - 1)
                if (endOfBase < 0) break
            }
            val base = matchedBase ?: return null
            if (!stem.startsWith(base) || matchedTag.isNotEmpty() && !language.matches(matchedTag)) return null
            return base to matchedTag
        }
    }

    companion object {
        private val language = Regex("[.][a-z]{2,3}([.](forced|sdh))?")
        private fun extension(path: String) = path.fileLabelExtension().lowercase()
        private fun folder(path: String) = path.substring(0, path.lastIndexOf('/') + 1)
    }
}
