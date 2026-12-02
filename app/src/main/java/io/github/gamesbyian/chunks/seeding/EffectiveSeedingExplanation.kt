package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import java.math.BigDecimal
import java.math.RoundingMode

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
            findings += Finding(Conflict.MISSING_METADATA, "Chunks applies its default until this transfer's details are known.")
        // Rules have no numeric priority: every match ties, and saved order decides. Only matches whose
        // limits differ are recorded, so the winner's values are what Chunks applies.
        if (resolution.source == SeedingResolution.Source.RULE && resolution.conflicts.isNotEmpty())
            findings += Finding(Conflict.PRIORITY_TIE, (if (resolution.conflicts.size == 1)
                "Rule ${resolution.conflicts.single()} also matched with different limits." else
                "Rules ${resolution.conflicts.joinToString()} also matched with different limits.") +
                " The rule earlier in your saved order applies; reorder your rules to change which one wins.")

        // Ratio: whichever enabled stop is reached first.
        val chunksRatio = policy.ratioGoal
        val clientRatio = limits?.ratio?.takeIf { it.enabled && it.value.signum() > 0 }?.value
        when {
            chunksRatio == null && clientRatio == null -> lines += Line(Field.RATIO_STOP, Source.NONE, "No ratio stop")
            clientRatio == null -> lines += Line(Field.RATIO_STOP, chunks, "Stops at ratio ${ratio(chunksRatio!!)} (Chunks)")
            chunksRatio == null || clientRatio < chunksRatio -> {
                lines += Line(Field.RATIO_STOP, Source.CLIENT_LIMIT, "${client} ${actionPhrase(limits!!.action)} at ratio ${ratio(clientRatio)}")
                if (chunksRatio != null) findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                    "$client stops at ratio ${ratio(clientRatio)}, before the Chunks goal of ${ratio(chunksRatio)}.")
                else if (policy.seedsForever) findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                    "Chunks seeds this transfer without a ratio limit, but $client stops it at ratio ${ratio(clientRatio)}.")
            }
            else -> lines += Line(Field.RATIO_STOP, chunks, "Stops at ratio ${ratio(chunksRatio)} (Chunks; $client's own " +
                "limit is ${ratio(clientRatio)})")
        }

        // Seeding time: the client's total-time limit against Chunks' maximum and minimum.
        val clientMinutes = limits?.seedingMinutes?.takeIf { it.enabled && it.minutes > 0 }?.minutes
        val chunksMax = policy.maxSeedSeconds
        when {
            chunksMax == null && clientMinutes == null -> lines += Line(Field.TIME_STOP, Source.NONE, "No seeding-time stop")
            clientMinutes == null -> lines += Line(Field.TIME_STOP, chunks, "Stops after ${duration(chunksMax!!)} (Chunks)")
            chunksMax == null || clientMinutes * 60 < chunksMax -> {
                lines += Line(Field.TIME_STOP, Source.CLIENT_LIMIT,
                    "$client ${actionPhrase(limits!!.action)} after ${duration(clientMinutes * 60)} of seeding")
                if (chunksMax != null) findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                    "$client stops after ${duration(clientMinutes * 60)}, before the Chunks limit of ${duration(chunksMax)}.")
            }
            else -> lines += Line(Field.TIME_STOP, chunks, "Stops after ${duration(chunksMax)} (Chunks)")
        }
        val chunksMin = policy.minSeedSeconds
        val earliestClientSeconds = listOfNotNull(clientMinutes?.times(60),
            limits?.idleMinutes?.takeIf { it.enabled && it.minutes > 0 }?.minutes?.times(60)).minOrNull()
        if (chunksMin != null && earliestClientSeconds != null && earliestClientSeconds < chunksMin)
            findings += Finding(Conflict.INCOMPATIBLE_STOP_CONDITIONS,
                "$client may stop this transfer after ${duration(earliestClientSeconds)}, before the Chunks minimum of ${duration(chunksMin)}.")

        // Idle: only the client has it; it can stop a seeding transfer that is not uploading.
        limits?.idleMinutes?.takeIf { it.enabled && it.minutes > 0 }?.let {
            lines += Line(Field.IDLE_STOP, Source.CLIENT_LIMIT,
                "$client ${actionPhrase(limits.action)} after ${duration(it.minutes * 60)} without activity")
        }

        // Upload: per-transfer (Chunks) and client-wide (the client's active mode) are separate ceilings.
        val perTransfer = policy.uploadLimit?.bytesPerSecond
        val clientWide = bandwidth?.let { b ->
            val alternate = b.alternate?.takeIf { it.enabled }
            if (alternate != null) alternate.uploadBytesPerSecond.takeIf { it > 0 || !alternate.zeroIsUnlimited }
            else b.upload.takeIf { it.enabled }?.bytesPerSecond
        }
        val clientWideText = clientWide?.let { "${rate(it)} for all transfers together" +
            if (bandwidth.alternate?.enabled == true) " (alternative limits active)" else "" }
        lines += when {
            perTransfer == null && clientWide == null -> Line(Field.UPLOAD_CAP, Source.NONE, "No upload limit")
            perTransfer == null -> Line(Field.UPLOAD_CAP, Source.CLIENT_LIMIT, "$client caps uploads at $clientWideText")
            clientWide == null -> Line(Field.UPLOAD_CAP, chunks, "At most ${rate(perTransfer)} for this transfer (Chunks)")
            else -> Line(Field.UPLOAD_CAP, chunks, "At most ${rate(perTransfer)} for this transfer (Chunks), and " +
                "$client caps $clientWideText")
        }
        if (perTransfer != null && clientWide != null && clientWide < perTransfer)
            findings += Finding(Conflict.GLOBAL_CAP_INTERACTION,
                "$client's client-wide cap (${rate(clientWide)}) is lower than this transfer's Chunks cap; the lower one applies.")

        // A client that removes transfers at its own limits.
        val clientLimitActive = clientRatio != null || clientMinutes != null ||
            limits?.idleMinutes?.let { it.enabled && it.minutes > 0 } == true
        if (limits != null && clientLimitActive && limits.action.removes)
            findings += Finding(Conflict.UNSAFE_SEEDING_REDUCTION, when (limits.action) {
                SeedLimitAction.REMOVE_JOB_AND_DATA -> "At its own limit, $client removes the transfer and deletes its files."
                SeedLimitAction.REMOVE_JOB -> "At its own limit, $client removes the transfer (its files are kept)."
                else -> "At its own limit, $client takes an action Chunks does not recognise."
            })
        return Explanation(lines, findings)
    }

    private fun actionPhrase(action: SeedLimitAction) = when (action) {
        SeedLimitAction.STOP -> "stops"
        SeedLimitAction.SUPER_SEED -> "switches to super-seeding"
        SeedLimitAction.REMOVE_JOB -> "removes it"
        SeedLimitAction.REMOVE_JOB_AND_DATA -> "removes it with its files"
        SeedLimitAction.UNKNOWN -> "acts on it"
    }

    private fun ratio(value: BigDecimal) = value.setScale(2, RoundingMode.HALF_UP).toPlainString()

    private fun duration(seconds: Long): String = when {
        seconds % 86_400 == 0L -> "${seconds / 86_400} day" + if (seconds / 86_400 == 1L) "" else "s"
        seconds % 3_600 == 0L -> "${seconds / 3_600} hour" + if (seconds / 3_600 == 1L) "" else "s"
        else -> "${seconds / 60} min"
    }

    private fun rate(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> BigDecimal(bytes).divide(BigDecimal(1024 * 1024), 1, RoundingMode.HALF_UP).toPlainString() + " MiB/s"
        bytes >= 1024 -> BigDecimal(bytes).divide(BigDecimal(1024), 1, RoundingMode.HALF_UP).toPlainString() + " KiB/s"
        else -> "$bytes B/s"
    }
}
