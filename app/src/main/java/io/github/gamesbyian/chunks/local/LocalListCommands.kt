package io.github.gamesbyian.chunks.local

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.FinishInOrderController
import io.github.gamesbyian.chunks.FinishInOrderStore
import io.github.gamesbyian.chunks.LocalDeviceInventory
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.LocalEngineService
import io.github.gamesbyian.chunks.LocalMoveServer
import io.github.gamesbyian.chunks.LocalMutationFence
import io.github.gamesbyian.chunks.LocalServerCopyLink
import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.TransferMoveStore
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.localDeleteDataFeedback
import io.github.gamesbyian.chunks.localEpisodeFocusFeedback
import io.github.gamesbyian.chunks.localFileBatchFeedback
import io.github.gamesbyian.chunks.localFilePriorityFeedback
import io.github.gamesbyian.chunks.localFileWantedFeedback
import io.github.gamesbyian.chunks.localRemoveReadbackFeedback
import io.github.gamesbyian.chunks.remoteReview
import io.github.gamesbyian.chunks.runReviewedBatch
import io.github.gamesbyian.chunks.model.BatchRemoteCopy
import io.github.gamesbyian.chunks.model.LocalBatchLifecycle
import io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget
import io.github.gamesbyian.chunks.model.TransferMove
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the on-device list can do to its transfers: Start, Stop, Remove, file choices, and copying or moving to the
 * signed-in server. Each goes through the one gate in [LocalActionState], acts on the exact row that was reviewed, and
 * reads back. An outcome that is not certain leaves the list out of date, so that nothing else is offered before a fresh read.
 *
 * Nothing here is drawn or remembered by a composition, so leaving the screen cannot leave half of a decision behind.
 */
