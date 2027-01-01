package io.github.gamesbyian.chunks.seeding

import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.joinedWithAnd
import io.github.gamesbyian.chunks.l10n.joinedWithOr
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Smart Seeding Rules domain (docs/SMART-SEEDING-RULES.md), shared by the
 * local engine and every rTorrent profile. Pure and offline: no engine,
 * tracker API or network. Enforcement belongs to per-engine adapters that
 * must verify what they apply; nothing here claims a policy is active.
 */

/** An upload cap in exact bytes per second, remembering the unit the user chose. */
data class RateLimit(val bytesPerSecond: Long, val unit: Unit) {
    enum class Unit(val label: String, val bytes: BigDecimal) {
        BYTES("B/s", BigDecimal.ONE),
        KIB("KiB/s", BigDecimal(1024)),
        MIB("MiB/s", BigDecimal(1024 * 1024)),
        KB("kB/s", BigDecimal(1000)),
        MB("MB/s", BigDecimal(1_000_000)),
        KBIT("kbit/s", BigDecimal(125)),
        MBIT("Mbit/s", BigDecimal(125_000))
    }

    /** "24 KiB/s (196.6 kbit/s)": the chosen unit, plus bits so kbps/KiB confusion is visible. */
    fun describe(): String {
        val amount = BigDecimal(bytesPerSecond).divide(unit.bytes, 3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        val kbit = BigDecimal(bytesPerSecond).divide(BigDecimal(125), 1, RoundingMode.HALF_UP).toPlainString()
        return if (unit == Unit.KBIT) tr("seeding.seeding_rules.kbit_s_s",
            "{amount} kbit/s ({bytesPerSecond}/s)",
            amount, Units.bytes(bytesPerSecond)) else tr("seeding.seeding_rules.kbit_s",
            "{amount} {unitLabel} ({kbit} kbit/s)",
            amount, unit.label, kbit)
    }

    companion object {
        private val pattern = Regex("""^\s*(\d+(?:\.\d+)?)\s*([A-Za-z/]+)\s*$""")
        private val units = mapOf(
            "b/s" to Unit.BYTES, "bps" to null, // "bps" alone is ambiguous between bits and bytes
            "kib/s" to Unit.KIB, "kibps" to Unit.KIB, "mib/s" to Unit.MIB,
            "kb/s" to Unit.KB, "mb/s" to Unit.MB,
            "kbit/s" to Unit.KBIT, "kbps" to Unit.KBIT, "kbits/s" to Unit.KBIT,
            "mbit/s" to Unit.MBIT, "mbps" to Unit.MBIT, "mbits/s" to Unit.MBIT)

        /**
         * Parses "24 KiB/s", "24 kB/s", "24 kbps" or "1.5 MiB/s". Bare numbers,
         * "k", "bps" and anything that would need rounding to whole bytes are
         * refused with a reason; nothing is silently reinterpreted.
         */
        fun parse(text: String): Result<RateLimit> {
            val match = pattern.matchEntire(text) ?: return Result.failure(IllegalArgumentException(
                tr("seeding.seeding_rules.enter_a_number_and_a_unit_for", "Enter a number and a unit, for example 24 KiB/s or 192 kbit/s")))
            val key = match.groupValues[2].lowercase(Locale.ROOT)
            if (key !in units || units[key] == null) return Result.failure(IllegalArgumentException(
                tr("seeding.seeding_rules.is_ambiguous_use_kib_s_or_kb",
                    "\"{groupValues}\" is ambiguous. Use KiB/s or kB/s for bytes, kbit/s for bits",
                    match.groupValues[2])))
            val unit = units.getValue(key)!!
            val bytes = BigDecimal(match.groupValues[1]).multiply(unit.bytes)
            if (bytes.signum() <= 0) return Result.failure(IllegalArgumentException(tr("seeding.seeding_rules.the_limit_must_be_above_zero",
                "The limit must be above zero")))
            val whole = try { bytes.longValueExact() } catch (_: ArithmeticException) {
                return Result.failure(IllegalArgumentException(tr("seeding.seeding_rules.that_limit_is_not_a_whole_number",
                    "That limit is not a whole number of bytes per second; choose another value or unit")))
            }
            return Result.success(RateLimit(whole, unit))
        }
    }
}

/** Checked conversion for rule-editor duration input, avoiding Long overflow
 * turning a huge positive day/hour value into a negative policy duration. */
object SeedingDurationInput {
    fun maxDaysInSeconds(days: Long?): Long? =
        days?.takeIf { it > 0L && it <= Long.MAX_VALUE / 86_400L }?.times(86_400L)

