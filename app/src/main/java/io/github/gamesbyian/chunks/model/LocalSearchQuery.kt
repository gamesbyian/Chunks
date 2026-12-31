package io.github.gamesbyian.chunks.model

import java.text.Normalizer
import java.util.Locale

/** One compiled, in-memory query over already authorized presentation fields. */
internal class LocalSearchQuery(rawQuery: String, private val domain: Domain) {
    enum class Domain(val maxEdits: Int) { FILES(1), TRANSFERS(2), OPTIONS(3) }

    /** A fixed options label, alias list or description reused across query edits. */
    class OptionsText(val text: String) {
        internal val tokens = tokenize(text, Domain.OPTIONS)
    }

    private val literal = rawQuery.trim()
    val isBlank: Boolean get() = literal.isEmpty()
    private val normalized = normalize(literal)
    private val exactTransferIdentity =
        literal.length in hashLengths && hashPattern.matches(literal.lowercase(Locale.ROOT))
    private val approximate = literal.length <= MAX_QUERY_LENGTH && searchableText.matches(normalized)
    private val extensions = if (domain == Domain.FILES) explicitExtensions(normalized) else emptySet()
    private val terms = if (approximate) {
        words.findAll(normalized).map { match ->
            val word = match.value
            val exact = exactWord(word, domain)
            val budget = if (exact) 0 else when (word.length) {
                in 4..7 -> 1
                in 8..12 -> 2
                in 13..MAX_FUZZY_WORD_LENGTH -> if (domain == Domain.OPTIONS) 3 else 2
                else -> 0
            }
            Term(word, exact, minOf(budget, domain.maxEdits))
        }.distinct().toList()
    } else emptyList()
    private val distanceWidth = terms.maxOfOrNull { if (it.edits > 0) it.word.length + it.edits else 0 } ?: 0
    private val literalSubstringAllowed = domain != Domain.OPTIONS || terms.none { it.word.length <= 3 }

    /** Returns a lower cost for stronger matches, or null if any term is missing. */
    fun cost(vararg fields: String?): Int? {
        if (isBlank) return 0
        val candidates = fields.filterNotNull()
        if (extensions.isNotEmpty() && (extensions.size != 1 ||
                candidates.none { fileExtension(normalize(it)) == extensions.single() })) return null
        return score(candidates) { candidates.flatMap { tokenize(it, domain) } }
    }

    fun cost(vararg fields: OptionsText): Int? =
        score(fields.map { it.text }) { fields.flatMap { it.tokens } }

    private inline fun score(candidates: List<String>, candidatesTokens: () -> List<Token>): Int? {
        if (isBlank) return 0
        if (candidates.any { it.equals(literal, ignoreCase = true) }) return 0
        if (candidates.any { it.startsWith(literal, ignoreCase = true) }) return 1
        if (literalSubstringAllowed && candidates.any { it.contains(literal, ignoreCase = true) }) return 2
        if (terms.isEmpty()) return null
        return scoreTerms(candidatesTokens())
    }

    private fun scoreTerms(tokens: List<Token>): Int? {
        var cost = 3
        var distance: EditDistance? = null
        for (term in terms) {
            var best = NO_MATCH
            for (token in tokens) {
                best = minOf(best, termCost(term, token) {
                    distance ?: EditDistance(distanceWidth).also { distance = it }
                })
                if (best == 0) break
            }
            if (best == NO_MATCH) return null
            cost += best
        }
        return cost
    }

    fun matchesAlias(aliases: OptionsText): Boolean =
        terms.size == 1 && aliases.tokens.any { it.word == normalized }

    /**
     * Readable authorized fields can match approximately. An identity-shaped
     * query is a literal lookup, and hashes never enter the fuzzy token set.
     */
    fun matchesTransfer(
        hash: String,
        displayName: String,
        originalName: String,
        directory: String? = null,
        v2: String? = null,
        mediaTitle: () -> String?
    ): Boolean {
        if (isBlank) return true
        if (exactTransferIdentity) {
            return hash.equals(literal, ignoreCase = true) || v2.equals(literal, ignoreCase = true)
        }
        if (hash.contains(literal, ignoreCase = true) || v2?.contains(literal, ignoreCase = true) == true) return true
        if (displayName.contains(literal, ignoreCase = true) ||
            originalName.contains(literal, ignoreCase = true) ||
            directory?.contains(literal, ignoreCase = true) == true) return true
        val title = mediaTitle()
        if (title?.contains(literal, ignoreCase = true) == true) return true
        if (terms.isEmpty()) return false
        val tokens = buildList {
            addAll(tokenize(displayName, domain))
            if (originalName != displayName) addAll(tokenize(originalName, domain))
            if (directory != null && directory != displayName && directory != originalName)
                addAll(tokenize(directory, domain))
            if (title != null && title != displayName && title != originalName && title != directory)
                addAll(tokenize(title, domain))
        }
        return scoreTerms(tokens) != null
    }

