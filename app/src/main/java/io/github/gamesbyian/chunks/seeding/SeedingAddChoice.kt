package io.github.gamesbyian.chunks.seeding

import android.content.Context
import io.github.gamesbyian.chunks.CarryJobRules
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientSeedingLimits
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The one owner of a person's "Seeding rule" choice at Add, for this device and every client
 * that Smart Seeding manages. It only writes the existing per-transfer assignment (source
 * OVERRIDE, frozen like any other) for a transfer this Add itself registered; enforcement and
 * its at-most-once journal stay with [SeedingController]. Blocking preference I/O.
 */
internal object SeedingAddChoice {
    /** The saved rules a person may pick for one exact environment. Unreadable rules: none. */
    fun rulesFor(context: Context, environment: String): List<SeedingRule> {
        return SeedingRuleStore(context).load().rulesFor(environment)
    }

    private val unsaved get() = tr("seeding.seeding_add_choice.last_change_to_the_rules_is_not_saved",
        "the last change to your seeding rules is not saved yet")

    private fun SeedingRuleStore.Snapshot.rulesFor(environment: String): List<SeedingRule> =
        if (unreadable) emptyList() else rules.filter { it.appliesTo(environment) }

    /** One choice on the Add form, with the limits it would apply. */
    data class Option(val id: String?, val name: String, val limits: String, val refusal: String? = null)

    /** Choices for a client that enforces the limits itself; a rule it cannot hold exactly says why. */
    fun nativeOptions(context: Context, environment: String): List<Option> {
        val store = SeedingRuleStore(context)
        val rules = store.load().rulesFor(environment)
        if (rules.isEmpty()) return emptyList()
        val held = unsaved.takeIf { store.unconfirmed() }
        return listOf(Option(null, tr("seeding.seeding_add_choice.aria2s_own_settings", "aria2’s own settings"), tr("seeding.seeding_add_choice.aria2s_defaults_for_new_transfers_apply",
            "aria2’s defaults for new transfers apply."))) + rules.map {
            Option(it.id, it.name, it.policy.describe(), held ?: nativeRefusal(it.policy))
        }
    }

    fun nativeRefusal(policy: SeedingPolicy): String? = when {
        policy.minSeedSeconds?.let { it > 0 } == true -> tr("seeding.seeding_add_choice.aria2_has_no_minimum_seeding_time",
            "aria2 has no minimum seeding time")
        policy.combine == SeedingPolicy.Combine.ALL && policy.ratioGoal != null && policy.maxSeedSeconds != null ->
            tr("seeding.seeding_add_choice.aria2_stops_at_whichever_limit_comes_first",
                "aria2 stops at whichever limit comes first, not when both are reached")
        else -> Aria2Rpc.seedingRefusal(limits(policy))
    }

    private fun limits(policy: SeedingPolicy) =
        ClientSeedingLimits(policy.ratioGoal, policy.maxSeedSeconds, policy.uploadLimit?.bytesPerSecond)

    /** The limits of rule [ruleId] as aria2 takes them; null when it is gone or cannot be held exactly. */
    fun nativeLimits(context: Context, environment: String, ruleId: String): ClientSeedingLimits? =
        SeedingRuleStore(context).forAutomation()?.rulesFor(environment)?.firstOrNull { it.id == ruleId }?.policy
            ?.takeIf { nativeRefusal(it) == null }?.let(::limits)

    internal fun nativeStore(context: Context, profileId: String) =
        PreferencesAssignmentStore(context, "aria2-chosen-at-add:$profileId")

    /** Keep Smart Seeding off a job whose limits were chosen at Add and are already confirmed by aria2. */
    fun keepNative(context: Context, profileId: String, hash: String, gid: String): String =
        if (nativeStore(context, profileId).put("$hash:$gid", SeedingController.Assignment(null,
                SeedingResolution.Source.OVERRIDE, null, listOf(tr("seeding.seeding_add_choice.chosen_for_this_transfer_at_add",
                    "Chosen for this transfer at Add")))))
            tr("seeding.seeding_add_choice.aria2_confirmed_the_seeding_rule_and_enforces",
                "aria2 confirmed the seeding rule and enforces it itself.")
        else tr("seeding.seeding_add_choice.aria2_confirmed_the_seeding_rule_smart_seeding",
            "aria2 confirmed the seeding rule. Smart Seeding upload limits, if on, may still replace its upload limit.")

    /**
     * Automatic first, then every rule that applies to [environment]; empty when none does.
     * With the chosen [torrent] file, Automatic names what its trackers and private flag resolve to;
     * without one it can name only this client's saved default.
     */
    fun options(context: Context, environment: String, torrent: ByteArray? = null): List<Option> {
        val store = SeedingRuleStore(context)
        val snapshot = store.load()
        val rules = snapshot.rulesFor(environment)
        if (rules.isEmpty()) return emptyList()
        val held = unsaved.takeIf { store.unconfirmed() }
        val fallback = snapshot.defaults[environment] ?: SeedingPolicy()
        val resolved = torrent?.let { automatic(it, environment, rules, fallback) }
        val automatic = if (resolved == null) Option(null, tr("seeding.seeding_add_choice.automatic_saved_rules_and_default",
            "Automatic (saved rules and default)"),
            tr("seeding.seeding_add_choice.a_rule_matching_the_trackers_wins_otherwise",
                "A rule matching the trackers wins; otherwise {fallbackDescribe}",
                fallback.describe()))
        else Option(null, "Automatic · " + (rules.firstOrNull { it.id == resolved.ruleId }?.name ?: tr("seeding.seeding_add_choice.this_clients_default",
            "this client’s default")),
            resolved.policy.describe())
        return listOf(automatic) +
            rules.map { Option(it.id, it.name, it.policy.describe(), held) }
    }

