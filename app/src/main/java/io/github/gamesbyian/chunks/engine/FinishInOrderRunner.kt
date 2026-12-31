package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Decision
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Advances one transfer's Finish in Order policy by at most one verified
 * native batch per step. Engine and storage are ports so the journal and
 * crash-recovery rules are testable without Android or JNI.
 *
 * Order of operations for a write: (1) durably journal the exact change set,
 * (2) apply it after a fresh preflight, (3) on readback, record what landed
 * and clear the journal. A failed journal commit means no write at all.
 */
internal class FinishInOrderRunner(private val port: Port) {
    interface Port {
        suspend fun observe(infoHash: String): List<FinishInOrderPlanner.Observed>?
        suspend fun apply(infoHash: String, record: FinishInOrderRecord,
                          changes: List<FinishInOrderPlanner.Change>): LocalFileBatchOutcome
        fun save(infoHash: String, record: FinishInOrderRecord): Boolean
        /** A live match can outlast a failed checkpoint. Never repeat the priority edit. */
        suspend fun confirmRecovered(infoHash: String, files: List<LocalTransferFile>): Boolean = true
        /** Best effort: persist native priorities so a restart restores them. */
        suspend fun persistNativeState() {}
        /** Engines with only off/normal/high priorities (rTorrent). */
        val twoBands: Boolean get() = false
        /** Per-transfer in-order piece picking; local engine only. */
        val supportsSequential: Boolean get() = false
        /** Fresh observation of the transfer's sequential flag, or null. */
        suspend fun sequential(infoHash: String): Boolean? = null
        /** Set the flag; true only after readback confirms it. */
        suspend fun setSequential(infoHash: String, on: Boolean): Boolean = false
    }

    sealed class Step {
        object NotObservable : Step()
        data class Idle(val record: FinishInOrderRecord, val plan: Decision.Plan?) : Step()
        data class Applied(val record: FinishInOrderRecord, val plan: Decision.Plan) : Step()
        data class Suspended(val record: FinishInOrderRecord) : Step()
        data class Reconciled(val record: FinishInOrderRecord) : Step()
        /** The last durable record remains authoritative, including any still-pending write. */
        data class StorageFailed(val record: FinishInOrderRecord) : Step()
    }

