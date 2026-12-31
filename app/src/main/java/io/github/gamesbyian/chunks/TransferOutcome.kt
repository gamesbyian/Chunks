package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * MF02 first slice (docs/TASK-OUTCOMES-AND-CONTINUITY.md):
 * an optional, device-local outcome for ONE exact transfer identity (owner scope + verified infohash).
 *
 * Two milestones only:
 * - **Data verified**: satisfied solely by a CURRENT exact read in which the owning engine/client reports all
 *   of its counted data verified (100%), metadata known, no hash check running and no error. Once recorded the
 *   receipt is kept until the person explicitly clears it, even if a later read shows less.
 * - **Your own goal** (optional): Chunks cannot observe it, so it can only be **Marked done by you**.
 *
 * Nothing here is a command: tracking, marking or removing an outcome never stops, moves or deletes a job or
 * its files, and never sends anything to a client or tracker.
 */
internal enum class OutcomeEvidenceSource(private val labelMessage: Message) {
    LOCAL_ENGINE(message("transfer_outcome.local_engine_piece_check", "Local engine piece check")),
    CLIENT_READ(message("transfer_outcome.authenticated_client_read", "Authenticated client read"));
    val label: String get() = labelMessage.text
}

/** What the canonical Details route currently observes for the exact transfer. */
internal data class OutcomeObservation(
    val current: Boolean,
    val progressPpm: Int?,
    val metadataPending: Boolean?,
    val checkingExistingData: Boolean?,
    val hasError: Boolean,
    val source: OutcomeEvidenceSource
) {
    /** Only an affirmative, current, settled 100% read counts; unknown is never complete. */
    val verifiesData: Boolean get() = settledProgressPpm == 1_000_000

    val settledProgressPpm: Int? get() = progressPpm?.takeIf {
        current && metadataPending != true && checkingExistingData != true && !hasError && it in 0..1_000_000
    }

    companion object {
        fun of(transfer: UnifiedTransferObservation, current: Boolean, local: Boolean) = OutcomeObservation(
            current = current, progressPpm = transfer.progressPpm, metadataPending = transfer.metadataPending,
            checkingExistingData = transfer.checkingExistingData, hasError = transfer.hasError,
            source = if (local) OutcomeEvidenceSource.LOCAL_ENGINE else OutcomeEvidenceSource.CLIENT_READ)
    }
}

internal data class OutcomeReceipt(val observedAtMillis: Long, val source: OutcomeEvidenceSource)

/** A person's next step and the progress shown when it was saved. Contains no executable operation. */
internal data class OutcomeCheckpoint(
    val nextStep: String,
    val savedAtMillis: Long,
    val progressPpm: Int?
) {
    init {
        require(TransferOutcome.validGoal(nextStep) && savedAtMillis >= 0)
        require(progressPpm == null || progressPpm in 0..1_000_000)
    }
}

internal data class TransferOutcome(
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val dataVerified: OutcomeReceipt? = null,
    val ownGoal: String? = null,
    val ownGoalMarkedAtMillis: Long? = null,
    val checkpoint: OutcomeCheckpoint? = null
) {
    init {
        require(createdAtMillis >= 0 && updatedAtMillis >= createdAtMillis)
        require(ownGoal == null || validGoal(ownGoal))
        require(ownGoalMarkedAtMillis == null || ownGoal != null)
    }

    enum class Aggregate { IN_PROGRESS, COMPLETE_VERIFIED, COMPLETE_WITH_YOUR_CONFIRMATION }

    val aggregate: Aggregate get() = when {
        dataVerified == null -> Aggregate.IN_PROGRESS
        ownGoal == null -> Aggregate.COMPLETE_VERIFIED
        ownGoalMarkedAtMillis == null -> Aggregate.IN_PROGRESS
        else -> Aggregate.COMPLETE_WITH_YOUR_CONFIRMATION
    }

    /** Monotonic: an existing receipt is never replaced or removed by an observation. */
    fun observe(observation: OutcomeObservation, now: Long): TransferOutcome =
        if (dataVerified != null || !observation.verifiesData) this
        else copy(dataVerified = OutcomeReceipt(now, observation.source), updatedAtMillis = maxOf(updatedAtMillis, now))

    fun clearVerification(now: Long) = copy(dataVerified = null, updatedAtMillis = maxOf(updatedAtMillis, now))

    fun withGoal(goal: String?, now: Long): TransferOutcome {
        val normalized = goal?.trim()?.takeIf { it.isNotEmpty() }
        return copy(ownGoal = normalized,
            ownGoalMarkedAtMillis = ownGoalMarkedAtMillis.takeIf { normalized == ownGoal },
            updatedAtMillis = maxOf(updatedAtMillis, now))
    }

    fun markGoalDone(done: Boolean, now: Long): TransferOutcome {
        check(ownGoal != null) { tr("transfer_outcome.no_goal_to_mark", "No goal to mark") }
        return copy(ownGoalMarkedAtMillis = if (done) now else null, updatedAtMillis = maxOf(updatedAtMillis, now))
    }

    fun withNextStep(step: String?, observation: OutcomeObservation, now: Long): TransferOutcome {
        val action = step?.trim()?.takeIf { it.isNotEmpty() }
        return copy(checkpoint = action?.let { OutcomeCheckpoint(it, now, observation.settledProgressPpm) },
            updatedAtMillis = maxOf(updatedAtMillis, now))
    }

    companion object {
        const val LEGACY_SCHEMA = 1
        const val CHECKPOINT_SCHEMA = 2
        const val MAX_GOAL_LENGTH = 200
        fun validGoal(value: String) = value.isNotBlank() && value.length <= MAX_GOAL_LENGTH &&
            value.none { it == '\u0000' || it == '\n' || it == '\r' }
        fun start(now: Long) = TransferOutcome(now, now)
    }
}
