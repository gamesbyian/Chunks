package io.github.gamesbyian.chunks.model

import java.util.Locale

/**
 * A scoped, non-mutating view filter, never a rule or automatic organizer.
 *
 * A name with a spaced slash ("Movies / Sci-fi") is a nested collection: choosing "Movies" also shows
 * members of "Movies / Sci-fi". An unspaced slash ("AC/DC") is part of the name. Names stay exactly as
 * the person typed them; nothing is renamed.
 */
object CollectionMembershipFilter {
    fun matches(selected: String?, memberships: Collection<String>): Boolean =
        selected == null || memberships.any { within(it, selected) }

    /** True when [name] is [collection] itself or nested under it. */
    fun within(name: String, collection: String): Boolean {
        val wanted = segments(collection)
        val have = segments(name)
        if (wanted.isEmpty() || have.size < wanted.size) return false
        return wanted.indices.all { have[it].equals(wanted[it], ignoreCase = true) }
    }

    /** The nesting segments of [name]; the whole trimmed name when it is not well-formed nesting. */
    private fun segments(name: String): List<String> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return emptyList()
        val parts = trimmed.split(SEPARATOR)
        return if (parts.any { it.isEmpty() }) listOf(trimmed) else parts
    }

    private val SEPARATOR = Regex("\\s+/\\s+")

    /** "Movies / Sci-fi / 1970s" → ["Movies", "Movies / Sci-fi"]; a plain name has none. */
    fun parents(name: String): List<String> {
        val parts = segments(name)
        if (parts.size < 2) return emptyList()
        return (1 until parts.size).map { parts.take(it).joinToString(" / ") }
    }

    /**
     * Every collection the given transfers belong to, with how many transfers each would show (a nested
     * member also counts toward its parents, once per transfer), alphabetical. The first spelling seen wins.
     */
    fun choices(memberships: Collection<Collection<String>>): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Pair<String, Int>>()
        memberships.forEach { names ->
            names.flatMap { parents(it) + segments(it).joinToString(" / ") }.filter { it.isNotEmpty() }
                .distinctBy { it.lowercase(Locale.ROOT) }
                .forEach { name ->
                    val key = name.lowercase(Locale.ROOT)
                    counts[key] = (counts[key]?.first ?: name) to ((counts[key]?.second ?: 0) + 1)
                }
        }
        return counts.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })
    }
}
