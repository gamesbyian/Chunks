package io.github.gamesbyian.chunks.engine

/** Resume serialization may omit empty tiers. Compare the complete ordered groups including private URL paths. */
internal fun sameTrackerGroups(expected: List<Pair<String, Int>>, saved: List<Pair<String, Int>>): Boolean {
    fun groups(entries: List<Pair<String, Int>>) =
        entries.groupBy({ it.second }, { it.first }).toSortedMap().values.toList()
    return expected.size == saved.size && groups(expected) == groups(saved)
}
