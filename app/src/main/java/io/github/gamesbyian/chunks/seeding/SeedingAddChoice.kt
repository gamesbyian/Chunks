package io.github.gamesbyian.chunks.seeding

import android.content.Context

/**
 * The one owner of a person's "Seeding rule" choice at Add, for this device and every client
 * that Smart Seeding manages. It only writes the existing per-transfer assignment (source
 * OVERRIDE, frozen like any other) for a transfer this Add itself registered; enforcement and
 * its at-most-once journal stay with [SeedingController]. Blocking preference I/O.
 */
internal object SeedingAddChoice {
    /** The saved rules a person may pick for one exact environment. Unreadable rules: none. */
    fun rulesFor(context: Context, environment: String): List<SeedingRule> {
        val snapshot = SeedingRuleStore(context).load()
        return if (snapshot.unreadable) emptyList() else snapshot.rules.filter { it.appliesTo(environment) }
    }

    /**
     * Freeze [ruleId] as this transfer's own policy and say what happened. [transferKey] is the
     * key the controller reads: the local seeding identity, or a client's lower-case hash.
     */
    fun assign(context: Context, environment: String, transferKey: String?, ruleId: String): String {
        val rule = rulesFor(context, environment).firstOrNull { it.id == ruleId }
            ?: return "The chosen seeding rule is no longer available, so your saved rules and default apply."
        val notSaved = "The seeding rule ${rule.name} was not saved for this transfer. Your saved rules and default apply."
        if (transferKey.isNullOrBlank()) return notSaved
        val local = environment == LocalSeeding.ENVIRONMENT
        val store = PreferencesAssignmentStore(context, environment.takeUnless { local })
        val current = store.get(transferKey)
        // A record that may carry an unconfirmed write, a finished stop or unreadable bytes is kept.
        if (current != null && (current.stopAttemptedReason != null || current.stoppedByRule != null ||
                current.capPending || (current.policy == null && current.note != null))) return notSaved
        val next = SeedingController.Assignment(rule.policy, SeedingResolution.Source.OVERRIDE, rule.id,
            listOf("Chosen for this transfer: ${rule.name}"))
        if (!store.replace(transferKey, current, next)) return notSaved
        return if (local || RemoteSeeding.EnforcementSwitch(context).enabled(environment))
            "Seeding rule for this transfer: ${rule.name}."
        else "Seeding rule ${rule.name} saved for this transfer. It applies once Smart Seeding is on for this client."
    }
}
