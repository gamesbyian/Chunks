package io.github.gamesbyian.chunks.seeding

import java.math.BigDecimal
import java.math.RoundingMode
import io.github.gamesbyian.chunks.l10n.tr

/** Engine counters for one transfer; all-time values carried across restarts by the engine. */
data class SeedingObservation(
    val uploadedBytes: Long,
    val downloadedBytes: Long,
    /**
     * Time spent seeding as reported by the engine, in seconds. Null when the
     * engine keeps no such counter (rTorrent: d.timestamp.finished is the
     * completion instant, not accumulated seed time). A time condition can
     * then never be judged, so it never stops a transfer.
     */
    val seedingSeconds: Long?,
    val seeding: Boolean
)

/**
 * Decides whether a policy says "stop sharing now" for one transfer. Stopping
 * means pausing the job only; this never removes a transfer or deletes data.
 * A ratio needs a real denominator: with nothing downloaded here (a seeded
 * copy, an imported complete file) the ratio is not meaningful and never
 * triggers a stop by itself.
 */
object SeedingEnforcement {
    sealed class Decision {
        object KeepSeeding : Decision()
        data class Stop(val reason: String) : Decision()
        /** The policy cannot be judged from these counters; nothing should change. */
        data class CannotJudge(val reason: String) : Decision()
    }

    private enum class Condition { DISABLED, UNKNOWN, BELOW_LIMIT, AT_LIMIT }

    fun decide(policy: SeedingPolicy, o: SeedingObservation): Decision {
        if (!o.seeding || policy.seedsForever) return Decision.KeepSeeding
        if (o.uploadedBytes < 0 || o.downloadedBytes < 0 || (o.seedingSeconds ?: 0) < 0)
            return Decision.CannotJudge(tr("seeding.seeding_enforcement.the_engine_reported_invalid_counters",
                "The engine reported invalid counters."))
        if (policy.minSeedSeconds != null) {
            val seconds = o.seedingSeconds ?: return Decision.CannotJudge(
                tr("seeding.seeding_enforcement.this_client_doesnt_report_seeding_time_so",
                    "This client doesn't report seeding time, so the minimum seeding time can't be checked; seeding continues."))
            if (seconds < policy.minSeedSeconds) return Decision.KeepSeeding
        }

        val goal = policy.ratioGoal
        // Compare exact integer counters. Rounding is only for a reached goal's receipt.
        val ratio = when {
            goal == null -> Condition.DISABLED
            o.downloadedBytes == 0L -> Condition.UNKNOWN
            BigDecimal.valueOf(o.uploadedBytes) >= goal.multiply(BigDecimal.valueOf(o.downloadedBytes)) ->
                Condition.AT_LIMIT
            else -> Condition.BELOW_LIMIT
        }
        val time = when {
            policy.maxSeedSeconds == null -> Condition.DISABLED
            o.seedingSeconds == null -> Condition.UNKNOWN
            o.seedingSeconds >= policy.maxSeedSeconds -> Condition.AT_LIMIT
            else -> Condition.BELOW_LIMIT
        }
        val ratioMet = ratio == Condition.AT_LIMIT
        val timeMet = time == Condition.AT_LIMIT
        val ratioUnknown = ratio == Condition.UNKNOWN
        val timeUnknown = time == Condition.UNKNOWN

        when (policy.combine) {
            SeedingPolicy.Combine.ANY -> if (!ratioMet && !timeMet) {
                if (ratio == Condition.BELOW_LIMIT || time == Condition.BELOW_LIMIT) return Decision.KeepSeeding
                return cannotJudge(ratioUnknown, timeUnknown)
            }
            SeedingPolicy.Combine.ALL -> {
                if (ratioUnknown || timeUnknown) return cannotJudge(ratioUnknown, timeUnknown)
                if (ratio == Condition.BELOW_LIMIT || time == Condition.BELOW_LIMIT) return Decision.KeepSeeding
            }
        }
        val reason = if (ratioMet && goal != null) {
            val scale = maxOf(2, goal.scale())
            val current = BigDecimal.valueOf(o.uploadedBytes)
                .divide(BigDecimal.valueOf(o.downloadedBytes), scale, RoundingMode.DOWN)
            val reached = tr("seeding.seeding_enforcement.ratio_reached_the_goal_of",
                "Ratio {toPlainString} reached the goal of {toPlainString2}",
                current.toPlainString(), goal.setScale(scale).toPlainString())
            if (timeMet) tr("seeding.seeding_enforcement.and_seeded_for_the_maximum_time",
                "{reached} and seeded for the maximum time.",
                reached) else "$reached."
        } else tr("seeding.seeding_enforcement.seeded_for_the_maximum_time", "Seeded for the maximum time.")
        return Decision.Stop(reason)
    }

    private fun cannotJudge(ratioUnknown: Boolean, timeUnknown: Boolean): Decision.CannotJudge =
        Decision.CannotJudge(when {
            ratioUnknown && timeUnknown ->
                tr("seeding.seeding_enforcement.neither_the_ratio_goal_nor_the_seeding",
                    "Neither the ratio goal nor the seeding time can be measured here; seeding continues.")
            ratioUnknown ->
                tr("seeding.seeding_enforcement.nothing_was_downloaded_here_so_a_ratio",
                    "Nothing was downloaded here, so a ratio goal can't be measured; seeding continues.")
            else ->
                tr("seeding.seeding_enforcement.this_client_doesnt_report_seeding_time_so_2",
                    "This client doesn't report seeding time, so the time limit can't be checked; seeding continues.")
        })
}