    fun minimumHoursInSeconds(hours: Long?): Long? =
        hours?.takeIf { it >= 0L && it <= Long.MAX_VALUE / 3_600L }?.times(3_600L)
}

/** Ratio, duration and upload cap are independent; a cap never means "stop". */
data class SeedingPolicy(
    /** Null: never stop because of ratio. */
    val ratioGoal: BigDecimal? = null,
    /** Seed at least this long before any stop condition counts. */
    val minSeedSeconds: Long? = null,
    /** Stop after this long, if [combine] allows. Null: no time limit. */
    val maxSeedSeconds: Long? = null,
    val uploadLimit: RateLimit? = null,
    val combine: Combine = Combine.ANY
) {
    enum class Combine { ANY, ALL }

    init {
        require(ratioGoal == null || ratioGoal.signum() > 0) { tr("seeding.seeding_rules.ratio_goal_must_be_above_zero",
            "Ratio goal must be above zero") }
        require(minSeedSeconds == null || minSeedSeconds >= 0)
        require(maxSeedSeconds == null || maxSeedSeconds > 0)
    }

    val seedsForever get() = ratioGoal == null && maxSeedSeconds == null

    /** Contradictions the editor must show instead of quietly fixing. */
    fun warnings(): List<String> = buildList {
        if (minSeedSeconds != null && maxSeedSeconds != null && minSeedSeconds > maxSeedSeconds)
            add(tr("seeding.seeding_rules.the_minimum_seeding_time_is_longer_than",
                "The minimum seeding time is longer than the maximum; the minimum wins."))
        if (combine == Combine.ALL && ratioGoal != null && maxSeedSeconds == null && minSeedSeconds == null)
            add(tr("seeding.seeding_rules.with_a_single_condition_all_conditions_and",
                "With a single condition, \"all conditions\" and \"any condition\" behave the same."))
    }

    fun describe(reassure: Boolean = true): String {
        val stops = buildList {
            ratioGoal?.let { add(tr("seeding.seeding_rules.ratio",
                "ratio {toPlainString}",
                it.setScale(2, RoundingMode.HALF_UP).toPlainString())) }
            maxSeedSeconds?.let { add(duration(it)) }
        }
        val stop = when {
            stops.isEmpty() -> tr("seeding.seeding_rules.seeds_without_a_ratio_or_time_limit", "Seeds without a ratio or time limit")
            stops.size == 1 -> tr("seeding.seeding_rules.stops_seeding_at", "Stops seeding at {stops}", stops[0])
            combine == Combine.ANY -> tr("seeding.seeding_rules.stops_seeding_at_whichever_comes_first",
                "Stops seeding at {stops}, whichever comes first",
                joinedWithOr(stops))
            else -> tr("seeding.seeding_rules.stops_seeding_once_both_are_reached",
                "Stops seeding once both {stops} are reached",
                joinedWithAnd(stops))
        }
        val minimum = minSeedSeconds?.let { tr("seeding.seeding_rules.after_at_least", " after at least {value}", duration(it)) }.orEmpty()
        val cap = uploadLimit?.let { tr("seeding.seeding_rules.uploads_at_most_per_transfer",
            "; uploads at most {describe} per transfer",
            it.describe()) } ?: tr("seeding.seeding_rules.no_upload_limit",
            "; no upload limit")
        return if (reassure) tr("seeding.seeding_rules.stopping_never_removes_the_transfer_or_deletes",
            "{stop}{minimum}{cap}. Stopping never removes the transfer or deletes files.",
            stop, minimum, cap) else "$stop$minimum$cap."
    }

    private fun duration(seconds: Long): String = when {
        seconds % 86_400 == 0L -> "${seconds / 86_400} day" + if (seconds / 86_400 == 1L) "" else "s"
        seconds % 3_600 == 0L -> tr("common.hour", "{seconds} hour{seconds, plural, one {} other {s}}", seconds / 3_600)
        else -> "${seconds / 60} min"
    }
}

/** Exact tracker host matching on whole DNS labels; never substrings, names or titles. */
object TrackerHosts {
    private val schemes = setOf("http", "https", "udp")

    /** Host of a tracker URL, lower-cased; null for credentials, opaque or unparsable input. Never keeps paths or passkeys. */
    fun host(url: String): String? = try {
        val uri = URI(url.trim())
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme !in schemes || uri.rawUserInfo != null || uri.host.isNullOrBlank()) null
        else uri.host.lowercase(Locale.ROOT).trimEnd('.')
    } catch (_: Exception) { null }

