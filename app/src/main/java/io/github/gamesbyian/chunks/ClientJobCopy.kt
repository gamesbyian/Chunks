package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.LateRoute
import io.github.gamesbyian.chunks.rpc.LocalJobRegistration
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What one job-only Copy did, with its settled receipt outcome and durable Move journal. */
internal class JobCopyAttempt(
    val transfer: ClientJobTransfer?, val result: ClientJobTransfer.CopyResult,
    val outcome: ClientOperationOutcome, val record: TransferMove.Record?
)

/**
 * The one job-only Copy between two exact clients, shared by Details and batch.
 * [ticket] is the caller's COPY_TARGET lease: it is journaled before the Add and
 * settled here. A verified Copy is also journaled so its Move can be finished later.
 */
internal suspend fun performJobCopy(
    context: Context, receiptOwner: ProtocolOperationReceiptOwner, ticket: ProtocolOperationReceiptOwner.Ticket,
    source: ClientOperations, sourceClientId: String, target: ProtocolMoveTarget, hash: String, start: Boolean,
    late: LateRoute? = null, recordMatch: suspend (LateRoute.Evidence) -> Boolean = { false },
    ownerCurrent: () -> Boolean
): JobCopyAttempt {
    val transfer = try {
        val destination = target.createOperations()
        ClientJobTransfer(source, source.client, destination, destination.client,
            sourceClientId = sourceClientId, targetClientId = target.id)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
    val result = try {
        if (transfer == null) {
            ClientJobTransfer.CopyResult.Refused(hash, "Could not open the destination")
        } else withContext(
            RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary {
                if (!ownerCurrent() || !receiptOwner.possibleWrite(ticket))
                    throw ClientRefusedException("The selected connection changed")
            }
        ) {
            transfer.copy(hash, targetDirectory = late?.directory, startOnTarget = late == null && start && !target.stoppedOnly, late = late,
                prepareManualLookup = { exact ->
                    withContext(Dispatchers.IO) {
                        ownerCurrent() && io.github.gamesbyian.chunks.media.ChunksMedia.get(context)
                            .controller.prepareJobCopy(exact, sourceClientId, target.id)
                    }
                },
                recordMatch = recordMatch, stillAuthorized = ownerCurrent)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        ClientJobTransfer.CopyResult.NotCopied(hash,
            ClientOperationOutcome.Uncertain(hash, "The destination result could not be confirmed"))
    }
    val outcome = when (result) {
        is ClientJobTransfer.CopyResult.Copied -> ClientOperationOutcome.Verified(hash, null)
        is ClientJobTransfer.CopyResult.NotCopied -> result.outcome
        is ClientJobTransfer.CopyResult.Refused -> ClientOperationOutcome.Refused(hash, result.reason)
    }
    receiptOwner.complete(ticket, outcome)
    val record = if (transfer != null && result is ClientJobTransfer.CopyResult.Copied)
        journalVerifiedCopy(TransferMoveStore(context), transfer, result, sourceClientId, target.id) else null
    return JobCopyAttempt(transfer, result, outcome, record)
}

/** Carries the device-local name and artwork of a verified Copy, only for the still-current pair. */
internal suspend fun carryJobPresentation(
    context: Context, hash: String, sourceClientId: String, sourceAliasScope: String?, target: ProtocolMoveTarget,
    ownerCurrent: () -> Boolean
): Pair<TransferAliasStore.MoveAliasCarry, CarriedArt?>? {
    val from = sourceAliasScope ?: return null
    val to = target.aliasScope ?: return null
    val alias = withContext(Dispatchers.IO) {
        if (!ownerCurrent()) return@withContext TransferAliasStore.MoveAliasCarry.FAILED
        runCatching { TransferAliasStore(context).carryVerifiedMoveAlias(from, to, hash) }
            .getOrDefault(TransferAliasStore.MoveAliasCarry.FAILED)
    }
    val art = withContext(Dispatchers.IO) { copiedJobArt(context, hash, sourceClientId, target.id, ownerCurrent) }
    return alias to art
}

/** Completes the latest copy record for this pair, with the Local filename choices kept for later review. */
internal suspend fun settleJobCopyHistory(
    history: RoutingHistory, begun: RoutingHistory.Entry?, attempt: JobCopyAttempt,
    alias: TransferAliasStore.MoveAliasCarry?, art: CarriedArt?, keepNames: Boolean,
    originReviewed: (LocalJobRegistration) -> Boolean, ownerCurrent: () -> Boolean
): Boolean = begun != null && withContext(Dispatchers.IO) {
    val result = attempt.result
    val origin = if (keepNames && result is ClientJobTransfer.CopyResult.Copied && result.viaMetainfo)
        attempt.transfer?.localOrigin(result) else null
    val names = if (origin != null && originReviewed(origin) && ownerCurrent()) {
        try {
            LocalEngineHolder.current()?.let { PendingRouteName.capture(it, result.hash, origin, ownerCurrent) }.orEmpty()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { emptyList() }
    } else emptyList()
    history.settle(begun, when (result) {
        is ClientJobTransfer.CopyResult.Copied -> RoutingHistory.Copy.VERIFIED
        is ClientJobTransfer.CopyResult.Refused -> RoutingHistory.Copy.REFUSED
        is ClientJobTransfer.CopyResult.NotCopied -> RoutingHistory.Copy.UNCONFIRMED
    }, alias, art, names, ownerCurrent)
}