    suspend fun step(infoHash: String, current: FinishInOrderRecord): Step {
        if (current.suspendedReason != null) return Step.Suspended(current)
        val observed = port.observe(infoHash) ?: return Step.NotObservable
        if (current.pending.isNotEmpty()) {
            val byIndex = observed.associateBy { it.file.index }
            // Observation only: never replay an interrupted batch or clear its
            // journal using priorities from a different or ambiguous file layout.
            val identityProblem = FinishInOrderPlanner.identityProblem(current.policy, byIndex, observed.size)
            val pendingIndices = current.pending.map { it.index }
            val validPending = pendingIndices.toSet().size == pendingIndices.size &&
                current.policy.order.map { it.index }.toSet().containsAll(pendingIndices)
            if (identityProblem != null || !validPending) {
                val suspended = current.copy(suspendedReason =
                    tr("engine.finish_in_order_runner.the_interrupted_change_cannot_be_confirmed_review",
                        "{identityProblem}. The interrupted change cannot be confirmed. Review the files before resuming.",
                        (identityProblem ?: tr("engine.finish_in_order_runner.invalid_interrupted_priority_journal",
                        "Invalid interrupted priority journal"))))
                return persist(infoHash, current, suspended, { Step.Suspended(it) })
            }
            val reconciled = when {
                current.pending.all { byIndex[it.index]?.file?.priority == it.requestedPriority } ->
                    if (!port.confirmRecovered(infoHash, observed.map { it.file }))
                        current.copy(suspendedReason =
                            tr("engine.finish_in_order_runner.the_priorities_match_but_saving_them_is",
                                "The priorities match, but saving them is still unconfirmed. Review the files before resuming."))
                    else current.copy(pending = emptyList(),
                        lastApplied = current.lastApplied +
                            current.pending.associate { it.index to it.requestedPriority })
                current.pending.all { byIndex[it.index]?.file?.priority == it.expectedPriority } ->
                    current.copy(pending = emptyList())
                else -> current.copy(suspendedReason =
                    tr("engine.finish_in_order_runner.an_earlier_priority_change_was_interrupted_and",
                        "An earlier priority change was interrupted and only partly landed. Review the file priorities, then resume " +
                        "Finish in Order."))
            }
            return persist(infoHash, current, reconciled) {
                if (it.suspendedReason != null) Step.Suspended(it) else Step.Reconciled(it)
            }
        }

        val decision = FinishInOrderPlanner.plan(current.policy, observed,
            current.lastApplied, current.pinned, port.twoBands)
        if (decision is Decision.Refused) {
            val suspended = current.copy(suspendedReason = tr("engine.finish_in_order_runner.choose_the_order_again_to_continue",
                "{reason}. Choose the order again to continue.",
                decision.reason))
            return persist(infoHash, current, suspended, { Step.Suspended(it) })
        }
        val plan = decision as Decision.Plan
        var record = current
        if (plan.newlyPinned.isNotEmpty()) {
            record = record.copy(pinned = record.pinned + plan.newlyPinned,
                lastApplied = record.lastApplied - plan.newlyPinned)
        }
        if (plan.finished != record.finished) record = record.copy(finished = plan.finished)
        if (plan.changes.isEmpty()) {
            // Already matching: adopt them as the baseline for manual-edit detection.
            if (plan.desired.any { (index, priority) -> record.lastApplied[index] != priority })
                record = record.copy(lastApplied = record.lastApplied + plan.desired)
            if (record != current && !port.save(infoHash, record)) return Step.StorageFailed(current)
            syncSequential(infoHash, record)?.let { return Step.Suspended(it) }
            return Step.Idle(record, plan)
        }
        val journaled = record.copy(pending = plan.changes)
        if (!port.save(infoHash, journaled)) return Step.StorageFailed(current)
        val outcome = try {
            port.apply(infoHash, journaled, plan.changes)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // The journal stays; the next step reconciles it by observation.
            throw cancel
        } catch (_: Exception) { LocalFileBatchOutcome.UNCERTAIN }
        return when (outcome) {
            LocalFileBatchOutcome.VERIFIED, LocalFileBatchOutcome.UNCHANGED -> {
                val done = journaled.copy(pending = emptyList(),
                    lastApplied = journaled.lastApplied + plan.desired)
                val saved = port.save(infoHash, done)
                port.persistNativeState()
                if (!saved) return Step.StorageFailed(journaled)
                syncSequential(infoHash, done)?.let { Step.Suspended(it) } ?: Step.Applied(done, plan)
            }
            // A stale reviewed file or safety-path refusal is an explicit
            // preflight block, not an idle interval. Otherwise the service's
            // periodic Finish in Order runner keeps reissuing the same blocked
            // native mutation and hides the user's required re-review.
            LocalFileBatchOutcome.STALE_REVIEW -> {
                val blocked = record.copy(suspendedReason =
                    tr("engine.finish_in_order_runner.chunks_stopped_finish_in_order_because_a",
                        "Chunks stopped Finish in Order because a reviewed file changed or native backing-file safety could not be " +
                        "verified. Review the transfer and its download location before resuming."))
                persist(infoHash, journaled, blocked, { Step.Suspended(it) })
            }
            LocalFileBatchOutcome.NOT_FOUND -> persist(infoHash, journaled, record) { Step.Idle(it, null) }
            LocalFileBatchOutcome.UNCERTAIN -> {
                // Keep the journal so a later observation can tell what landed.
                val suspended = journaled.copy(suspendedReason =
                    tr("engine.finish_in_order_runner.chunks_could_not_confirm_the_last_priority",
                        "Chunks could not confirm the last priority change. Nothing will be retried automatically; review the files, " +
                        "then resume."))
                persist(infoHash, journaled, suspended, { Step.Suspended(it) })
            }
        }
    }

    private inline fun persist(
        infoHash: String, before: FinishInOrderRecord, after: FinishInOrderRecord,
        confirmed: (FinishInOrderRecord) -> Step
    ): Step = if (port.save(infoHash, after)) confirmed(after) else Step.StorageFailed(before)

    /**
     * Sequential Playback is derived from the policy, so the flag is reconciled
     * from a fresh observation rather than journaled: on only while a
     * Sequential Playback policy is still unfinished, otherwise off. Returns a
     * suspended record when the engine does not confirm the change; nothing
     * is retried until the user reviews and resumes.
     */
    private suspend fun syncSequential(infoHash: String, record: FinishInOrderRecord): FinishInOrderRecord? {
        if (!port.supportsSequential) return null
        val wanted = record.policy.mode == FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK && !record.finished
        val seen = port.sequential(infoHash) ?: return null
        if (seen == wanted) return null
        val confirmed = try { port.setSequential(infoHash, wanted) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { false }
        if (confirmed) { port.persistNativeState(); return null }
        val suspended = record.copy(suspendedReason = if (wanted)
            tr("engine.finish_in_order_runner.chunks_could_not_confirm_that_sequential_playback",
                "Chunks could not confirm that Sequential Playback is on. File priorities still follow the order; review, then " +
                "resume.")
            else tr("engine.finish_in_order_runner.chunks_could_not_confirm_that_sequential_playback_2",
                "Chunks could not confirm that Sequential Playback is off. Review, then resume."))
        port.save(infoHash, suspended)
        return suspended
    }
}
