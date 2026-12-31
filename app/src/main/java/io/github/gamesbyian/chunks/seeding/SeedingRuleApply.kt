package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.l10n.tr

/**
 * MF31 "Apply to existing": an explicit, previewed change of the limits Smart Seeding froze for
 * existing transfers on ONE exact environment. Only transfers already managed with different limits
 * than the rule, and that the rule would govern after saving, are included; transfers that predate
 * seeding rules are never brought under management here.
 *
 * Applying re-freezes each transfer's assignment and nothing else. The stop markers and notes are
 * kept, so an uncertain earlier Pause is never replayed and a transfer already paused by a rule is
 * not started. The new cap or stop is then enforced by the ordinary controller with its own
 * readback. Each transfer is compared with what was previewed immediately before its write, and a
 * rule that changed since the preview applies to none of them.
 */
object SeedingRuleApply {
    data class Change(
        val infoHash: String,
        /** The assignment exactly as previewed; the write is refused if it differs. */
        val before: SeedingController.Assignment,
        val reasons: List<String>,
        val conflicts: List<String>
    )

    data class Plan(val environment: String, val rule: SeedingRule, val changes: List<Change>) {
        /** How many transfers move from each current policy, in first-seen order. */
        val fromPolicies: Map<SeedingPolicy, Int> get() =
            changes.groupingBy { it.before.policy!! }.eachCount()
    }

    fun plan(
        rule: SeedingRule, saved: List<SeedingRule>, environment: String,
        transfers: List<SeedingController.Facts>, assignment: (String) -> SeedingController.Assignment?
    ): Plan {
        if (!rule.appliesTo(environment)) return Plan(environment, rule, emptyList())
        val after = rule.inSavedOrder(saved).filter { it.appliesTo(environment) }
        val changes = transfers.mapNotNull { t ->
            val hosts = TrackerHosts.observed(t.trackerUrls) ?: return@mapNotNull null
            val match = SeedingRuleEngine.selectTrackerRule(hosts, t.isPrivate, after) as? SeedingRuleEngine.TrackerChoice.Match
                ?: return@mapNotNull null
            if (after[match.index].id != rule.id) return@mapNotNull null
            val frozen = assignment(t.infoHash) ?: return@mapNotNull null
            val policy = frozen.policy ?: return@mapNotNull null
            if (policy == rule.policy) return@mapNotNull null
            val result = SeedingRuleEngine.explainTrackerMatch(hosts, t.isPrivate, after, match)
            Change(t.infoHash, frozen, result.reasons, result.conflicts)
        }
        return Plan(environment, rule, changes)
    }

    data class Receipt(
        val applied: Int,
        /** Left alone: its assignment, or the saved rule, changed after the preview. */
        val changedSinceCheck: Int,
        /** The write was not saved; that transfer keeps its previous limits. */
        val notSaved: Int
    )

    /**
     * [savedRule] is the rule as saved right now: anything other than exactly the previewed rule
     * means the preview is stale, and nothing is written.
     */
    fun apply(plan: Plan, savedRule: SeedingRule?, store: SeedingController.AssignmentStore): Receipt {
        if (savedRule != plan.rule) return Receipt(0, plan.changes.size, 0)
        var applied = 0; var changed = 0; var failed = 0
        for (change in plan.changes) {
            val current = try { store.get(change.infoHash) } catch (_: RuntimeException) { null }
            if (current != change.before) { changed++; continue }
            val sameCap = current.policy?.uploadLimit?.bytesPerSecond == plan.rule.policy.uploadLimit?.bytesPerSecond
            val next = current.copy(
                capPending = current.capPending && sameCap,
                note = current.note?.takeUnless { !sameCap && it == CAP_UNCONFIRMED.english },
                policy = plan.rule.policy, source = SeedingResolution.Source.RULE, ruleId = plan.rule.id,
                reasons = change.reasons + tr("seeding.seeding_rule_apply.applied_to_this_existing_transfer_at_your",
                    "Applied to this existing transfer at your request."),
                conflicts = change.conflicts)
            if (try { store.replace(change.infoHash, current, next) } catch (_: RuntimeException) { false }) applied++ else failed++
        }
        return Receipt(applied, changed, failed)
    }

    /** Plain consequences shown before the owner confirms; counts and the owner's own rule only. */
    fun consequences(plan: Plan, environmentLabel: String): List<String> {
        val n = plan.changes.size
        val them = if (n == 1) tr("common.it", "it") else tr("common.them", "them")
        val lines = mutableListOf<String>()
        plan.fromPolicies.forEach { (from, count) ->
            lines += "$count now: ${from.describe(reassure = false)}"
        }
        lines += tr("seeding.seeding_rule_apply.after_applying",
            "After applying: {policyDescribe}",
            plan.rule.policy.describe(reassure = false))
        if (plan.changes.any { stopsSooner(it.before.policy!!, plan.rule.policy) })
            lines += tr("seeding.seeding_rule_apply.this_can_stop_seeding_sooner_if_already",
                "This can stop seeding sooner. If {detail} already reached the new stop condition, Chunks pauses {n, plural, one {it} " +
                "other {each one}} once at its next check on {environmentLabel}.",
                if (n == 1) tr("seeding.seeding_rule_apply.it_has", "it has") else tr("seeding.seeding_rule_apply.any_of_have",
                "any of {them} have",
                them), n, environmentLabel)
        lines += tr("seeding.seeding_rule_apply.transfers_already_paused_by_a_rule_stay",
            "Transfers already paused by a rule stay paused. Nothing is removed or deleted, and other transfers on {environmentLabel} " +
            "and other clients are not changed.",
            environmentLabel)
        return lines
    }

    /** True when [next] can end seeding where [current] would not have yet. */
    internal fun stopsSooner(current: SeedingPolicy, next: SeedingPolicy): Boolean {
        if (next.seedsForever) return false
        if (current.seedsForever) return true
        val ratioSooner = next.ratioGoal != null && (current.ratioGoal == null || next.ratioGoal < current.ratioGoal)
        val timeSooner = next.maxSeedSeconds != null &&
            (current.maxSeedSeconds == null || next.maxSeedSeconds < current.maxSeedSeconds)
        val minimumShorter = (next.minSeedSeconds ?: 0) < (current.minSeedSeconds ?: 0)
        // "Any condition" can end seeding before "all conditions"; the reverse cannot.
        val anySooner = next.combine == SeedingPolicy.Combine.ANY && current.combine == SeedingPolicy.Combine.ALL
        return ratioSooner || timeSooner || minimumShorter || anySooner
    }
}
