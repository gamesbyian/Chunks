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
    /** Parse the selected scope once for the whole inventory. */
    fun selection(selected: String?): (Collection<String>) -> Boolean {
        if (selected == null) return { true }
        val wanted = segments(selected)
        if (wanted.isEmpty()) return { false }
        return { memberships ->
            memberships.any { member ->
                val have = segments(member)
                have.size >= wanted.size && wanted.indices.all { have[it].equals(wanted[it], ignoreCase = true) }
            }
        }
    }

    /** The nesting segments of [name]; the whole trimmed name when it is not well-formed nesting. */
    private fun segments(name: String): List<String> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return emptyList()
        val parts = trimmed.split(SEPARATOR)
        return if (parts.any { it.isEmpty() }) listOf(trimmed) else parts
    }

    private val SEPARATOR = Regex("\\s+/\\s+")

    /**
     * Every collection the given transfers belong to, with how many transfers each would show (a nested
     * member also counts toward its parents, once per transfer), alphabetical. The first spelling seen wins.
     */
    fun choices(memberships: Collection<Collection<String>>): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Count>()
        val seen = HashSet<String>()
        val prefix = StringBuilder()
        for (names in memberships) {
            seen.clear()
            for (name in names) {
                prefix.setLength(0)
                for (part in segments(name)) {
                    if (prefix.isNotEmpty()) prefix.append(" / ")
                    prefix.append(part)
                    val label = prefix.toString()
                    val key = label.lowercase(Locale.ROOT)
                    if (seen.add(key)) counts.getOrPut(key) { Count(label) }.total++
                }
            }
        }
        return counts.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label }).map { it.label to it.total }
    }

    private class Count(val label: String, var total: Int = 0)
}
