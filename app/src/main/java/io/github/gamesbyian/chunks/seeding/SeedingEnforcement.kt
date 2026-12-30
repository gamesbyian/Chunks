package io.github.gamesbyian.chunks.seeding

import java.math.BigDecimal
import java.math.RoundingMode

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
            return Decision.CannotJudge("The engine reported invalid counters.")
        if (policy.minSeedSeconds != null) {
            val seconds = o.seedingSeconds ?: return Decision.CannotJudge(
                "This client doesn't report seeding time, so the minimum seeding time can't be checked; seeding continues.")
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
            val reached = "Ratio ${current.toPlainString()} reached the goal of ${goal.setScale(scale).toPlainString()}"
            if (timeMet) "$reached and seeded for the maximum time." else "$reached."
        } else "Seeded for the maximum time."
        return Decision.Stop(reason)
    }

    private fun cannotJudge(ratioUnknown: Boolean, timeUnknown: Boolean): Decision.CannotJudge =
        Decision.CannotJudge(when {
            ratioUnknown && timeUnknown ->
                "Neither the ratio goal nor the seeding time can be measured here; seeding continues."
            ratioUnknown ->
                "Nothing was downloaded here, so a ratio goal can't be measured; seeding continues."
            else ->
                "This client doesn't report seeding time, so the time limit can't be checked; seeding continues."
        })
}
