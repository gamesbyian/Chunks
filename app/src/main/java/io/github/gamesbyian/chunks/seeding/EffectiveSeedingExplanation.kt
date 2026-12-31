package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import java.math.BigDecimal
import java.math.RoundingMode
import io.github.gamesbyian.chunks.l10n.tr

/**
 * MF31 slice ([EFFECTIVE-POLICY-EXPLANATIONS]): which limits actually govern one transfer when Chunks'
 * resolved seeding policy meets the remote client's OWN client-wide limits. A pure, deterministic read:
 * no network, no mutation, and never evidence that an engine applied anything.
 *
 * Composition: stop conditions act as "whichever is reached first" across Chunks and the client;
 * a per-transfer upload cap and a client-wide cap are independent ceilings (a lower client-wide cap
 * is a deliberate global throttle, reported, not an error); a client action that removes transfers at
 * its limit is an unsafe seeding reduction.
 */
internal object EffectiveSeedingExplanation {
    enum class Field { RATIO_STOP, TIME_STOP, IDLE_STOP, UPLOAD_CAP }

    enum class Source { CHUNKS_OVERRIDE, CHUNKS_RULE, CHUNKS_DEFAULT, CHUNKS_PENDING, CLIENT_LIMIT, NONE }

    /** Stable conflict types from the MF31 contract that this slice can establish. */
    enum class Conflict { PRIORITY_TIE, INCOMPATIBLE_STOP_CONDITIONS, GLOBAL_CAP_INTERACTION, UNSAFE_SEEDING_REDUCTION, MISSING_METADATA }

    data class Line(val field: Field, val source: Source, val text: String)
    data class Finding(val conflict: Conflict, val text: String)
    data class Explanation(val lines: List<Line>, val findings: List<Finding>)

