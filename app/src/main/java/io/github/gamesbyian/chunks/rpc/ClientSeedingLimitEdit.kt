package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import java.math.BigDecimal

/**
 * Client-wide limits after which the client itself acts on seeding transfers. Each limit is null
 * where the client has none. [action] is what the CLIENT does when a limit is reached; Chunks
 * reads it but never changes it here.
 */
internal data class NativeSeedingLimits(
    val ratio: Ratio?,
    val seedingMinutes: Minutes?,
    val idleMinutes: Minutes?,
    val action: SeedLimitAction,
    val storesDisabledLimits: Boolean = false
) {
    /** The ratio keeps its exact native decimal, so readback never rounds into a false confirmation. */
    data class Ratio(val enabled: Boolean, val value: BigDecimal)
    data class Minutes(val enabled: Boolean, val minutes: Long)
}

/** What the client does to a transfer that reaches a limit. */
internal enum class SeedLimitAction {
    STOP, SUPER_SEED, REMOVE_JOB, REMOVE_JOB_AND_DATA, UNKNOWN;

    /** Reaching a limit removes the job (and perhaps its files): Chunks must not tighten one. */
    val removes: Boolean get() = this == REMOVE_JOB || this == REMOVE_JOB_AND_DATA || this == UNKNOWN
}

internal enum class SeedingLimitField { RATIO, SEEDING_TIME, IDLE_TIME }

internal sealed interface SeedingLimitTarget {
    val keepOff: Boolean get() = false
    data object Off : SeedingLimitTarget
    data class Ratio(val value: BigDecimal, override val keepOff: Boolean = false) : SeedingLimitTarget
    data class Minutes(val minutes: Long, override val keepOff: Boolean = false) : SeedingLimitTarget
}

