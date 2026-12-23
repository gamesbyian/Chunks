package io.github.gamesbyian.chunks.seeding

import android.content.Context
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader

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

    /** One choice on the Add form, with the limits it would apply. */
    data class Option(val id: String?, val name: String, val limits: String)

    /**
     * Automatic first, then every rule that applies to [environment]; empty when none does.
     * With the chosen [torrent] file, Automatic names what its trackers and private flag resolve to;
     * without one it can name only this client's saved default.
     */
    fun options(context: Context, environment: String, torrent: ByteArray? = null): List<Option> {
        val rules = rulesFor(context, environment)
        if (rules.isEmpty()) return emptyList()
        val fallback = SeedingRuleStore(context).load().defaults[environment] ?: SeedingPolicy()
        val resolved = torrent?.let { automatic(it, environment, rules, fallback) }
        val automatic = if (resolved == null) Option(null, "Automatic (saved rules and default)",
            "A rule matching the trackers wins; otherwise ${fallback.describe()}")
        else Option(null, "Automatic · " + (rules.firstOrNull { it.id == resolved.ruleId }?.name ?: "this client’s default"),
            resolved.policy.describe())
        return listOf(automatic) +
            rules.map { Option(it.id, it.name, it.policy.describe()) }
    }

    /** Null when the file's trackers cannot be read exactly; Automatic then stays general. */
    private fun automatic(torrent: ByteArray, environment: String, rules: List<SeedingRule>,
        fallback: SeedingPolicy): SeedingResolution? {
        val addresses = TorrentMetainfoReader.shareAddresses(torrent) ?: return null
        val private = runCatching { TorrentMetainfoReader.preview(torrent).isPrivate }.getOrNull() ?: return null
        return SeedingRuleEngine.resolve(TransferFacts(environment, addresses.trackers, private), rules, fallback)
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
