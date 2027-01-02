package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.model.TransferMove.Next
import io.github.gamesbyian.chunks.model.TransferMove.Observation
import io.github.gamesbyian.chunks.model.TransferMove.Stage
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Batch step 2 of Move Transfer: after one explicit confirmation, remove the
 * original **jobs** of moves whose destination job is already verified. Each
 * item uses the single-Move state machine unchanged: re-observe the target
 * immediately before, journal SOURCE_REMOVAL_REQUESTED, send one removal
 * request, then observe the source. The batch stops at the first item whose
 * removal cannot be confirmed; nothing is retried. Downloaded files stay.
 */
internal object BatchMoveRemoval {
    enum class Result(private val labelMessage: Message) {
        REMOVED(message("model.batch_move_removal.original_job_removed_files_kept", "original job removed; files kept")),
        REMOVED_JOURNAL_PENDING(message("model.batch_move_removal.original_job_independently_absent_journal_cleanup_failed",
            "original job independently absent; journal cleanup failed; check again")),
        TARGET_NOT_CONFIRMED(message("model.batch_move_removal.kept_the_new_job_is_no_longer",
            "kept: the new job is no longer confirmed on the destination")),
        UNCONFIRMED(message("model.batch_move_removal.removal_not_confirmed_check_the_original_job",
            "removal not confirmed; check the original job (not retried)")),
        REFUSED(message("model.batch_move_removal.kept_the_client_refused_before_anything",
            "kept: the client would not remove it safely, so nothing was sent")),
        JOURNAL_FAILED(message("model.batch_move_removal.kept_the_move_journal_could_not_be", "kept: the Move journal could not be saved")),
        SOURCE_REVIEW_REQUIRED(message("model.batch_move_removal.kept_original_source_identity_requires_a_new",
            "kept: original source identity requires a new Move review")),
        NOT_RUN(message("common.not_attempted_the_batch_stopped_earlier", "not attempted (the batch stopped earlier)"));
        val label: String get() = labelMessage.text
    }

    data class Report(val results: List<Pair<TransferMove.Record, Result>>) {
        fun count(result: Result) = results.count { it.second == result }
    }

    /** Final batch consent is meaningful only for one exact account.
     * Identical infohashes on different servers do not establish the same job. */
    fun matchesRemoteScope(moves: List<TransferMove.Record>, serverScopeDigest: String): Boolean =
        Regex("[0-9a-f]{64}").matches(serverScopeDigest) && moves.isNotEmpty() &&
            moves.all { it.serverScopeDigest == serverScopeDigest }

    suspend fun run(
        moves: List<TransferMove.Record>,
        observeTarget: suspend (String) -> Observation,
        removeSource: suspend (String) -> Unit,
        observeSource: suspend (String) -> Observation,
        save: (TransferMove.Record) -> Boolean,
        forget: (TransferMove.Record) -> Boolean,
        /** Why nothing was sent, or null when the request may have been. */
        unsent: (Exception) -> String? = { null }
    ): Report {
        require(moves.all { it.stage == Stage.TARGET_VERIFIED }) { tr("model.batch_move_removal.only_verified_moves_can_be_completed",
            "Only verified moves can be completed") }
        require(moves.map { it.direction to it.infoHash }.toSet().size == moves.size) { tr("model.batch_move_removal.duplicate_move",
            "Duplicate move") }
        val results = ArrayList<Pair<TransferMove.Record, Result>>()
        var stopped = false
        for (move in moves) {
            if (stopped) { results += move to Result.NOT_RUN; continue }
            if (!TransferMove.hasReviewedSourceIdentity(move)) {
                results += move to Result.SOURCE_REVIEW_REQUIRED
                stopped = true
                continue
            }
            val target = safely { observeTarget(move.infoHash) }
            val begin = TransferMove.beginRemoval(move, target)
            if (begin !is Next.Save) { results += move to Result.TARGET_NOT_CONFIRMED; continue }
            if (begin.record.stage != Stage.SOURCE_REMOVAL_REQUESTED) {
                save(begin.record)               // back to AWAITING_TARGET; source kept
                results += move to Result.TARGET_NOT_CONFIRMED; continue
            }
            if (!save(begin.record)) { results += move to Result.JOURNAL_FAILED; stopped = true; continue }
            val refusal = try { removeSource(move.infoHash); null } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { unsent(failure) }
            if (refusal != null) {
                val kept = TransferMove.onRemovalRefused(begin.record, refusal) as Next.Save
                results += move to Result.REFUSED
                if (!save(kept.record)) stopped = true
                continue
            }
            when (val after = TransferMove.onRemovalResult(begin.record, safely { observeSource(move.infoHash) })) {
                is Next.Done -> {
                    val cleared = try { forget(begin.record) }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { false }
                    results += move to if (cleared) Result.REMOVED else Result.REMOVED_JOURNAL_PENDING
                    if (!cleared) stopped = true
                }
                is Next.Save -> { save(after.record); results += move to Result.UNCONFIRMED; stopped = true }
                is Next.Keep -> { results += move to Result.UNCONFIRMED; stopped = true }
            }
        }
        return Report(results)
    }

    private suspend fun safely(block: suspend () -> Observation): Observation = try { block() }
        catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { Observation.Unknown }
}