/** Client-wide seeding-limit edits through the shared [ClientSettingEdit] workflow. */
internal class ClientSeedingLimitEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeSeedingLimits, SeedingLimitField, SeedingLimitTarget> {
        override suspend fun read() = client.nativeSeedingLimits()
        override suspend fun write(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) =
            client.setNativeSeedingLimit(reviewed, field, target)
        override fun representable(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) =
            Companion.satisfies(observed, field, target)
        override fun unchangedExcept(reviewed: NativeSeedingLimits, observed: NativeSeedingLimits, field: SeedingLimitField) =
            Companion.unchangedExcept(reviewed, observed, field)
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_SEEDING) { client.actionEnvironment })

    suspend fun apply(
        reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget
    ): SettingEditOutcome<NativeSeedingLimits> = edit.apply(reviewed, field, target)

    companion object {
        val MAX_RATIO: BigDecimal = BigDecimal("1000")
        const val MAX_MINUTES = 525_600L // one year

        /**
         * MF31 "Try a change": the observation this edit would produce if the client applied exactly
         * [target]. A pure projection for preview only; never evidence that anything was applied.
         */
        fun simulate(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget): NativeSeedingLimits =
            when (field) {
                SeedingLimitField.RATIO -> reviewed.ratio?.let { current ->
                    reviewed.copy(ratio = when (target) {
                        SeedingLimitTarget.Off -> current.copy(enabled = false)
                        is SeedingLimitTarget.Ratio -> NativeSeedingLimits.Ratio(!target.keepOff, target.value)
                        is SeedingLimitTarget.Minutes -> current
                    })
                } ?: reviewed
                SeedingLimitField.SEEDING_TIME, SeedingLimitField.IDLE_TIME -> {
                    val current = if (field == SeedingLimitField.SEEDING_TIME) reviewed.seedingMinutes else reviewed.idleMinutes
                    val next = current?.let {
                        when (target) {
                            SeedingLimitTarget.Off -> it.copy(enabled = false)
                            is SeedingLimitTarget.Minutes -> NativeSeedingLimits.Minutes(!target.keepOff, target.minutes)
                            is SeedingLimitTarget.Ratio -> it
                        }
                    }
                    if (field == SeedingLimitField.SEEDING_TIME) reviewed.copy(seedingMinutes = next) else reviewed.copy(idleMinutes = next)
                }
            }

        fun present(limits: NativeSeedingLimits, field: SeedingLimitField): Boolean = when (field) {
            SeedingLimitField.RATIO -> limits.ratio != null
            SeedingLimitField.SEEDING_TIME -> limits.seedingMinutes != null
            SeedingLimitField.IDLE_TIME -> limits.idleMinutes != null
        }

        fun representable(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget): String? {
            if (!present(reviewed, field)) return "This client has no such seeding limit"
            if (target == SeedingLimitTarget.Off) return null // Loosening never makes the client act sooner.
            if (reviewed.action.removes)
                return "This client removes transfers that reach a seeding limit. Change that action in the client first"
            if (target.keepOff && (!reviewed.storesDisabledLimits ||
                    field == SeedingLimitField.SEEDING_TIME || !satisfies(reviewed, field, SeedingLimitTarget.Off)))
                return "Review an inactive limit on a client that stores it separately"
            return when (target) {
                is SeedingLimitTarget.Ratio -> when {
                    field != SeedingLimitField.RATIO -> "Choose a ratio for the ratio limit"
                    target.value.signum() <= 0 || target.value > MAX_RATIO || target.value.stripTrailingZeros().scale() > 2 ->
                        "Choose a ratio above 0 and up to $MAX_RATIO, with at most two decimals"
                    else -> null
                }
                is SeedingLimitTarget.Minutes -> when {
                    field == SeedingLimitField.RATIO -> "Choose minutes for a time limit"
                    target.minutes !in 1..MAX_MINUTES -> "Choose between 1 and $MAX_MINUTES minutes"
                    else -> null
                }
                SeedingLimitTarget.Off -> null
            }
        }

        fun satisfies(observed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget): Boolean {
            val enabled: Boolean
            val matches: Boolean
            when (field) {
                SeedingLimitField.RATIO -> {
                    val ratio = observed.ratio ?: return false
                    enabled = ratio.enabled
                    matches = (target as? SeedingLimitTarget.Ratio)?.value?.compareTo(ratio.value) == 0
                }
                SeedingLimitField.SEEDING_TIME, SeedingLimitField.IDLE_TIME -> {
                    val minutes = (if (field == SeedingLimitField.SEEDING_TIME) observed.seedingMinutes
                        else observed.idleMinutes) ?: return false
                    enabled = minutes.enabled
                    matches = (target as? SeedingLimitTarget.Minutes)?.minutes == minutes.minutes
                }
            }
            return if (target == SeedingLimitTarget.Off) !enabled else enabled != target.keepOff && matches
        }

        fun unchangedExcept(reviewed: NativeSeedingLimits, observed: NativeSeedingLimits, field: SeedingLimitField): Boolean {
            fun sameRatio(a: NativeSeedingLimits.Ratio?, b: NativeSeedingLimits.Ratio?) =
                (a == null && b == null) || (a != null && b != null && a.enabled == b.enabled && a.value.compareTo(b.value) == 0)
            return observed.action == reviewed.action && observed.storesDisabledLimits == reviewed.storesDisabledLimits &&
                (field == SeedingLimitField.RATIO || sameRatio(observed.ratio, reviewed.ratio)) &&
                ((observed.ratio == null) == (reviewed.ratio == null)) &&
                (field == SeedingLimitField.SEEDING_TIME || observed.seedingMinutes == reviewed.seedingMinutes) &&
                ((observed.seedingMinutes == null) == (reviewed.seedingMinutes == null)) &&
                (field == SeedingLimitField.IDLE_TIME || observed.idleMinutes == reviewed.idleMinutes) &&
                ((observed.idleMinutes == null) == (reviewed.idleMinutes == null))
        }
    }
}
