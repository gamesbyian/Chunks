package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionResult.ACCEPTED
import io.github.gamesbyian.chunks.model.TransferActionResult.REFUSED
import io.github.gamesbyian.chunks.model.TransferActionResult.UNCERTAIN
import io.github.gamesbyian.chunks.model.TransferActionResult.VERIFIED
import io.github.gamesbyian.chunks.model.TransferActionRule
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** F13.14: each rTorrent outcome in the action history's words. Only a write that was sent is ever recorded. */
internal fun LifecycleOutcome.recorded(): TransferActionResult = when (this) {
    is LifecycleOutcome.Verified -> VERIFIED
    is LifecycleOutcome.Pending -> ACCEPTED
    is LifecycleOutcome.Uncertain -> UNCERTAIN
}

internal fun SessionEraseOutcome.recorded(): TransferActionResult = when (this) {
    is SessionEraseOutcome.VerifiedRemoved, is SessionEraseOutcome.AlreadyAbsent -> VERIFIED
    is SessionEraseOutcome.PendingRemoval -> ACCEPTED
    is SessionEraseOutcome.Uncertain -> UNCERTAIN
}

/** A plugin's reply proves staged cleanup, never deleted files. */
internal fun RemoteDeleteDataOutcome.recorded(): TransferActionResult = when (this) {
    is RemoteDeleteDataOutcome.QueuedForCleanup -> ACCEPTED
    is RemoteDeleteDataOutcome.Refused, is RemoteDeleteDataOutcome.Unsupported -> REFUSED
    is RemoteDeleteDataOutcome.Partial, is RemoteDeleteDataOutcome.Uncertain -> UNCERTAIN
}

internal fun FilePriorityOutcome.recorded(): TransferActionResult = when (this) {
    is FilePriorityOutcome.Verified, is FilePriorityOutcome.Unchanged -> VERIFIED
    is FilePriorityOutcome.PendingVerification -> ACCEPTED
    is FilePriorityOutcome.Uncertain -> UNCERTAIN
}

internal fun RemoteHashRecheckOutcome.recorded(): TransferActionResult = when (this) {
    is RemoteHashRecheckOutcome.HashingObserved, is RemoteHashRecheckOutcome.AlreadyChecking,
    is RemoteHashRecheckOutcome.AlreadyQueued -> VERIFIED
    is RemoteHashRecheckOutcome.SubmittedUnobserved -> ACCEPTED
    is RemoteHashRecheckOutcome.Uncertain -> UNCERTAIN
}

internal fun ClientOperationOutcome.recorded(): TransferActionResult = when (this) {
    is ClientOperationOutcome.Verified -> VERIFIED
    is ClientOperationOutcome.Refused -> REFUSED
    is ClientOperationOutcome.Pending -> ACCEPTED
    is ClientOperationOutcome.Uncertain -> UNCERTAIN
}

/** One command a rule sends through the shared workflow, recorded from the moment a write becomes possible. */
internal suspend fun recordedRule(environment: String?, hash: String, kind: TransferActionKind,
                                  rule: TransferActionOrigin,
                                  command: suspend () -> ClientOperationOutcome): ClientOperationOutcome =
    withContext(TransferActionRule(rule)) {
        TransferActionLog.remote(environment, hash, kind, ClientOperationOutcome::recorded) { beforeWrite ->
            val outer = currentCoroutineContext()[ClientOperationWriteBoundary]
            withContext(ClientOperationWriteBoundary {
                outer?.beforeWrite()
                beforeWrite()
            }) { command() }
        }
    }
