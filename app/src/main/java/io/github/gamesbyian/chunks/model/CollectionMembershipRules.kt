package io.github.gamesbyian.chunks.model

import java.util.Locale

/**
 * A Collection is a human-assigned semantic relationship, not a filesystem
 * directory, torrent category or server-side setting. Suggestions never write
 * memberships. All writes require a user-selected transfer and collection.
 */
object CollectionMembershipRules {
    const val MAX_PER_TRANSFER = 32
    const val MAX_CODE_POINTS = 80
    private const val MAX_UTF8_BYTES = 256

    fun cleanName(input: String): String? {
        val name = input.trim()
        if (name.isEmpty() || name.codePointCount(0, name.length) > MAX_CODE_POINTS ||
            name.toByteArray(Charsets.UTF_8).size > MAX_UTF8_BYTES ||
            name.any { ch ->
                ch.isISOControl() || ch.isBidiFormattingControl()
            }) return null
        return name
    }

    /** The caller has already validated the roster and normalized the incoming name. */
    internal fun addValidatedName(members: MutableSet<String>, name: String): Boolean {
        if (members.any { it.equals(name, ignoreCase = true) }) return true
        if (members.size >= MAX_PER_TRANSFER) return false
        members.add(name)
        return true
    }

    internal fun removeValidatedName(existing: Set<String>, name: String): Set<String> =
        existing.filterNotTo(LinkedHashSet()) { it.equals(name, ignoreCase = true) }

    internal fun nameKey(name: String): String = name.lowercase(Locale.ROOT)

    fun ordered(existing: Collection<String>): List<String> {
        val unique = LinkedHashMap<String, String>()
        for (input in existing) {
            val clean = cleanName(input) ?: continue
            unique.putIfAbsent(nameKey(clean), clean)
        }
        return unique.values.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
}