    /**
     * [client] names the remote client for display. [limits] and [bandwidth] are the client's
     * observed native settings, or null when unread or unsupported (then only Chunks' side is shown).
     */
    fun explain(
        resolution: SeedingResolution, client: String, limits: NativeSeedingLimits?, bandwidth: NativeBandwidth?
    ): Explanation {
        val policy = resolution.policy
        val chunks = when (resolution.source) {
            SeedingResolution.Source.OVERRIDE -> Source.CHUNKS_OVERRIDE
            SeedingResolution.Source.RULE -> Source.CHUNKS_RULE
            SeedingResolution.Source.DEFAULT -> Source.CHUNKS_DEFAULT
            SeedingResolution.Source.PENDING -> Source.CHUNKS_PENDING
        }
        val lines = mutableListOf<Line>()
        val findings = mutableListOf<Finding>()
        if (resolution.source == SeedingResolution.Source.PENDING)
            findings += Finding(Conflict.MISSING_METADATA, tr("seeding.effective_seeding_explanation.chunks_applies_its_default_until_this_transfers",
                "Chunks applies its default until this transfer's details are known."))
        // Rules have no numeric priority: every match ties, and saved order decides. Only matches whose
        // limits differ are recorded, so the winner's values are what Chunks applies.
        if (resolution.source == SeedingResolution.Source.RULE && resolution.conflicts.isNotEmpty())
            findings += Finding(Conflict.PRIORITY_TIE, tr("seeding.effective_seeding_explanation.the_rule_earlier_in_your_saved_order",
                "{detail} The rule earlier in your saved order applies; reorder your rules to change which one wins.",
                (if (resolution.conflicts.size == 1)
                tr("seeding.effective_seeding_explanation.rule_also_matched_with_different_limits",
                    "Rule {single} also matched with different limits.",
                    resolution.conflicts.single()) else
                tr("seeding.effective_seeding_explanation.rules_also_matched_with_different_limits",
                    "Rules {conflicts} also matched with different limits.",
                    resolution.conflicts.joinToString()))))

        // Ratio: whichever enabled stop is reached first.
        val chunksRatio = policy.ratioGoal
        val clientRatio = limits?.ratio?.takeIf { it.enabled && it.value.signum() > 0 }?.value
        when {
            chunksRatio == null && clientRatio == null -> lines += Line(Field.RATIO_STOP, Source.NONE, tr("seeding.effective_seeding_explanation.no_ratio_stop",
                "No ratio stop"))
            clientRatio == null -> lines += Line(Field.RATIO_STOP, chunks, tr("seeding.effective_seeding_explanation.stops_at_ratio_chunks",
                "Stops at ratio {ratio} (Chunks)",
                ratio(chunksRatio!!)))
            chunksRatio == null || clientRatio < chunksRatio -> {
                lines += Line(Field.RATIO_STOP, Source.CLIENT_LIMIT, tr("seeding.effective_seeding_explanation.at_ratio",
                    "{client} {actionPhrase} at ratio {ratio}",
                    client, actionPhrase(limits!!.action), ratio(clientRatio)))
                if (chunksRatio != null) findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                    tr("seeding.effective_seeding_explanation.stops_at_ratio_before_the_chunks_goal",
                        "{client} stops at ratio {ratio}, before the Chunks goal of {ratio2}.",
                        client, ratio(clientRatio), ratio(chunksRatio)))
                else if (policy.seedsForever) findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                    tr("seeding.effective_seeding_explanation.chunks_seeds_this_transfer_without_a_ratio",
                        "Chunks seeds this transfer without a ratio limit, but {client} stops it at ratio {ratio}.",
                        client, ratio(clientRatio)))
            }
            else -> lines += Line(Field.RATIO_STOP, chunks, tr("seeding.effective_seeding_explanation.stops_at_ratio_chunks_s_own_limit",
                "Stops at ratio {ratio} (Chunks; {client}'s own limit is {ratio2})",
                ratio(chunksRatio), client, ratio(clientRatio)))
        }

        // Seeding time: the client's total-time limit against Chunks' maximum and minimum.
        val clientMinutes = limits?.seedingMinutes?.takeIf { it.enabled && it.minutes > 0 }?.minutes
        val chunksMax = policy.maxSeedSeconds
        when {
            chunksMax == null && clientMinutes == null -> lines += Line(Field.TIME_STOP, Source.NONE, tr("seeding.effective_seeding_explanation.no_seeding_time_stop",
                "No seeding-time stop"))
            clientMinutes == null -> lines += Line(Field.TIME_STOP, chunks, tr("seeding.effective_seeding_explanation.stops_after_chunks",
                "Stops after {chunksMax} (Chunks)",
                duration(chunksMax!!)))
            chunksMax == null || clientMinutes * 60 < chunksMax -> {
                lines += Line(Field.TIME_STOP, Source.CLIENT_LIMIT,
                    tr("seeding.effective_seeding_explanation.after_of_seeding",
                        "{client} {actionPhrase} after {clientMinutes} of seeding",
                        client, actionPhrase(limits!!.action), duration(clientMinutes * 60)))
                if (chunksMax != null) findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                    tr("seeding.effective_seeding_explanation.stops_after_before_the_chunks_limit_of",
                        "{client} stops after {clientMinutes}, before the Chunks limit of {chunksMax}.",
                        client, duration(clientMinutes * 60), duration(chunksMax)))
            }
            else -> lines += Line(Field.TIME_STOP, chunks, tr("seeding.effective_seeding_explanation.stops_after_chunks",
                "Stops after {chunksMax} (Chunks)",
                duration(chunksMax)))
        }
        val chunksMin = policy.minSeedSeconds
        val earliestClientSeconds = listOfNotNull(clientMinutes?.times(60),
            limits?.idleMinutes?.takeIf { it.enabled && it.minutes > 0 }?.minutes?.times(60)).minOrNull()
        if (chunksMin != null && earliestClientSeconds != null && earliestClientSeconds < chunksMin)
            findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                tr("seeding.effective_seeding_explanation.may_stop_this_transfer_after_before_the",
                    "{client} may stop this transfer after {earliestClientSeconds}, before the Chunks minimum of {chunksMin}.",
                    client, duration(earliestClientSeconds), duration(chunksMin)))

        // Idle: only the client has it; it can stop a seeding transfer that is not uploading.
        limits?.idleMinutes?.takeIf { it.enabled && it.minutes > 0 }?.let {
            lines += Line(Field.IDLE_STOP, Source.CLIENT_LIMIT,
                tr("seeding.effective_seeding_explanation.after_without_activity",
                    "{client} {actionPhrase} after {minutes} without activity",
                    client, actionPhrase(limits.action), duration(it.minutes * 60)))
        }

        // Upload: per-transfer (Chunks) and client-wide (the client's active mode) are separate ceilings.
        val perTransfer = policy.uploadLimit?.bytesPerSecond
        val clientWide = bandwidth?.let { b ->
            val alternate = b.alternate?.takeIf { it.enabled }
            if (alternate != null) alternate.uploadBytesPerSecond.takeIf { it > 0 || !alternate.zeroIsUnlimited }
            else b.upload.takeIf { it.enabled }?.bytesPerSecond
        }
        val clientWideText = clientWide?.let { tr("seeding.effective_seeding_explanation.for_all_transfers_together_alternative_limits_active",
            "{value} for all transfers together{enabled, select, yes { (alternative limits active)} other {}}",
            rate(it), bandwidth.alternate?.enabled == true) }
        lines += when {
            perTransfer == null && clientWide == null -> Line(Field.UPLOAD_CAP, Source.NONE, tr("seeding.effective_seeding_explanation.no_upload_limit",
                "No upload limit"))
            perTransfer == null -> Line(Field.UPLOAD_CAP, Source.CLIENT_LIMIT, tr("seeding.effective_seeding_explanation.caps_uploads_at",
                "{client} caps uploads at {clientWideText}",
                client, clientWideText))
            clientWide == null -> Line(Field.UPLOAD_CAP, chunks, tr("seeding.effective_seeding_explanation.at_most_for_this_transfer_chunks",
                "At most {perTransfer} for this transfer (Chunks)",
                rate(perTransfer)))
            else -> Line(Field.UPLOAD_CAP, chunks, tr("seeding.effective_seeding_explanation.at_most_for_this_transfer_chunks_and",
                "At most {perTransfer} for this transfer (Chunks), and {client} caps {clientWideText}",
                rate(perTransfer), client, clientWideText))
        }
        if (perTransfer != null && clientWide != null && clientWide < perTransfer)
            findings += Finding(Conflict.GLOBAL_CAP_INTERACTION,
                tr("seeding.effective_seeding_explanation.s_client_wide_cap_is_lower_than",
                    "{client}'s client-wide cap ({clientWide}) is lower than this transfer's Chunks cap; the lower one applies.",
                    client, rate(clientWide)))

        // A client that removes transfers at its own limits.
        val clientLimitActive = clientRatio != null || clientMinutes != null ||
            limits?.idleMinutes?.let { it.enabled && it.minutes > 0 } == true
        if (limits != null && clientLimitActive && limits.action.removes)
            findings += Finding(Conflict.UNSAFE_SEEDING_REDUCTION, when (limits.action) {
                SeedLimitAction.REMOVE_JOB_AND_DATA -> tr("seeding.effective_seeding_explanation.at_its_own_limit_removes_the_transfer",
                    "At its own limit, {client} removes the transfer and deletes its files.",
                    client)
                SeedLimitAction.REMOVE_JOB -> tr("seeding.effective_seeding_explanation.at_its_own_limit_removes_the_transfer_2",
                    "At its own limit, {client} removes the transfer (its files are kept).",
                    client)
                else -> tr("seeding.effective_seeding_explanation.at_its_own_limit_takes_an_action",
                    "At its own limit, {client} takes an action Chunks does not recognise.",
                    client)
            })
        return Explanation(lines, findings)
    }

    private fun actionPhrase(action: SeedLimitAction) = when (action) {
        SeedLimitAction.STOP -> tr("common.stops", "stops")
        SeedLimitAction.SUPER_SEED -> tr("common.switches_to_super_seeding", "switches to super-seeding")
        SeedLimitAction.REMOVE_JOB -> tr("seeding.effective_seeding_explanation.removes_it", "removes it")
        SeedLimitAction.REMOVE_JOB_AND_DATA -> tr("seeding.effective_seeding_explanation.removes_it_with_its_files",
            "removes it with its files")
        SeedLimitAction.UNKNOWN -> tr("seeding.effective_seeding_explanation.acts_on_it", "acts on it")
    }

    private fun ratio(value: BigDecimal) = value.setScale(2, RoundingMode.HALF_UP).toPlainString()

    private fun duration(seconds: Long): String = when {
        seconds % 86_400 == 0L -> "${seconds / 86_400} day" + if (seconds / 86_400 == 1L) "" else "s"
        seconds % 3_600 == 0L -> tr("common.hour", "{seconds} hour{seconds, plural, one {} other {s}}", seconds / 3_600)
        else -> "${seconds / 60} min"
    }

    private fun rate(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> BigDecimal(bytes).divide(BigDecimal(1024 * 1024), 1, RoundingMode.HALF_UP).toPlainString() + " MiB/s"
        bytes >= 1024 -> BigDecimal(bytes).divide(BigDecimal(1024), 1, RoundingMode.HALF_UP).toPlainString() + " KiB/s"
        else -> "$bytes B/s"
    }
}
