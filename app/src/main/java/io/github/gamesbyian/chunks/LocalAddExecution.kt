package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandResult
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The ONE native Local `.torrent` Add sequence, shared by the device screen's
 * Universal Add and the shared-port [LocalTorrentClient]. The caller owns
 * authorization (ticket, Place, Local mutation fence) and calls this once,
 * off the main thread, inside that authorization:
 *
 * checked stopped Add → reviewed file skips matched to the registered job's
 * own files (nothing written on a mismatch) → [beforeStart] while still
 * stopped (e.g. Finish in Order) → the requested Start only once the skips
 * are confirmed; otherwise "Stopped after verification" of files already at
 * the exact torrent paths. Never retried.
 */
internal object LocalAddExecution {
    data class TorrentResult(
        val added: LocalAddResult,
        /** null when no skips were requested, or their write never happened. */
        val skipOutcome: LocalFileBatchOutcome?,
        val skipsConfirmed: Boolean,
        /** Non-null only when Start was actually sent. */
        val start: LocalCommandResult?,
        /** libtorrent is checking existing files and stops itself afterwards. */
        val verifyingExisting: Boolean,
        /** Worst outcome of the reviewed Low/High writes; null when none were requested. */
        val priorityOutcome: LocalFileBatchOutcome? = null
    )

