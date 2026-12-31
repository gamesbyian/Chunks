package io.github.gamesbyian.chunks.model

import java.util.TreeSet

/**
 * Explicit semantic names, independent of loaded transfers and physical Places.
 * Adding a Collection name does not add members or contact any server.
 */
object CollectionNameRegistryRules {
    const val MAX_NAMES = 256

    fun add(existing: Collection<String>, proposed: String): List<String>? {
        val name = CollectionMembershipRules.cleanName(proposed) ?: return null
        val names = CollectionMembershipRules.ordered(existing)
        if (names.any { it.equals(name, ignoreCase = true) }) return names
        if (names.size >= MAX_NAMES) return null
        return CollectionMembershipRules.ordered(names + name)
    }

    /** Validate the entire pasted list before offering any additions. */
    fun additions(existing: List<String>, text: String): List<String>? {
        if (text.length > 65536) return null
        val result = mutableListOf<String>()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val name = CollectionMembershipRules.cleanName(line) ?: return null
            if (existing.any { it.equals(name, true) } || result.any { it.equals(name, true) }) continue
            if (existing.size + result.size >= MAX_NAMES) return null
            result += name
        }
        return CollectionMembershipRules.ordered(result)
    }

    /** Keep valid confirmed names in arrival order up to capacity, then sort the combined registry once. */
    fun registerConfirmed(existing: List<String>, confirmed: List<String>): List<String> {
        if (existing.size >= MAX_NAMES) return existing
        val added = mutableListOf<String>()
        val keys = existing.mapTo(HashSet(), CollectionMembershipRules::nameKey)
        val caseInsensitive = TreeSet(String.CASE_INSENSITIVE_ORDER).apply { addAll(existing) }
        for (proposed in confirmed) {
            val name = CollectionMembershipRules.cleanName(proposed) ?: continue
            if (name in caseInsensitive || !keys.add(CollectionMembershipRules.nameKey(name))) continue
            caseInsensitive.add(name)
            added += name
            if (existing.size + added.size == MAX_NAMES) break
        }
        return if (added.isEmpty()) existing else (existing + added).sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
}