    fun matches(host: String, domain: String): Boolean {
        val d = domain.lowercase(Locale.ROOT).trim().trimEnd('.')
        if (d.isEmpty()) return false
        val offset = host.length - d.length
        return (offset == 0 && host == d) ||
            (offset > 0 && host[offset - 1] == '.' && host.regionMatches(offset, d, 0, d.length))
    }

    internal fun observed(urls: List<String>?): Set<String>? = urls?.mapNotNullTo(LinkedHashSet(), ::host)
}

data class SeedingRule(
    /** Stable identity; never derived from the editable name. */
    val id: String,
    val name: String,
    /** True once the user edited the name; condition changes then never overwrite it. */
    val nameIsCustom: Boolean,
    /** Tracker domains, matched on whole labels. Empty: matches nothing (use the default instead). */
    val trackerDomains: Set<String>,
    /** Null: any; true/false: only private/public torrents. */
    val privateOnly: Boolean? = null,
    val policy: SeedingPolicy,
    /** Immutable environment IDs this rule applies to. */
    val environments: Set<String>,
    /** Also apply to environments added after [knownEnvironments] was recorded. Off unless chosen. */
    val includeFutureEnvironments: Boolean = false,
    val knownEnvironments: Set<String> = environments
) {
    fun appliesTo(environment: String) = environment in environments ||
        (includeFutureEnvironments && environment !in knownEnvironments)

    /** An edited rule retains its precedence. A new rule follows the existing saved rules. */
    internal fun inSavedOrder(saved: List<SeedingRule>): List<SeedingRule> {
        val index = saved.indexOfFirst { it.id == id }
        return if (index < 0) saved + this else saved.toMutableList().apply { this[index] = this@SeedingRule }
    }

    /** Recompute the suggested name unless the user has made it their own. */
    fun withConditions(domains: Set<String>, policy: SeedingPolicy): SeedingRule =
        copy(trackerDomains = domains, policy = policy,
            name = if (nameIsCustom) name else suggestedName(domains, policy))

    companion object {
        fun suggestedName(domains: Set<String>, policy: SeedingPolicy): String {
            val who = when {
                domains.isEmpty() -> tr("seeding.seeding_rules.matching_trackers", "Matching trackers")
                domains.size == 1 -> domains.first().substringBeforeLast('.').substringAfterLast('.')
                    .replaceFirstChar { it.titlecase(Locale.ROOT) }
                else -> tr("seeding.seeding_rules.trackers", "{domainsCount} trackers", domains.size)
            }
            val what = buildList {
                if (policy.seedsForever) add(tr("seeding.seeding_rules.seed_forever", "Seed forever"))
                policy.ratioGoal?.let { add(tr("seeding.seeding_rules.ratio_2",
                    "Ratio {toPlainString}",
                    it.setScale(2, RoundingMode.HALF_UP).toPlainString())) }
                policy.maxSeedSeconds?.let { add("${it / 86_400}d max") }
                policy.uploadLimit?.let { add(BigDecimal(it.bytesPerSecond).divide(it.unit.bytes, 3, RoundingMode.HALF_UP)
                    .stripTrailingZeros().toPlainString() + " " + it.unit.label) }
            }
            return (listOf(who) + what).joinToString(" · ")
        }
    }
}

/** What Chunks knows about one transfer when choosing its policy. Tracker URLs stay in memory only. */
data class TransferFacts(
    val environment: String,
    /** Null: metadata not known yet (for example a magnet still fetching). */
    val trackerUrls: List<String>?,
    val isPrivate: Boolean?,
    /** A manual per-transfer choice; it survives rematching. */
    val overrideRuleId: String? = null
)

data class SeedingResolution(
    val policy: SeedingPolicy,
    val source: Source,
    val ruleId: String?,
    /** Plain reasons for "Why this rule?", without URLs or passkeys. */
    val reasons: List<String>,
    /** Other rules that also matched at the same precedence, flagged for review. */
    val conflicts: List<String> = emptyList()
) {
    enum class Source { OVERRIDE, RULE, DEFAULT, PENDING }
}

object SeedingRuleEngine {
    /**
     * Manual override > first matching rule in saved order > environment default.
     * Missing tracker metadata is PENDING with the default as a disclosed fallback.
     */
    fun resolve(facts: TransferFacts, rules: List<SeedingRule>, default: SeedingPolicy): SeedingResolution {
        val usable = rules.filter { it.appliesTo(facts.environment) }
        facts.overrideRuleId?.let { id ->
            usable.firstOrNull { it.id == id }?.let {
                return SeedingResolution(it.policy, SeedingResolution.Source.OVERRIDE, it.id,
                    listOf(tr("seeding.seeding_rules.chosen_for_this_transfer", "Chosen for this transfer: {name}", it.name)))
            }
        }
        return resolveTrackerRules(TrackerHosts.observed(facts.trackerUrls), facts.isPrivate, usable, default)
    }