    /** Null when the file's trackers cannot be read exactly; Automatic then stays general. */
    private fun automatic(torrent: ByteArray, environment: String, rules: List<SeedingRule>,
        fallback: SeedingPolicy): SeedingResolution? {
        val (preview, addresses) = runCatching { TorrentMetainfoReader.previewWithShareAddresses(torrent) }.getOrNull()
            ?: return null
        return SeedingRuleEngine.resolve(TransferFacts(environment, addresses?.trackers ?: return null, preview.isPrivate), rules, fallback)
    }

    /** The policy this exact transfer follows now; null when it has none, is unmanaged or its record is unreadable. */
    fun current(context: Context, environment: String, transferKey: String): SeedingPolicy? =
        PreferencesAssignmentStore(context, environment.takeUnless { it == LocalSeeding.ENVIRONMENT }).get(transferKey)?.policy

    /** O153: freeze another client's exact policy for a copy of its job. Null when nothing needs saying, otherwise why or when it applies. */
    fun carry(context: Context, environment: String, transferKey: String, policy: SeedingPolicy, from: String): CarryJobRules.Note? {
        val local = environment == LocalSeeding.ENVIRONMENT
        val store = PreferencesAssignmentStore(context, environment.takeUnless { local })
        val current = store.get(transferKey)
        if (current?.policy == policy && !held(current)) return null
        // A choice made for this transfer on the destination, or anything already done there, is kept.
        if (current != null && (held(current) || current.source == SeedingResolution.Source.OVERRIDE))
            return CarryJobRules.Note(tr("seeding.seeding_add_choice.its_seeding_rule_was_not_carried_the",
                "Its seeding rule was not carried: the copy already has its own"))
        val next = SeedingController.Assignment(policy, SeedingResolution.Source.OVERRIDE, null, listOf(tr("seeding.seeding_add_choice.carried_with_the_job_from",
            "Carried with the job from {from}",
            from)))
        if (!store.replace(transferKey, current, next)) return CarryJobRules.Note(tr("seeding.seeding_add_choice.its_seeding_rule_was_not_saved_for",
            "Its seeding rule was not saved for the copy"))
        return if (local || RemoteSeeding.EnforcementSwitch(context).enabled(environment)) null
        else CarryJobRules.Note(tr("seeding.seeding_add_choice.its_seeding_rule_is_saved_and_applies",
            "Its seeding rule is saved and applies once Smart Seeding is on for that client"), carried = true)
    }

    /** A record that may carry an unconfirmed write, a finished stop or unreadable bytes. */
    private fun held(current: SeedingController.Assignment) = current.stopAttemptedReason != null || current.stoppedByRule != null ||
        current.capPending || (current.policy == null && current.note != null)

    /**
     * Freeze [ruleId] as this transfer's own policy and say what happened. [transferKey] is the
     * key the controller reads: the local seeding identity, or a client's lower-case hash.
     */
    fun assign(context: Context, environment: String, transferKey: String?, ruleId: String): String {
        val rules = SeedingRuleStore(context)
        if (rules.unconfirmed()) return tr("seeding.seeding_add_choice.the_chosen_rule_was_not_applied_because",
            "The chosen seeding rule was not applied, because the last change to your rules is not saved yet. No rule acts on " +
                "this transfer until it is.")
        val rule = rules.load().rulesFor(environment).firstOrNull { it.id == ruleId }
            ?: return tr("seeding.seeding_add_choice.the_chosen_seeding_rule_is_no_longer",
                "The chosen seeding rule is no longer available, so your saved rules and default apply.")
        val notSaved = tr("seeding.seeding_add_choice.the_seeding_rule_was_not_saved_for",
            "The seeding rule {ruleName} was not saved for this transfer. Your saved rules and default apply.",
            rule.name)
        if (transferKey.isNullOrBlank()) return notSaved
        val local = environment == LocalSeeding.ENVIRONMENT
        val store = PreferencesAssignmentStore(context, environment.takeUnless { local })
        val current = store.get(transferKey)
        if (current != null && held(current)) return notSaved
        val next = SeedingController.Assignment(rule.policy, SeedingResolution.Source.OVERRIDE, rule.id,
            listOf(tr("seeding.seeding_add_choice.chosen_for_this_transfer", "Chosen for this transfer: {ruleName}", rule.name)))
        if (!store.replace(transferKey, current, next)) return notSaved
        return if (local || RemoteSeeding.EnforcementSwitch(context).enabled(environment))
            tr("seeding.seeding_add_choice.seeding_rule_for_this_transfer", "Seeding rule for this transfer: {ruleName}.", rule.name)
        else tr("seeding.seeding_add_choice.seeding_rule_saved_for_this_transfer_it",
            "Seeding rule {ruleName} saved for this transfer. It applies once Smart Seeding is on for this client.",
            rule.name)
    }
}
