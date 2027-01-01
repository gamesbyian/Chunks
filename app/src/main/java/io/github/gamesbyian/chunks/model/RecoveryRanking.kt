package io.github.gamesbyian.chunks.model

import java.text.Normalizer
import java.util.ArrayDeque
import java.util.Locale
import java.util.PriorityQueue

/**
 * The one order in which a moved-file search looks, for this device and for remote folders
 * (TRANSFER-FILE-RECOVERY). Everything here is a guess from names, dates and folders already known.
 * It decides only what is looked at first: it never adds or removes a place to look, and a score is
 * never evidence that a file belongs to a transfer. The piece check alone says that.
 */
internal data class RecoveryHints(
    /** The torrent's name, its name in Chunks and any identified titles. Wrong ones only cost order. */
    val names: List<String> = emptyList(),
    /** Files as the torrent lists them, below the save folder. */
    val files: List<Pair<String, Long>> = emptyList(),
    /** Where the transfer last expected its files, in the same path form as the searched folders. */
    val original: String? = null,
    val category: RecoveryCategory? = null,
    val year: Int? = null,
    val season: Int? = null,
    /** When the transfer was added and finished, in epoch milliseconds. */
    val dates: List<Long> = emptyList(),
    /** Folders in this same root where earlier confirmed recoveries found their files. */
    val earlier: List<String> = emptyList(),
    /** Folders in this same root that such a recovery found moved as a whole: where they were, and where they are. */
    val moved: List<Pair<String, String>> = emptyList()
)

internal enum class RecoveryCategory(vararg names: String) {
    TV("tv", "tvshows", "tvseries", "shows", "series", "television", "episodes", "anime"),
    MOVIES("movies", "movie", "films", "film", "cinema"),
    MUSIC("music", "albums", "audio", "flac", "mp3", "songs"),
    AUDIOBOOKS("audiobooks", "audiobook"),
    BOOKS("books", "ebooks", "ebook", "book", "library", "magazines"),
    COMICS("comics", "comic", "manga"),
    SOFTWARE("software", "apps", "applications", "programs", "iso", "isos"),
    GAMES("games", "game", "roms");

    val folders: Set<String> = names.toSet()
}

internal class RecoveryRanking(private val hints: RecoveryHints) {
    private class Title(val words: Set<String>, val weight: Int)

    private val extensions = hints.files.mapTo(HashSet()) { extension(it.first) }.filter { it.isNotEmpty() }.toSet()
    private val leaves = hints.files.take(MAX_NAMED_FILES).map { leaf(it.first) }
    private val parsed = hints.names.filter { it.isNotBlank() }.take(MAX_NAMES).map { RecoveryName.of(it) }
    private val parsedLeaves = leaves.map { RecoveryName.of(it) }
    private val year = hints.year ?: parsed.firstNotNullOfOrNull { it.year }
    private val season = hints.season ?: parsed.firstNotNullOfOrNull { it.season }
        ?: parsedLeaves.mapNotNull { it.season }.distinct().singleOrNull()
    private val titles = buildList {
        parsed.forEach { add(Title(it.title, 100)) }
        // A folder of numbered tracks says little; the names inside a transfer count for less.
        parsedLeaves.take(3).forEach { add(Title(it.title, 60)) }
    }.filter { it.words.isNotEmpty() }.distinctBy { it.words }
    private val tags = parsed.flatMapTo(HashSet()) { it.tags }
    private val exact = hints.names.mapTo(HashSet()) { RecoveryName.plain(it) }.apply { remove("") }
    private val categories: Set<RecoveryCategory> = hints.category?.let { setOf(it) } ?: inferred()
    private val original = hints.original?.trimEnd('/')
    private val onTheWay = ancestors(listOfNotNull(original))
    private val earlier = hints.earlier.mapTo(HashSet()) { it.trimEnd('/') }
    private val earlierWay = ancestors(earlier)
    /** Where this transfer would be if it moved along with a folder above it. Nothing says that it did. */
    private val along = original?.let { old ->
        hints.moved.mapNotNull { (from, to) -> if (old == from || old.startsWith("$from/")) to + old.removePrefix(from) else null }
    }.orEmpty().filterTo(HashSet()) { it != original }
    private val alongWay = ancestors(along)
    private val lengths = counted(hints.files.map { it.second })
    /** The transfer's own folders, each by how many files of each length it holds. */
    private val parts = hints.files.groupBy({ parent(it.first) }, { it.second }).mapValues { counted(it.value) }

