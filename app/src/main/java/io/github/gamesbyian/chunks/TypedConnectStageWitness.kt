package io.github.gamesbyian.chunks

import android.content.Context
import android.content.pm.ApplicationInfo

/**
 * Debug-only, process-local observation of the existing typed Connect owner.
 * It cannot change authority, publish credentials or initiate a connection.
 * Only fixed milestones and the most recent attempt are retained. An old or
 * ambiguous callback cannot be mistaken for the test's sole Connect.
 */
internal object TypedConnectStageWitness {
    enum class Phase(val label: String) {
        CALLBACK("callback"), CALLBACK_REFUSED("callback-refused"), ACCEPTED("accepted"),
        QUEUE_SETTLED("queue-settled"), VERIFYING("verifying"), VERIFIED("verified"),
        SAVING("saving"), SAVE_ACCEPTED("save-accepted"), SAVE_REFUSED("save-refused"),
        SAVE_NOT_REQUESTED("save-not-requested"), SAVED_PUBLISHED("saved-published"),
        TRANSIENT_PUBLISHED("transient-published"), INVENTORY_HANDOFF("inventory-handoff"),
        SUPERSEDED("superseded"), TIMEOUT("timeout"), CANCELLED("cancelled"), FAILED("failed")
    }

    internal class Attempt internal constructor(private val trace: Trace, private val generation: Long) {
        fun mark(phase: Phase) = trace.mark(generation, phase)
    }

    internal class Trace {
        private var generation = 0L
        private var phase: Phase? = null
        private var prior: Phase? = null
        private var save: Phase? = null

        @Synchronized fun baseline(): Long = generation
        @Synchronized fun begin(): Attempt {
            generation++
            phase = Phase.CALLBACK
            prior = null
            save = null
            return Attempt(this, generation)
        }

        @Synchronized internal fun mark(owner: Long, next: Phase) {
            if (owner != generation) return
            prior = phase
            phase = next
            if (next == Phase.SAVING || next == Phase.SAVE_ACCEPTED ||
                next == Phase.SAVE_REFUSED || next == Phase.SAVE_NOT_REQUESTED) save = next
        }

        @Synchronized fun receipt(baseline: Long?): String {
            val state = when {
                baseline == null || baseline < 0L || generation < baseline -> "unavailable"
                generation == baseline -> "not-observed"
                generation - baseline != 1L -> "ambiguous"
                else -> phase?.label ?: "unavailable"
            }
            val saveState = if (baseline != null && baseline >= 0L &&
                generation > baseline && generation - baseline == 1L) save?.label ?: "not-observed"
                else "unavailable"
            val priorState = if (baseline != null && baseline >= 0L &&
                generation > baseline && generation - baseline == 1L) prior?.label ?: "not-observed"
                else "unavailable"
            return "CHUNKS_SAFE_DIAG typed-connect stage=$state prior=$priorState save=$saveState"
        }
    }

    private val trace = Trace()
    private fun enabled(context: Context) =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    fun baseline(context: Context): Long? = if (enabled(context)) trace.baseline() else null
    fun begin(context: Context): Attempt? = if (enabled(context)) trace.begin() else null
    fun receipt(baseline: Long?): String = trace.receipt(baseline)
}