internal class LocalListCommands(
    private val context: Context, private val screenScope: () -> CoroutineScope, private val inventory: LocalDeviceInventory,
    private val actions: LocalActionState, private val finishInOrder: FinishInOrderStore, private val moveStore: TransferMoveStore,
    private val aliasStore: TransferAliasStore, private val movesChanged: () -> Unit, private val aliasesChanged: () -> Unit
) {
    private var message by actions.messageState

    /** Open the reviewed remote Add for one row, with its definition when [sendDefinition] can take one. Changes nothing here. */
    fun prepareRemote(transfer: LocalTransferStatus, sendMagnet: (String) -> Unit, sendDefinition: ((ByteArray, PendingLocalAdd?) -> Boolean)?) {
        val engine = LocalEngineHolder.current()
        val generation = LocalMutationFence.revision.snapshot()
        screenScope().launch {
            val review = withContext(Dispatchers.IO) { engine?.remoteReview(transfer, sendDefinition != null) }
            val document = review?.definition
            when {
                review == null || engine !== LocalEngineHolder.current() || actions.busy || inventory.frame.stale ||
                    !LocalMutationFence.revision.isCurrent(generation) ->
                    message = tr("local_engine_screen.cannot_confirm_this_source_for_remote_review",
                        "Cannot confirm this source for remote review. Check the transfer and its privacy.")
                document != null && sendDefinition != null -> {
                    if (!sendDefinition(document, null))
                        message = tr("common.finish_the_current_add_review_before_preparing",
                            "Finish the current Add review before preparing another source.")
                }
                else -> sendMagnet(review.magnet)
            }
        }
    }

    /** Start or Stop for one row, whichever it was not doing when it was shown. */
    fun toggle(transfer: LocalTransferStatus) {
        actions.mutate {
            try {
                val result = withContext(Dispatchers.IO) {
                    val engine = LocalEngineHolder.get(context)
                    if (transfer.stopped && !LocalEngineHolder.verifySpeedForStart(context, engine))
                        return@withContext null
                    val result = engine.toggleReviewed(transfer)
                    val saved = if (!transfer.stopped && result.outcome == LocalCommandOutcome.VERIFIED)
                        result.status?.let { engine.saveReviewedStop(it) } == true else null
                    result to saved
                }
                if (result == null) {
                    actions.noteProblem(tr("common.the_local_speed_limits_could_not_be",
                        "The Local speed limits could not be verified. Review Speed limits before starting."))
                    return@mutate
                }
                val (outcome, stoppedCheckpoint) = result
                var serviceProblem: String? = null
                if (transfer.stopped && outcome.outcome in setOf(
                        LocalCommandOutcome.VERIFIED, LocalCommandOutcome.UNCERTAIN)) {
                    try { LocalEngineService.start(context) } catch (_: Exception) {
                        serviceProblem = tr("local_engine_screen.android_did_not_allow_background_running_keep",
                            "Android did not allow background running; keep Chunks open.")
                    }
                }
                message = when (outcome.outcome) {
                    LocalCommandOutcome.VERIFIED ->
                        if (stoppedCheckpoint == false)
                            tr("local_engine_screen.stopped_on_this_device_but_its_recovery",
                                "Stopped on this device, but its recovery checkpoint could not be confirmed. Keep Chunks " +
                                "open for the next save; downloaded files remain untouched.")
                        else serviceProblem
                    LocalCommandOutcome.REFUSED -> outcome.refusalReason ?:
                        if (transfer.stopped) tr("local_engine_screen.start_was_refused_check_the_registration_and",
                            "Start was refused. Check the registration and destination files before another review.")
                        else tr("local_engine_screen.stop_was_refused_refresh_the_transfer_before",
                            "Stop was refused. Refresh the transfer before another review.")
                    LocalCommandOutcome.UNCERTAIN -> {
                        inventory.markStale()
                        tr("local_engine_screen.the_engine_has_not_confirmed_the_change",
                            "The engine has not confirmed the change yet. Wait for fresh status before trying again.")
                    }
                    LocalCommandOutcome.NOT_FOUND -> tr("local_engine_screen.this_transfer_is_no_longer_in_the",
                        "This transfer is no longer in the local device engine.")
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The command may have reached libtorrent before the read or JNI call failed.
                // Do not invite another write until a successful inventory read.
                inventory.markStale()
                actions.noteProblem(tr("local_engine_screen.start_stop_was_not_confirmed_wait_for",
                    "Start/Stop was not confirmed. Wait for fresh local torrent status before trying again."))
            }
        }
    }

    fun startOrStop(transfers: List<LocalTransferStatus>, ids: List<String>, start: Boolean) {
        val reviewed = transfers.filter { it.infoHash in ids }
        actions.mutate {
            val results = withContext(Dispatchers.IO) {
                val engine = LocalEngineHolder.get(context)
                if (start && !LocalEngineHolder.verifySpeedForStart(context, engine)) return@withContext null
                engine.runReviewedBatch(reviewed, ids, start)
            }
            if (results == null) {
                actions.noteProblem(tr("common.the_local_speed_limits_could_not_be",
                    "The Local speed limits could not be verified. Review Speed limits before starting."))
                return@mutate
            }
            val (report, unconfirmedStops) = results
            message = if (report == null) tr("local_engine_screen.this_selection_cannot_be_changed_as_a",
                "This selection cannot be changed as a batch. Nothing changed.")
            else LocalBatchLifecycle.describe(report) +
                LocalStoppedCheckpointBudget.warning(unconfirmedStops)
            if (start && (report?.verified ?: 0) > 0) {
                try { LocalEngineService.start(context) } catch (_: Exception) {
                    message += tr("local_engine_screen.android_refused_the_background_service_keep_chunks",
                        " Android refused the background service; keep Chunks open.")
                }
            }
        }
    }

    /** Removes the session's transfer and keeps its files. */
    fun remove(transfer: LocalTransferStatus) {
        actions.mutate {
            try {
                // The native call can remove its handle but fail its final
                // persistence commit. Observe this exact hash without sending
                // another mutation, and keep the two facts distinct.
                val (removed, stillPresent) = withContext(Dispatchers.IO) {
                    val engine = LocalEngineHolder.current()
                    // A native or persistence exception can happen after
                    // the session already removed this handle. Still perform
                    // the read-only exact-hash observation; never replay Remove.
                    val acknowledged = try {
                        engine?.removeKeepingDataIfMatching(
                            transfer.infoHash, transfer.name, transfer.savePath,
                            transfer.nativeReviewToken
                        )
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null }
                    val observed = try {
                        engine?.let { it.status(transfer.infoHash) != null }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null }
                    acknowledged to observed
                }
                message = localRemoveReadbackFeedback(removed, stillPresent)
                if (removed != true || stillPresent != false)
                    inventory.markStale()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Session removal may have succeeded before the exception.
                inventory.markStale()
                actions.noteProblem(tr("local_engine_screen.session_removal_was_not_confirmed_wait_for",
                    "Session removal was not confirmed. Wait for fresh status before trying again. Downloaded files were " +
                    "not requested for deletion."))
            }
        }
    }

    fun removeWithData(transfer: LocalTransferStatus) {
        actions.mutate {
            message = tr("local_engine_screen.requesting_removal_of_the_reviewed_transfer_and",
                "Requesting removal of the reviewed transfer and its data...")
            val receipt = try {
                withContext(Dispatchers.IO) {
                    LocalEngineHolder.current()?.removeReviewedPayload(transfer)
                        ?: LocalDeleteDataReceipt(LocalDeleteDataDispatch.NOT_FOUND)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                LocalDeleteDataReceipt(LocalDeleteDataDispatch.UNCERTAIN)
            }
            val deletion = receipt.awaitReadback()
            message = localDeleteDataFeedback(receipt, deletion)
            inventory.markStale()
        }
    }

    fun setFileWanted(transfer: LocalTransferStatus, reviewed: LocalTransferFile, wanted: Boolean) =
        editFiles(transfer.infoHash, { tr("local_engine_screen.file_selection_or_readback_failed_wait_for",
            "File selection or readback failed. Wait for fresh status before trying again.") }) { engine ->
            val outcome = engine?.setFileWanted(transfer.infoHash, reviewed, wanted) ?: LocalCommandOutcome.NOT_FOUND
            (outcome == LocalCommandOutcome.VERIFIED) to localFileWantedFeedback(outcome)
        }

    fun setFilesWanted(transfer: LocalTransferStatus, reviewed: List<LocalTransferFile>, wanted: Boolean) =
        editFiles(transfer.infoHash, { tr("local_engine_screen.native_batch_file_selection_was_not_confirmed",
            "Native batch file selection was not confirmed. Wait for fresh status before trying again.") }) { engine ->
            val outcome = engine?.setFilesWantedBatch(transfer.infoHash, reviewed, wanted, checkpoint = true)
                ?: LocalFileBatchOutcome.NOT_FOUND
            (outcome in SETTLED) to localFileBatchFeedback(outcome)
        }

    fun setFilePriority(transfer: LocalTransferStatus, reviewed: LocalTransferFile, priority: Int) =
        editFiles(transfer.infoHash, { tr("local_engine_screen.file_priority_outcome_is_uncertain_refresh_before",
            "File priority outcome is uncertain. Refresh before another change.") }) { engine ->
            val outcome = engine?.setFilePriority(transfer.infoHash, reviewed, priority, checkpoint = true)
                ?: LocalFileBatchOutcome.NOT_FOUND
            (outcome in SETTLED) to localFilePriorityFeedback(outcome)
        }

    fun focusEpisodes(transfer: LocalTransferStatus, plan: LocalEpisodeFocusPlanner.Plan) =
        editFiles(transfer.infoHash, { tr("local_engine_screen.episode_priority_change_is_uncertain_refresh_first",
            "Episode-priority change is uncertain. Refresh first.") }) { engine ->
            val outcome = FinishInOrderController.focusOnce(finishInOrder, plan) {
                engine?.focusEpisodesOnce(transfer.infoHash, plan, checkpoint = true) ?: LocalFileBatchOutcome.NOT_FOUND
            }
            (outcome in SETTLED) to localEpisodeFocusFeedback(outcome)
        }

    /** Reads the shown files again. Changes nothing. */
    fun refreshFiles(transfer: LocalTransferStatus) {
        screenScope().launch {
            inventory.files = try { readFiles(transfer.infoHash) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
        }
    }

    /** [change] runs off the main thread and says whether its outcome is settled, and what to tell the person. */
    private fun editFiles(infoHash: String, uncertain: () -> String, change: suspend (LocalTorrentEngine?) -> Pair<Boolean, String?>) =
        actions.mutate {
            try {
                val (settled, feedback) = withContext(Dispatchers.IO) { change(LocalEngineHolder.current()) }
                if (!settled) inventory.markStale()
                message = feedback
                inventory.files = readFiles(infoHash)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                inventory.markStale()
                inventory.files = null
                actions.noteProblem(uncertain())
            }
        }

    private suspend fun readFiles(infoHash: String) = withContext(Dispatchers.IO) { LocalEngineHolder.current()?.files(infoHash) }

    /** Each selected transfer becomes a stopped job on the server. Nothing here changes. */
    fun copyToServer(transfers: List<LocalTransferStatus>, ids: List<String>, link: LocalServerCopyLink) {
        val items = transfers.filter { it.infoHash in ids }
            .map { BatchRemoteCopy.Item(it.infoHash, it.name) }
        actions.mutate {
            val problem = BatchRemoteCopy.validate(items)
            message = if (problem != null) problem else try {
                val report = BatchRemoteCopy.run(items,
                    exportTorrent = { hash ->
                        withContext(Dispatchers.IO) {
                            transfers.singleOrNull { it.infoHash == hash }?.let { source ->
                                LocalEngineHolder.current()?.remoteReview(source, true)?.definition
                            }
                        }
                    },
                    addStopped = link.addStoppedAtDefault)
                report.summary() + report.results
                    .filter { it.second != BatchRemoteCopy.Result.ADDED }
                    .take(10).joinToString("") { (item, result) ->
                        "\n• " + item.name.take(80) + ": " + result.label
                    }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                tr("local_engine_screen.the_batch_copy_stopped_unexpectedly_check_the",
                    "The batch copy stopped unexpectedly. Check the remote list before copying again; nothing is retried " +
                    "automatically.")
            }
        }
    }

    /** As a copy, then records which originals may be removed. Removing them stays a separate reviewed step. */
    fun moveToServer(transfers: List<LocalTransferStatus>, ids: List<String>, link: LocalServerCopyLink, server: LocalMoveServer) {
        val items = transfers.filter { it.infoHash in ids }
            .map { BatchRemoteCopy.Item(it.infoHash, it.name) }
        actions.mutate {
            val problem = BatchRemoteCopy.validate(items)
            message = if (problem != null) problem else try {
                val report = BatchRemoteCopy.run(items,
                    exportTorrent = { hash ->
                        withContext(Dispatchers.IO) {
                                transfers.singleOrNull { it.infoHash == hash }?.let { source ->
                                    LocalEngineHolder.current()?.remoteReview(source, true)?.definition
                                }
                            }
                    },
                    addStopped = link.addStoppedAtDefault)
                // Only destination jobs verified by readback (or already present) start a Move.
                val verified = report.results.filter {
                    it.second == BatchRemoteCopy.Result.ADDED ||
                        it.second == BatchRemoteCopy.Result.ALREADY_ON_REMOTE_CLIENT
                }
                var aliasCopied = 0
                var aliasFailed = 0
                var missingReadback = 0
                val journaled = withContext(Dispatchers.IO) {
                    var confirmed = 0
                    for ((item, result) in verified) {
                        // The Add adapter's classification does not by
                        // itself prove the exact remote account still
                        // owns this job. Read back independently before
                        // persisting any source-retirement authority.
                        val observed = try {
                            server.observe(item.infoHash)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            TransferMove.Observation.Unknown
                        }
                        if (!BatchRemoteCopy
                                .observedDestinationForMove(result, observed)) {
                            missingReadback++
                            continue
                        }
                        val original = transfers.singleOrNull {
                            it.infoHash.equals(item.infoHash, ignoreCase = true) &&
                                it.name == item.name && it.nativeReviewToken.isNotBlank()
                        } ?: continue
                        val saved = moveStore.saveBatchTarget(TransferMove.start(
                            TransferMove.Direction.LOCAL_TO_SERVER,
                            item.infoHash, item.name, TransferMoveStore.scopeDigest(server.aliasScope),
                            TransferMoveStore.hostLabel(server.aliasScope),
                            sourceReviewToken = original.nativeReviewToken
                        ).copy(stage = TransferMove.Stage.TARGET_VERIFIED))
                        if (!saved) continue
                        confirmed++
                        when (aliasStore.carryVerifiedMoveAlias(
                            TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                            server.aliasScope, item.infoHash)) {
                            TransferAliasStore.MoveAliasCarry.COPIED -> aliasCopied++
                            TransferAliasStore.MoveAliasCarry.FAILED -> aliasFailed++
                            else -> Unit
                        }
                    }
                    confirmed
                }
                movesChanged()
                if (aliasCopied > 0) aliasesChanged()
                tr("local_engine_screen.ready_to_finish_moving_review_removal_of",
                    "{summary} {journaled} ready to finish moving: review removal of the original local jobs " +
                    "below.{detail}{detail2}{detail3}",
                    report.summary(), journaled, (if (aliasCopied > 0) tr("local_engine_screen.display_aliases_carried_to_the_client_view",
                        " {aliasCopied} display aliases carried to the client view.",
                        aliasCopied) else ""), (if (aliasFailed > 0) tr("local_engine_screen.display_aliases_could_not_be_carried_edit",
                        " {aliasFailed} display aliases could not be carried; edit them on the client view.",
                        aliasFailed) else ""), (if (missingReadback > 0) tr("local_engine_screen.destination_jobs_could_not_be_independently_confirmed",
                        " {missingReadback} destination jobs could not be independently confirmed on this exact remote " +
                        "client. Their original local jobs were kept; check the destination before a new Move review.",
                        missingReadback) else ""))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                tr("local_engine_screen.the_batch_move_stopped_before_removal_check",
                    "The batch move stopped before removal. Check the remote list; nothing was removed and nothing is retried " +
                    "automatically.")
            }
        }
    }

    private companion object {
        val SETTLED = setOf(LocalFileBatchOutcome.VERIFIED, LocalFileBatchOutcome.UNCHANGED)
    }
}
