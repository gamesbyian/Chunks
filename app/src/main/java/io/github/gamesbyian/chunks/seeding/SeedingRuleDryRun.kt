package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.seeding.SeedingRuleEngine.TrackerChoice
import io.github.gamesbyian.chunks.l10n.tr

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

    fun evaluate(
        draft: SeedingRule, saved: List<SeedingRule>, environment: String,
        transfers: List<SeedingController.Facts>, assignment: (String) -> SeedingController.Assignment?
    ): Result {
        var pending = 0; var matching = 0; var apply = 0; var different = 0; var same = 0
        var unmanaged = 0; var unassigned = 0
        val takenBy = linkedMapOf<String, Int>()
        if (!draft.appliesTo(environment)) return Result(transfers.size, 0, 0, 0, 0, 0, 0, 0, emptyMap())
        val after = draft.inSavedOrder(saved).filter { it.appliesTo(environment) }
        val draftOnly = listOf(draft)
        for (t in transfers) {
            val hosts = TrackerHosts.observed(t.trackerUrls)
            when (SeedingRuleEngine.selectTrackerRule(hosts, t.isPrivate, draftOnly)) {
                TrackerChoice.PendingTrackers, TrackerChoice.PendingPrivacy -> { pending++; continue }
                TrackerChoice.Default -> continue
                is TrackerChoice.Match -> Unit
            }
            val winning = when (val choice = SeedingRuleEngine.selectTrackerRule(hosts, t.isPrivate, after)) {
                TrackerChoice.PendingTrackers, TrackerChoice.PendingPrivacy -> { pending++; continue }
                TrackerChoice.Default -> continue
                is TrackerChoice.Match -> after[choice.index]
            }
            matching++
            if (winning.id != draft.id) {
                takenBy[winning.name] = (takenBy[winning.name] ?: 0) + 1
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
        val lines = mutableListOf(tr("seeding.seeding_rule_dry_run.checked_on_now",
            "Checked {n} on {environmentLabel} now.",
            n(result.checked, "transfer"), environmentLabel))
        if (result.matching == 0) lines += tr("seeding.seeding_rule_dry_run.none_of_them_match_this_rule", "None of them match this rule.")
        else {
            lines += tr("seeding.seeding_rule_dry_run.matches_this_rule",
                "{n} {matching, plural, one {matches} other {match}} this rule.",
                n(result.matching, "transfer"), result.matching)
            if (result.wouldApply > 0) {
                val parts = listOfNotNull(
                    result.differentLimits.takeIf { it > 0 }?.let { tr("seeding.seeding_rule_dry_run.currently_has_different_limits",
                        "{value} currently {value, plural, one {has} other {have}} different limits",
                        it) },
                    result.sameLimits.takeIf { it > 0 }?.let { tr("seeding.seeding_rule_dry_run.already_has_these_limits",
                        "{value} already {value, plural, one {has} other {have}} these limits",
                        it) },
                    result.unmanaged.takeIf { it > 0 }?.let { tr("seeding.seeding_rule_dry_run.was_added_before_seeding_rules_were_on",
                        "{value} {value, plural, one {was} other {were}} added before seeding rules were on, so Chunks doesn't manage " +
                        "{value, plural, one {it} other {them}}",
                        it) },
                    result.notYetAssigned.takeIf { it > 0 }?.let { tr("seeding.seeding_rule_dry_run.has_no_limits_recorded_yet",
                        "{value} {value, plural, one {has} other {have}} no limits recorded yet",
                        it) })
                lines += tr("seeding.seeding_rule_dry_run.this_rule_would_apply_to_if_it",
                    "This rule would apply to {wouldApply} if {wouldApply, plural, one {it were} other {they were}} added after " +
                    "saving{detail}",
                    result.wouldApply, (if (parts.isEmpty()) "." else ": " + parts.joinToString("; ") + "."))
            }
            result.takenBy.forEach { (name, count) ->
                lines += tr("seeding.seeding_rule_dry_run.is_earlier_in_your_saved_order_so",
                    "“{name}” is earlier in your saved order, so it would apply to {count} of them instead.",
                    name, count)
            }
        }
        if (result.pending > 0) lines += tr("seeding.seeding_rule_dry_run.is_still_fetching_tracker_details_so_it",
            "{n} {pending, plural, one {is} other {are}} still fetching tracker details, so {pending, plural, one {it} other {they}} " +
            "can't be checked yet.",
            n(result.pending, "transfer"), result.pending)
        lines += tr("seeding.seeding_rule_dry_run.nothing_was_changed_existing_transfers_keep_the",
            "Nothing was changed. Existing transfers keep the limits they were given.")
        return lines
    }
}