    private fun inferred(): Set<RecoveryCategory> = buildSet {
        for (extension in extensions) when (extension) {
            in VIDEO -> if (season != null) add(RecoveryCategory.TV) else { add(RecoveryCategory.MOVIES); add(RecoveryCategory.TV) }
            in AUDIO -> { add(RecoveryCategory.MUSIC); add(RecoveryCategory.AUDIOBOOKS) }
            "m4b" -> add(RecoveryCategory.AUDIOBOOKS)
            "cbz", "cbr", "cb7" -> add(RecoveryCategory.COMICS)
            "epub", "mobi", "azw3", "pdf" -> add(RecoveryCategory.BOOKS)
            "iso", "exe", "dmg", "apk", "deb" -> { add(RecoveryCategory.SOFTWARE); add(RecoveryCategory.GAMES) }
        }
    }

    /**
     * How promising one observed folder is. [inherited] is its parent's own score, half of which carries down,
     * so the season inside a matching series comes before an unrelated season elsewhere.
     * [modified] and [born] are used only when the listing already reported them.
     */
    fun folder(path: String, inherited: Int = 0, modified: Long? = null, born: Long? = null): Int {
        val name = leaf(path)
        val seen = RecoveryName.of(name)
        var score = inherited / 2
        score += title(seen)
        if (RecoveryName.plain(name) in exact) score += 40
        if (seen.season != null && season != null) score += if (seen.season == season) 40 else -20
        if (seen.year != null && year != null) score += if (seen.year == year) 15 else -10
        if (categories.any { RecoveryName.joined(name) in it.folders }) score += 30
        score += 2 * seen.tags.count { it in tags }.coerceAtMost(5)
        if (path in onTheWay) score += 60
        if (path in earlier) score += 70 else if (path in earlierWay) score += 60
        if (path in alongWay) score += 90
        // Renaming a folder keeps its dates on most systems. Copying, unpacking and clock changes do not.
        if (near(modified) || near(born)) score += 8
        return score
    }

    /**
     * How much one listed folder looks like part of this transfer by its files' exact lengths alone, each counted as
     * often as it is there. One equal length is chance. It lets the folders in and beside this one be looked at sooner.
     */
    fun cluster(found: List<Long>): Int {
        val here = counted(found)
        return (parts.values + lengths).maxOfOrNull { part ->
            val shared = overlap(here, part)
            if (shared < 2) 0 else 80 * shared / part.values.sum()
        } ?: 0
    }

    private fun title(seen: RecoveryName): Int = titles.maxOfOrNull { title ->
        val shared = seen.title.count { it in title.words }
        if (shared == 0) 0 else title.weight * 2 * shared / (title.words.size + seen.title.size)
    } ?: 0

    private fun near(time: Long?): Boolean = time != null && time > 0 && hints.dates.any { it > 0 && kotlin.math.abs(it - time) <= NEAR_MILLIS }

    /** One file whose length already matches an expected file. */
    data class File(val path: String, val name: String, val length: Long, val modified: Long?)

    /**
     * The order in which to try same-length files for each expected file. Names come first, then whether a file
     * stands with the transfer's other lengths in one folder or was written in the same while. None of it excludes.
     */
    inner class Files(private val found: List<File>) {
        private val total = hints.files.size
        private val together = found.groupBy({ parent(it.path) }, { it.length }).mapValues { counted(it.value) }
        private val whole = together.mapValues { overlap(it.value, lengths) }
        private val part = HashMap<Pair<String, String>, Int>()
        private val proven = HashSet<String>()
        private val meanwhile = written()
        private val folders = HashMap<String, Int>()
        private val names = HashMap<String, RecoveryName>()
        private fun named(name: String) = names.getOrPut(name) { RecoveryName.of(name) }

        /** How many different expected lengths were written within a short while of each file. */
        private fun written(): Map<String, Int> {
            val dated = found.filter { (it.modified ?: 0) > 0 }.sortedBy { it.modified }
            val inside = HashMap<Long, Int>()
            val result = HashMap<String, Int>()
            var from = 0
            var to = 0
            for (file in dated) {
                val at = requireNotNull(file.modified)
                while (to < dated.size && dated[to].modified!! <= at + TOGETHER_MILLIS) inside.merge(dated[to++].length, 1, Int::plus)
                while (dated[from].modified!! < at - TOGETHER_MILLIS) {
                    val length = dated[from++].length
                    if (inside.merge(length, -1, Int::plus) == 0) inside.remove(length)
                }
                result[file.path] = inside.size
            }
            return result
        }

        private fun place(folder: String): Int = folders.getOrPut(folder) {
            // The score of the whole way down, as the folder search would have given it.
            val above = parent(folder)
            folder(folder, if (above.isEmpty() || above == folder) 0 else place(above))
        }

        private val provenAbove = HashSet<String>()

        /** [path] holds bytes of the transfer. Files beside it are tried first, and are as unproven as before. */
        fun prove(path: String) {
            proven += parent(path)
            parent(parent(path)).let { if (it.isNotEmpty()) provenAbove += it }
        }

        fun score(expected: String, file: File): Int {
            val wanted = named(leaf(expected))
            val seen = named(file.name)
            var score = place(parent(file.path)).coerceIn(-50, 200) / 2
            val extension = extension(file.name)
            score += if (extension == extension(expected)) 20 else -10
            val shared = seen.title.count { it in wanted.title }
            if (shared > 0) score += 80 * shared / (seen.title.size + wanted.title.size)
            if (wanted.episode != null && seen.episode != null)
                score += if (wanted.episode == seen.episode && (wanted.season == null || seen.season == null || wanted.season == seen.season)) 50 else -40
            if (wanted.number != null && seen.number != null) score += if (wanted.number == seen.number) 15 else -5
            val beside = parent(file.path)
            if (total > 1) score += 60 * ((whole[beside] ?: 1) - 1) / (total - 1)
            // Files that were in one folder of the transfer are likely still in one folder.
            val own = parts[parent(expected)].orEmpty()
            if (parts.size > 1 && own.values.sum() > 1) score += 15 * (part.getOrPut(beside to parent(expected)) {
                overlap(together[beside].orEmpty(), own) } - 1).coerceAtLeast(0) / (own.values.sum() - 1)
            if (beside in proven) score += 80 else if (parent(beside) in provenAbove) score += 30
            if (lengths.size > 1) {
                score += 25 * ((meanwhile[file.path] ?: 1) - 1) / (lengths.size - 1)
            }
            if (near(file.modified)) score += 8
            return score
        }
    }

