package io.github.gamesbyian.chunks.local

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.BatchMoveRemovalPanel
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.LocalMoveServer
import io.github.gamesbyian.chunks.OrphanMoveRecoveryPanel
import io.github.gamesbyian.chunks.TransferMoveControl
import io.github.gamesbyian.chunks.TransferMoveObservations
import io.github.gamesbyian.chunks.TransferMovePorts
import io.github.gamesbyian.chunks.TransferMoveStore
import io.github.gamesbyian.chunks.exportIdentity
import io.github.gamesbyian.chunks.rememberMoveJournal
import io.github.gamesbyian.chunks.reviewedMoveRecords
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.TransferMove
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Moves to [server] that are waiting for their Local original to be removed, and reminders whose original is gone. */
@Composable
internal fun LocalMoveFollowUp(server: LocalMoveServer, moveStore: TransferMoveStore, transfers: List<LocalTransferStatus>,
                               unavailable: Boolean, recordsConfirmed: Boolean, onResolved: (String) -> Unit) {
    val digest = remember(server.aliasScope) { TransferMoveStore.scopeDigest(server.aliasScope) }
    val moveRecords = rememberMoveJournal(moveStore, TransferMove.Direction.LOCAL_TO_SERVER, digest)
    val pending = remember(transfers, moveRecords) {
        reviewedMoveRecords(moveRecords, transfers, { it.infoHash }) { record, row ->
            record.stage == TransferMove.Stage.TARGET_VERIFIED && row.exportIdentity()?.v1 != null &&
                row.verifiedV2Identity == null &&
                TransferMove.sourceIdentityMatches(record, row.name, row.nativeReviewToken)
        }
    }
    BatchMoveRemovalPanel(
        pending = pending, serverScopeDigest = digest,
        serverLabel = TransferMoveStore.hostLabel(server.aliasScope),
        busy = unavailable,
        observeTarget = { hash -> server.observe(hash) },
        removeSource = { hash ->
            withContext(Dispatchers.IO) {
                val original = pending.singleOrNull {
                    it.infoHash.equals(hash, ignoreCase = true)
                } ?: error(tr("local_engine_screen.original_move_journal_missing", "Original Move journal missing"))
                val engine = LocalEngineHolder.current() ?: error(tr("local_engine_screen.local_engine_unavailable",
                    "Local engine unavailable"))
                val live = engine.status(hash) ?: error(tr("local_engine_screen.original_local_job_absent",
                    "Original local job absent"))
                if (!TransferMove.sourceIdentityMatches(
                        original, live.name, live.nativeReviewToken))
                    error(tr("local_engine_screen.the_original_local_generation_was_replaced",
                        "The original local generation was replaced"))
                if (!engine.removeKeepingDataIfMatching(
                        hash, original.name, live.savePath,
                        requireNotNull(original.sourceReviewToken)))
                    error(tr("local_engine_screen.the_original_local_job_could_not_be",
                        "The original local job could not be removed safely"))
            }
        },
        observeSource = { hash -> TransferMoveObservations.local(hash) },
        save = { record -> moveStore.save(record) },
        forget = { record -> moveStore.remove(record) },
        onFinished = onResolved
    )
    OrphanMoveRecoveryPanel(
        store = moveStore,
        direction = TransferMove.Direction.LOCAL_TO_SERVER,
        scopeDigest = digest,
        records = moveRecords,
        visibleSourceHashes = remember(transfers, moveRecords.isEmpty()) {
            if (moveRecords.isEmpty()) emptyList() else transfers.map { it.infoHash }
        },
        enabled = !unavailable && recordsConfirmed,
        observeSource = { hash -> TransferMoveObservations.local(hash) },
        onChanged = {
            onResolved(tr("common.only_the_resolved_local_move_reminder_was",
                "Only the resolved local Move reminder was cleared. Torrent jobs and downloaded files were not changed."))
        }
    )
}

/** Move for one Local transfer. [prepare] opens the reviewed Add on the server, and is null when that is not offered. */
@Composable
internal fun LocalMoveControl(transfer: LocalTransferStatus, server: LocalMoveServer?, prepare: (() -> Unit)?,
                              unavailable: Boolean, revision: Int) {
    TransferMoveControl(
        direction = TransferMove.Direction.LOCAL_TO_SERVER,
        infoHash = transfer.infoHash, name = transfer.name,
        sourceReviewToken = transfer.nativeReviewToken,
        serverAliasScope = server?.aliasScope?.takeIf { prepare != null },
        busy = unavailable,
        ports = TransferMovePorts(
            observeTarget = server?.let { server -> { server.observe(transfer.infoHash) } },
            observeSource = { TransferMoveObservations.local(transfer.infoHash) },
            removeSource = {
                withContext(Dispatchers.IO) {
                    val confirmed = LocalEngineHolder.current()?.removeKeepingDataIfMatching(
                        transfer.infoHash, transfer.name, transfer.savePath,
                        transfer.nativeReviewToken
                    )
                    if (confirmed != true)
                        error(tr("local_engine_screen.the_reviewed_original_local_session_no_longer",
                            "The reviewed original local session no longer matches"))
                }
            },
            targetUnavailableReason = tr("local_engine_screen.connect_to_the_remote_account_to_check",
                "Connect to the remote account to check it.")
        ),
        onStartMove = { prepare?.invoke() },
        revision = revision
    )
}
