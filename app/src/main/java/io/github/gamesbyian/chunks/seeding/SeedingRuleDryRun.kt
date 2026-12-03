package io.github.gamesbyian.chunks.seeding

/**
 * MF31 "Check conflicts" against current transfers: what a draft rule would do to the transfers one
 * exact environment holds right now, if they were added after saving. Pure over an engine snapshot
 * and the environment's frozen assignments. It saves, writes and pauses nothing, and existing
 * transfers keep the limits they were given: the result only says where they would differ.
 */
object SeedingRuleDryRun {
    data class Result(
        val checked: Int,
        /** Tracker details (or the private flag this rule needs) not known yet; cannot be judged. */
        val pending: Int,
        /** Known metadata matches the draft's trackers and private/public condition here. */
        val matching: Int,
        /** Of [matching]: the draft would win after saving. */
        val wouldApply: Int,
        /** Of [wouldApply]: frozen with different limits than the draft. */
        val differentLimits: Int,
        /** Of [wouldApply]: frozen with the same limits as the draft. */
        val sameLimits: Int,
        /** Of [wouldApply]: present before seeding rules were turned on, so never managed. */
        val unmanaged: Int,
        /** Of [wouldApply]: no assignment recorded yet. */
        val notYetAssigned: Int,
        /** Of [matching]: an earlier saved rule would win instead, by that rule's name. */
        val takenBy: Map<String, Int>
    )

    /** The saved order exactly as Save produces it: an edited rule keeps its place, a new one is appended. */
    fun rulesAfterSave(draft: SeedingRule, saved: List<SeedingRule>): List<SeedingRule> {
        val index = saved.indexOfFirst { it.id == draft.id }
        return if (index < 0) saved + draft else saved.toMutableList().apply { this[index] = draft }
    }

    fun evaluate(
        draft: SeedingRule, saved: List<SeedingRule>, environment: String, default: SeedingPolicy,
        transfers: List<SeedingController.Facts>, assignment: (String) -> SeedingController.Assignment?
    ): Result {
        val after = rulesAfterSave(draft, saved)
        var pending = 0; var matching = 0; var apply = 0; var different = 0; var same = 0
        var unmanaged = 0; var unassigned = 0
        val takenBy = linkedMapOf<String, Int>()
        if (!draft.appliesTo(environment)) return Result(transfers.size, 0, 0, 0, 0, 0, 0, 0, emptyMap())
        for (t in transfers) {
            val facts = TransferFacts(environment, t.trackerUrls, t.isPrivate)
            val alone = SeedingRuleEngine.resolve(facts, listOf(draft), default)
            if (alone.source == SeedingResolution.Source.PENDING) { pending++; continue }
            if (alone.source != SeedingResolution.Source.RULE) continue
            val r = SeedingRuleEngine.resolve(facts, after, default)
            if (r.source == SeedingResolution.Source.PENDING) { pending++; continue }
            matching++
            if (r.ruleId != draft.id) {
                val name = after.firstOrNull { it.id == r.ruleId }?.name ?: continue
                takenBy[name] = (takenBy[name] ?: 0) + 1
                continue
            }
            apply++
            val frozen = assignment(t.infoHash)
            when {
                frozen == null -> unassigned++
                frozen.policy == null -> unmanaged++
                frozen.policy == draft.policy -> same++
                else -> different++
            }
        }
        return Result(transfers.size, pending, matching, apply, different, same, unmanaged, unassigned, takenBy)
    }

    /** Plain summary; counts only, never torrent names, tracker URLs or passkeys. */
    fun describe(result: Result, environmentLabel: String): List<String> {
        fun n(count: Int, one: String, many: String = one + "s") = "$count ${if (count == 1) one else many}"
        val lines = mutableListOf("Checked ${n(result.checked, "transfer")} on $environmentLabel now.")
        if (result.matching == 0) lines += "None of them match this rule."
        else {
            lines += "${n(result.matching, "transfer")} ${if (result.matching == 1) "matches" else "match"} this rule."
            if (result.wouldApply > 0) {
                val parts = listOfNotNull(
                    result.differentLimits.takeIf { it > 0 }?.let { "$it currently ${if (it == 1) "has" else "have"} different limits" },
                    result.sameLimits.takeIf { it > 0 }?.let { "$it already ${if (it == 1) "has" else "have"} these limits" },
                    result.unmanaged.takeIf { it > 0 }?.let { "$it ${if (it == 1) "was" else "were"} added before seeding rules were on, so Chunks doesn't manage ${if (it == 1) "it" else "them"}" },
                    result.notYetAssigned.takeIf { it > 0 }?.let { "$it ${if (it == 1) "has" else "have"} no limits recorded yet" })
                lines += "This rule would apply to ${result.wouldApply} if ${if (result.wouldApply == 1) "it were" else "they were"} added after saving" +
                    (if (parts.isEmpty()) "." else ": " + parts.joinToString("; ") + ".")
            }
            result.takenBy.forEach { (name, count) ->
                lines += "“$name” is earlier in your saved order, so it would apply to $count of them instead."
            }
        }
        if (result.pending > 0) lines += "${n(result.pending, "transfer")} ${if (result.pending == 1) "is" else "are"} still " +
            "fetching tracker details, so ${if (result.pending == 1) "it" else "they"} can't be checked yet."
        lines += "Nothing was changed. Existing transfers keep the limits they were given."
        return lines
    }
}
