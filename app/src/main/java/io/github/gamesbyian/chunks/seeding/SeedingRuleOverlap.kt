package io.github.gamesbyian.chunks.seeding

/**
 * MF31 "Try a change" for rule edits: before a draft rule is saved, which other saved rules would
 * also match the same tracker hosts on the same clients with DIFFERENT limits, and which one saved
 * order makes win. Pure and read-only over the rules themselves: no transfers, network or mutation.
 * Overlaps with identical limits are not reported, matching [SeedingRuleEngine.resolve].
 */
internal object SeedingRuleOverlap {
    data class Overlap(
        val otherName: String,
        /** True: the other rule is earlier in saved order, so IT applies where both match. */
        val otherWins: Boolean,
        /** The most specific shared tracker domains, sorted. */
        val domains: List<String>,
        /** Exact environment IDs, in [environments] order, where both rules apply. */
        val environments: List<String>,
        /** Both rules also apply to remote clients added later. */
        val futureClients: Boolean
    )

    /**
     * [saved] is the saved order. The draft keeps its own position when it is already saved
     * (same id) and is otherwise appended, exactly as saving does.
     */
    fun preview(draft: SeedingRule, saved: List<SeedingRule>, environments: List<String>): List<Overlap> {
        val ownIndex = saved.indexOfFirst { it.id == draft.id }
        return saved.withIndex().filter { it.value.id != draft.id }.mapNotNull { (index, other) ->
            if (other.policy == draft.policy) return@mapNotNull null
            if (draft.privateOnly != null && other.privateOnly != null && draft.privateOnly != other.privateOnly)
                return@mapNotNull null
            val domains = sortedSetOf<String>()
            for (chosen in draft.trackerDomains) {
                for (candidate in other.trackerDomains) {
                    when {
                        TrackerHosts.matches(chosen, candidate) -> domains += chosen
                        TrackerHosts.matches(candidate, chosen) -> domains += candidate
                    }
                }
            }
            if (domains.isEmpty()) return@mapNotNull null
            val shared = environments.filter { draft.appliesTo(it) && other.appliesTo(it) }
            val future = draft.includeFutureEnvironments && other.includeFutureEnvironments
            if (shared.isEmpty() && !future) return@mapNotNull null
            Overlap(other.name, otherWins = ownIndex < 0 || index < ownIndex, domains.toList(), shared, future)
        }
    }
}