    suspend fun torrent(
        engine: LocalTorrentEngine,
        bytes: ByteArray,
        folder: java.io.File,
        skipsRequested: Boolean,
        /** The exact registered files to skip, or null when the layout differs from the review. */
        reviewedSkips: (List<LocalTransferFile>) -> List<LocalTransferFile>?,
        startNow: Boolean,
        beforeStart: suspend (io.github.gamesbyian.chunks.engine.LocalTransferStatus) -> Unit = {},
        onAdded: (LocalAddResult) -> Unit = {},
        /**
         * Reviewed Low/High for wanted files: registered index → native level
         * (1 or 7), or null when the registered layout differs from the review.
         */
        reviewedPriorities: ((List<LocalTransferFile>) -> Map<Int, Int>?)? = null,
        reviewedFileIdentity: io.github.gamesbyian.chunks.model.TorrentIdentity? = null
    ): TorrentResult {
        // Only the explicit Local file review authorizes pure v2. Recheck the same snapshot
        // passed to registration, including when a replacement changes the metainfo version.
        val frozen = bytes.copyOf()
        val reviewedIdentity = try {
            if (reviewedFileIdentity != null) {
                require(TorrentMetainfoReader.reviewLocalFile(frozen).identity == reviewedFileIdentity)
                reviewedFileIdentity.takeIf { it.v2 != null }
            } else if (TorrentMetainfoReader.declaresV2(frozen))
                requireNotNull(TorrentMetainfoReader.reviewForAdd(frozen).hybridIdentity())
            else null
        } catch (_: Exception) {
            val refused = LocalAddResult.Refused(
                tr("local_add_execution.this_torrent_definition_could_not_be_verified",
                    "This torrent definition could not be verified against the review. Nothing added."))
            onAdded(refused)
            return TorrentResult(refused, null, !skipsRequested, null, false)
        }
        val added = (if (reviewedIdentity == null) engine.addStoppedChecked(frozen, folder)
            else engine.addStoppedChecked(frozen, folder, reviewedIdentity)).also(onAdded)
        if (added !is LocalAddResult.AddedStopped)
            return TorrentResult(added, null, !skipsRequested, null, false)
        val hash = added.status.infoHash
        val changes = mutableMapOf<Int, Int>()
        var skipOutcome: LocalFileBatchOutcome? = null
        val skipsConfirmed = if (!skipsRequested) true else {
            val reviewed = runCatching { engine.files(hash) }.getOrNull()?.let(reviewedSkips)
            reviewed?.forEach { changes[it.index] = 0 }
            skipOutcome = reviewed?.let { runCatching { engine.setFilesWantedBatch(hash, it, false, registration = added.status) }.getOrNull() }
            AddFileChoices.confirmed(skipOutcome)
        }
        // Reviewed Low/High, still stopped, only after the skips were confirmed.
        val priorityOutcome = if (reviewedPriorities == null || !skipsConfirmed) null else {
            val files = runCatching { engine.files(hash) }.getOrNull()
            val levels = files?.let(reviewedPriorities)
            if (files == null || levels == null) LocalFileBatchOutcome.STALE_REVIEW else {
                changes.putAll(levels)
                try {
                    engine.applyAddedPriorities(added.status, files, levels.toMap())
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) { LocalFileBatchOutcome.UNCERTAIN }
            }
        }
        val choicesConfirmed = skipsConfirmed && (priorityOutcome == null || AddFileChoices.confirmed(priorityOutcome))
        val checkpoint = if (!choicesConfirmed || changes.isEmpty()) true else try {
            engine.checkpointAddChoices(added.status, changes)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { false }
        currentCoroutineContext().ensureActive()
        if (!checkpoint) {
            return TorrentResult(added, if (skipsRequested) LocalFileBatchOutcome.UNCERTAIN else null,
                !skipsRequested, null, false, priorityOutcome?.let { LocalFileBatchOutcome.UNCERTAIN })
        }
        if (choicesConfirmed && engine.registrationStillStopped(added.status)) beforeStart(added.status)
        if (startNow && choicesConfirmed) {
            val started = engine.setRegisteredStarted(added.status, true) {
                addCapacityHold(engine, added.status)
            }
            return TorrentResult(added, skipOutcome, true, started, false, priorityOutcome)
        }
        val verifying = choicesConfirmed && runCatching { engine.beginStoppedVerification(hash, added.status) }.getOrDefault(false)
        return TorrentResult(added, skipOutcome, skipsConfirmed, null, verifying, priorityOutcome)
    }

    /** Called under the engine command lock after the destination survey. Add never chooses victims. */
    internal fun addCapacityHold(engine: LocalTorrentEngine, added: LocalTransferStatus): String? {
        val unknown = tr("local_add_execution.queue_capacity_could_not_be_confirmed_refresh",
            "Queue capacity could not be confirmed. Refresh Transfers and review Start there.")
        return try {
            val limits = engine.queueActivity() ?: return unknown
            val roster = engine.baseInventory()
            val target = roster.singleOrNull { it.infoHash == added.infoHash } ?: return unknown
            if (!target.stopped || target.nativeReviewToken.isBlank() ||
                target.nativeReviewToken != added.nativeReviewToken || target.savePath != added.savePath ||
                target.verifiedV2Identity != added.verifiedV2Identity || target.identityUnresolved ||
                limits.sessionHeld || limits.jobs.size != roster.size) return unknown
            val jobs = limits.jobs.associateBy { it.registration }
            if (jobs.size != roster.size || roster.any { row ->
                    val job = jobs[row.nativeReviewToken]
                    job == null || job.state != row.state || job.paused != (row.stopped || row.waitingForSlot)
                }) return unknown
            val plan = LocalStartCapacity(target, roster, limits, setOf(target.infoHash))
            if (plan.category(target) == null || plan.active.any { plan.category(it) == null }) return unknown
            val binding = plan.counts().filter { it.binding }.toMutableList()
            // An initial disk check can turn into a download without another Start.
            if (target.state == LocalTransferState.CHECKING) {
                val download = LocalStartCapacity(target.copy(state = LocalTransferState.DOWNLOADING),
                    roster, limits, setOf(target.infoHash)).counts().single { it.slot == LocalStartCapacity.Slot.DOWNLOAD }
                if (download.binding) binding += download
            }
            if (binding.isEmpty()) null else tr("local_add_execution.local_queue_full_review_start_in_transfers",
                "Local queue full. {binding}. Review Start in Transfers to choose how to make room.",
                binding.joinToString(" · ") { "${it.slot.label} ${it.observed}/${it.limit}" })
        } catch (_: Exception) { unknown }
    }
}

internal fun localAddStartRefusal(result: LocalCommandResult): String =
    if (result.refusalReason != null) tr("local_add_execution.added_stopped", "Added stopped. {refusalReason}", result.refusalReason)
    else tr("local_add_execution.added_but_start_was_refused_check_the",
        "Added, but Start was refused. Check the registration and destination storage in Transfers.")