    private inline fun termCost(term: Term, token: Token, distance: () -> EditDistance): Int {
        if (term.word == token.word) return 0
        if (token.exact || term.exact) return NO_MATCH
        if (token.word.startsWith(term.word)) return 1
        if (term.edits == 0) return NO_MATCH
        val fuzzyCost = distance().compare(term.word, token.word, term.edits)
        return if (fuzzyCost <= term.edits) 2 + fuzzyCost else NO_MATCH
    }

    private data class Term(val word: String, val exact: Boolean, val edits: Int)
    internal data class Token(val word: String, val exact: Boolean)

    /** Adjacent transposition (optimal string alignment), restricted to cells within the edit budget. */
    private class EditDistance(width: Int) {
        private val rows = Array(3) { IntArray(width + 1) }

        fun compare(needle: String, word: String, maxEdits: Int): Int {
            val width = minOf(word.length, needle.length + maxEdits)
            val shortest = needle.length - maxEdits
            if (width < shortest) return NO_MATCH
            val prefix = width < word.length
            // Fuzzy typing can match an incomplete word but must retain its first character.
            if (prefix && needle.first() != word.first()) return NO_MATCH

            val outside = maxEdits + 1
            var older = rows[0]
            var previous = rows[1]
            var current = rows[2]
            for (column in 0..minOf(width, outside)) previous[column] = column
            for (row in 1..needle.length) {
                val first = maxOf(1, row - maxEdits)
                val last = minOf(width, row + maxEdits)
                // Only these edges are visible from the next row. Deeper cells from an earlier comparison stay unused.
                current[first - 1] = if (first == 1) row else outside
                if (last < width) current[last + 1] = outside
                for (column in first..last) {
                    val substitution = if (needle[row - 1] == word[column - 1]) 0 else 1
                    var best = minOf(current[column - 1] + 1, previous[column] + 1, previous[column - 1] + substitution)
                    if (row > 1 && column > 1 && needle[row - 1] == word[column - 2] && needle[row - 2] == word[column - 1]) {
                        best = minOf(best, older[column - 2] + 1)
                    }
                    current[column] = best
                }
                val reusable = older
                older = previous
                previous = current
                current = reusable
            }
            return if (prefix) (shortest..width).minOf { previous[it] } else previous[width]
        }
    }

    companion object {
        private const val MAX_QUERY_LENGTH = 256
        private const val MAX_FUZZY_WORD_LENGTH = 64
        private const val NO_MATCH = Int.MAX_VALUE
        private val searchableText = Regex("""[\p{L}\p{M}\p{N}\p{Z}\s._/\\-]*""")
        private val words = Regex("[\\p{L}\\p{M}\\p{N}]+")
        private val suffixPattern = Regex("[a-z0-9]{1,16}")
        private val whitespace = Regex("""[\s\p{Z}]+""")
        private val hashLengths = setOf(32, 40, 64)
        private val hashPattern = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64}|[a-z2-7]{32})")
        private val knownExtensions = setOf(
            "mkv", "mp4", "m4v", "avi", "mov", "webm", "mpeg", "mpg", "mp3", "m4a",
            "aac", "flac", "alac", "wav", "opus", "srt", "ass", "ssa", "vtt", "sub", "torrent",
            "zip", "rar", "7z", "tar", "gz", "epub", "pdf", "mobi", "cbr", "cbz", "iso", "apk",
            "jpg", "jpeg", "png", "nfo", "txt"
        )

        private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

        private fun exactWord(word: String, domain: Domain): Boolean =
            word.any(Char::isDigit) || (domain == Domain.FILES && word in knownExtensions) ||
                (word.length in hashLengths && hashPattern.matches(word))

        private fun tokenize(field: String, domain: Domain): List<Token> {
            val value = normalize(field)
            val suffix = fileExtension(value)
            return words.findAll(value).map { match ->
                val word = match.value
                Token(word, exactWord(word, domain) ||
                    (suffix == word && match.range.last == value.lastIndex &&
                        (domain == Domain.FILES || word in knownExtensions)))
            }.toList()
        }

        private fun fileExtension(value: String): String? {
            val leaf = value.fileLabelLeaf()
            val suffix = leaf.substringAfterLast('.', "")
            return suffix.takeIf(suffixPattern::matches)
        }

        private fun explicitExtensions(query: String): Set<String> {
            val tokens = query.split(whitespace)
            val explicit = tokens.mapNotNullTo(mutableSetOf()) { token ->
                fileExtension(token).takeIf { token.startsWith('.') }
            }
            if (explicit.isNotEmpty()) return explicit
            val suffix = fileExtension(tokens.last())
            return if (suffix in knownExtensions) setOf(requireNotNull(suffix)) else emptySet()
        }

    }
}