    companion object {
        private const val MAX_NAMES = 16
        private const val MAX_NAMED_FILES = 64
        /** Dates are compared across clocks, time zones and coarse filesystems. */
        const val NEAR_MILLIS = 36L * 60 * 60 * 1000
        const val TOGETHER_MILLIS = 15L * 60 * 1000
        private val VIDEO = setOf("mkv", "mp4", "avi", "m4v", "mov", "ts", "m2ts", "webm", "wmv", "mpg")
        private val AUDIO = setOf("flac", "mp3", "m4a", "ogg", "opus", "wav", "ape", "aac")

        fun leaf(path: String) = path.trimEnd('/').substringAfterLast('/')
        fun parent(path: String) = path.trimEnd('/').substringBeforeLast('/', "")
        fun extension(name: String) = leaf(name).substringAfterLast('.', "").lowercase(Locale.ROOT)
            .takeIf { it.length in 1..5 && it.any(Char::isLetter) }.orEmpty()

        private fun counted(lengths: List<Long>): Map<Long, Int> = lengths.groupingBy { it }.eachCount()
        private fun overlap(found: Map<Long, Int>, wanted: Map<Long, Int>): Int =
            wanted.entries.sumOf { (length, times) -> minOf(times, found[length] ?: 0) }

        private fun ancestors(paths: Collection<String>): Set<String> = buildSet {
            for (path in paths) {
                var at = path
                while (at.isNotEmpty() && add(at)) at = parent(at)
            }
        }
    }
}