    internal sealed interface TrackerChoice {
        data object PendingTrackers : TrackerChoice
        data object PendingPrivacy : TrackerChoice
        data object Default : TrackerChoice
        data class Match(val index: Int, val host: String) : TrackerChoice
    }

    private fun observedHost(hosts: Set<String>, rule: SeedingRule): String? =
        hosts.firstOrNull { host -> rule.trackerDomains.any { TrackerHosts.matches(host, it) } }

    /** One precedence rule for enforcement, count-only previews and reviewed application plans. */
    internal fun selectTrackerRule(
        hosts: Set<String>?, privateTorrent: Boolean?, applicable: List<SeedingRule>
    ): TrackerChoice {
        if (hosts == null) return TrackerChoice.PendingTrackers
        for ((index, rule) in applicable.withIndex()) {
            val requiredPrivacy = rule.privateOnly
            if (requiredPrivacy != null && privateTorrent != null && requiredPrivacy != privateTorrent) continue
            val hit = observedHost(hosts, rule) ?: continue
            // An unknown earlier matching rule cannot let a later known rule win.
            if (requiredPrivacy != null && privateTorrent == null) return TrackerChoice.PendingPrivacy
            return TrackerChoice.Match(index, hit)
        }
        return TrackerChoice.Default
    }

    /** Build disclosures only where callers need the matched rule's actual policy and conflicts. */
    internal fun explainTrackerMatch(
        hosts: Set<String>, privateTorrent: Boolean?, applicable: List<SeedingRule>, match: TrackerChoice.Match
    ): SeedingResolution {
        val winner = applicable[match.index]
        val conflicts = buildList {
            for (index in match.index + 1 until applicable.size) {
                val rule = applicable[index]
                if (rule.policy != winner.policy && (rule.privateOnly == null || rule.privateOnly == privateTorrent) &&
                    observedHost(hosts, rule) != null) add(rule.name)
            }
        }
        return SeedingResolution(winner.policy, SeedingResolution.Source.RULE, winner.id,
            listOf(tr("seeding.seeding_rules.tracker_host_matches", "Tracker host {host} matches {winnerName}", match.host, winner.name)), conflicts)
    }

    private fun resolveTrackerRules(
        hosts: Set<String>?, privateTorrent: Boolean?, applicable: List<SeedingRule>, default: SeedingPolicy
    ): SeedingResolution = when (val choice = selectTrackerRule(hosts, privateTorrent, applicable)) {
        TrackerChoice.PendingTrackers -> SeedingResolution(default, SeedingResolution.Source.PENDING, null,
            listOf(tr("seeding.seeding_rules.tracker_details_are_not_known_yet_the",
                "Tracker details are not known yet; the default applies until they are.")))
        TrackerChoice.PendingPrivacy -> SeedingResolution(default, SeedingResolution.Source.PENDING, null,
            listOf(tr("seeding.seeding_rules.the_private_public_torrent_flag_is_not",
                "The private/public torrent flag is not verified yet; a matching tracker rule needs it. No seeding rule was selected.")))
        TrackerChoice.Default -> SeedingResolution(default, SeedingResolution.Source.DEFAULT, null,
            listOf(if (requireNotNull(hosts).isEmpty()) tr("seeding.seeding_rules.no_tracker_so_no_rule_matched_the",
                "No tracker, so no rule matched; the default applies.")
                else tr("seeding.seeding_rules.no_rule_matched_tracker_host_s_the",
                    "No rule matched {hostsCount} tracker host(s); the default applies.",
                    hosts.size)))
        is TrackerChoice.Match -> explainTrackerMatch(requireNotNull(hosts), privateTorrent, applicable, choice)
    }

}

/** Tiny local formatter so this package needs nothing from the UI layer. */
private object Units {
    fun bytes(value: Long): String = when {
        value >= 1024 * 1024 -> BigDecimal(value).divide(BigDecimal(1024 * 1024), 1, RoundingMode.HALF_UP).toPlainString() + " MiB"
        value >= 1024 -> BigDecimal(value).divide(BigDecimal(1024), 1, RoundingMode.HALF_UP).toPlainString() + " KiB"
        else -> "$value B"
    }
}