/** What one folder or file name says once its punctuation, case and release tags are set aside. For ordering only. */
internal class RecoveryName private constructor(
    /** The words that could tell one title from another; common words only when there is nothing else. */
    val title: Set<String>, val year: Int?, val season: Int?, val episode: Int?, val number: Int?, val tags: Set<String>
) {
    companion object {
        private val season = Regex("^s(\\d{1,2})$")
        private val seasonEpisode = Regex("^s(\\d{1,2})e(\\d{1,3})(?:e\\d{1,3})*$")
        private val crossed = Regex("^(\\d{1,2})x(\\d{2,3})$")
        private val episodeOnly = Regex("^(?:e|ep)(\\d{1,3})$")
        private val seasonWords = setOf("season", "series", "staffel", "saison", "temporada", "stagione", "seizoen")
        private val articles = setOf("the", "a", "an", "and", "of")
        private val common = articles + seasonWords + setOf("complete", "collection", "disc", "disk", "cd", "dvd", "part", "vol", "volume",
            "episode", "episodes", "pack", "new", "files", "downloads", "download", "media", "video", "videos", "track", "extras", "sample",
            "tv", "show", "shows", "movie", "movies", "film", "films", "music", "album", "albums", "books", "comics", "audiobooks")
        private val release = setOf("2160p", "1080p", "1080i", "720p", "576p", "480p", "4k", "uhd", "hdr", "hdr10", "dv", "hevc", "avc", "x264",
            "x265", "h264", "h265", "xvid", "divx", "bluray", "bdrip", "brrip", "dvdrip", "webrip", "webdl", "web", "hdtv", "remux", "proper",
            "repack", "internal", "multi", "aac", "ac3", "eac3", "ddp5", "dd5", "dts", "truehd", "atmos", "flac", "mp3", "320", "v0", "10bit",
            "amzn", "nf", "hulu", "dsnp", "unrated", "extended", "remastered", "subbed", "dubbed")
        private val marks = Regex("\\p{M}+")
        private val apostrophes = Regex("['’‘`´]")
        private val breaks = Regex("[^\\p{L}\\p{N}]+")

        private fun words(text: String): List<String> {
            // Very long names cost nothing extra; the first part carries the title.
            val even = Normalizer.normalize(text.take(300), Normalizer.Form.NFKD).replace(marks, "").lowercase(Locale.ROOT)
            return even.replace(apostrophes, "").replace("&", " and ").split(breaks).filter { it.isNotEmpty() }
        }

        fun joined(name: String) = words(name).joinToString("")
        fun plain(name: String) = words(name).joinToString(" ")

        fun of(raw: String): RecoveryName {
            val extension = RecoveryRanking.extension(raw)
            val words = words(if (extension.isEmpty() || extension in release) raw else raw.dropLast(extension.length + 1))
            var year: Int? = null
            var seasonNumber: Int? = null
            var episode: Int? = null
            var end = words.size
            val tags = HashSet<String>()
            var at = 0
            while (at < words.size) {
                val word = words[at]
                val spoken = if (word in seasonWords) words.getOrNull(at + 1)?.toIntOrNull()?.takeIf { it in 0..99 } else null
                val both = seasonEpisode.matchEntire(word) ?: crossed.matchEntire(word)
                val marker = when {
                    both != null -> { seasonNumber = both.groupValues[1].toInt(); episode = both.groupValues[2].toInt(); true }
                    season.matches(word) -> { seasonNumber = word.drop(1).toInt(); true }
                    spoken != null -> { if (seasonNumber == null) seasonNumber = spoken; true }
                    episodeOnly.matches(word) -> { episode = episodeOnly.matchEntire(word)!!.groupValues[1].toInt(); true }
                    // A title may itself be a year, so the first word never counts as its date.
                    at > 0 && word.length == 4 && word.toIntOrNull() in 1900..2099 -> { year = word.toInt(); true }
                    at > 0 && word in release -> { tags += word; true }
                    else -> false
                }
                if (marker && at < end) end = at
                at += if (spoken != null) 2 else 1
            }
            if (words.size == 1 && year == null) words[0].takeIf { it.length == 4 }?.toIntOrNull()?.takeIf { it in 1900..2099 }?.let { year = it }
            val head = words.subList(0, end)
            val telling = head.filterNot { it in common || it.all(Char::isDigit) }
            val title = (telling.ifEmpty { if (end == words.size || seasonNumber == null) head.filterNot { it in seasonWords } else emptyList() }).toSet()
            val number = words.firstOrNull { it.length in 1..3 && it.all(Char::isDigit) }?.toInt()
            return RecoveryName(title, year, seasonNumber, episode, number, tags)
        }
    }
}

/**
 * Folders still to look in, most promising first. Every fourth turn goes to the one that has waited longest,
 * so a wrong guess delays an unrelated folder but never starves it. Equal scores keep the order they were added in.
 */
internal class RecoveryFrontier<T>(private val limit: Int = Int.MAX_VALUE) {
    private class Waiting<T>(val item: T, var score: Int, val turn: Long) { var gone = false }

    private val best = PriorityQueue<Waiting<T>>(compareByDescending<Waiting<T>> { it.score }.thenBy { it.turn })
    private val oldest = ArrayDeque<Waiting<T>>()
    private var turns = 0L
    private var taken = 0L
    var size = 0
        private set

    init { require(limit > 0) }

    fun isNotEmpty() = size > 0

    /** False when a folder had to be given up to stay inside the limit: the one that promised least. */
    fun add(item: T, score: Int): Boolean {
        val entry = Waiting(item, score, turns++)
        var whole = true
        if (size >= limit) {
            whole = false
            val least = best.minWith(compareBy<Waiting<T>> { it.score }.thenByDescending { it.turn })
            if (least.score >= score) return false
            remove(least)
        }
        best += entry
        oldest += entry
        size++
        return whole
    }

    fun next(): T {
        check(size > 0)
        while (oldest.peekFirst()?.gone == true) oldest.removeFirst()
        val entry = if (++taken % FAIR_TURN == 0L) oldest.removeFirst() else best.peek()!!
        remove(entry)
        return entry.item
    }

    /** Something just read makes some waiting folders more promising. None is added, lost or moved back. */
    fun raise(by: (T) -> Int) {
        val waiting = best.toList()
        best.clear()
        for (entry in waiting) entry.score += by(entry.item).coerceAtLeast(0)
        best += waiting
    }

    private fun remove(entry: Waiting<T>) {
        entry.gone = true
        best.remove(entry)
        size--
    }

    private companion object { const val FAIR_TURN = 4 }
}
