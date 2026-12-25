package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionResult.ACCEPTED
import io.github.gamesbyian.chunks.model.TransferActionResult.REFUSED
import io.github.gamesbyian.chunks.model.TransferActionResult.UNCERTAIN
import io.github.gamesbyian.chunks.model.TransferActionResult.VERIFIED
import io.github.gamesbyian.chunks.rpc.ClientSettingRecord

/** F13.14: each engine outcome in the action history's words. A refusal here is one that wrote nothing. */
internal fun LocalCommandOutcome.recorded(): TransferActionResult = when (this) {
    LocalCommandOutcome.VERIFIED -> VERIFIED
    LocalCommandOutcome.REFUSED, LocalCommandOutcome.NOT_FOUND -> REFUSED
    LocalCommandOutcome.UNCERTAIN -> UNCERTAIN
}

internal fun LocalDeleteDataDispatch.recorded(): TransferActionResult = when (this) {
    LocalDeleteDataDispatch.REQUESTED -> ACCEPTED
    LocalDeleteDataDispatch.REFUSED, LocalDeleteDataDispatch.NOT_FOUND -> REFUSED
    LocalDeleteDataDispatch.UNCERTAIN -> UNCERTAIN
}

internal fun LocalFileRelink.recorded(): TransferActionResult = when (this) {
    is LocalFileRelink.Relinked -> if (verified) VERIFIED else ACCEPTED
    is LocalFileRelink.Refused -> REFUSED
    is LocalFileRelink.Uncertain -> UNCERTAIN
}

internal fun LocalMovedFolderRebind.recorded(): TransferActionResult = when (this) {
    is LocalMovedFolderRebind.Rebound -> VERIFIED
    is LocalMovedFolderRebind.Refused -> REFUSED
    is LocalMovedFolderRebind.Uncertain -> UNCERTAIN
}

internal fun LocalOriginalRemoval.recorded(): TransferActionResult = when (this) {
    is LocalOriginalRemoval.Removed -> VERIFIED
    is LocalOriginalRemoval.Refused -> REFUSED
    is LocalOriginalRemoval.Partial -> UNCERTAIN
}

internal fun LocalTrackerEditOutcome.recorded(): TransferActionResult = when (this) {
    LocalTrackerEditOutcome.APPLIED, LocalTrackerEditOutcome.APPLIED_NOT_SAVED -> VERIFIED
    LocalTrackerEditOutcome.UNCONFIRMED -> UNCERTAIN
    else -> REFUSED
}

internal fun LocalWebSeedEditOutcome.recorded(): TransferActionResult = when (this) {
    LocalWebSeedEditOutcome.APPLIED, LocalWebSeedEditOutcome.APPLIED_NOT_SAVED -> VERIFIED
    LocalWebSeedEditOutcome.UNCONFIRMED -> UNCERTAIN
    else -> REFUSED
}

/** Asking is not proof that any tracker answered. */
internal fun LocalTrackerRequestOutcome.recorded(): TransferActionResult = when (this) {
    LocalTrackerRequestOutcome.REQUESTED -> ACCEPTED
    LocalTrackerRequestOutcome.UNCONFIRMED -> UNCERTAIN
    else -> REFUSED
}

internal fun LocalFileBatchOutcome.recorded(): TransferActionResult = when (this) {
    LocalFileBatchOutcome.VERIFIED, LocalFileBatchOutcome.UNCHANGED -> VERIFIED
    LocalFileBatchOutcome.STALE_REVIEW, LocalFileBatchOutcome.NOT_FOUND -> REFUSED
    LocalFileBatchOutcome.UNCERTAIN -> UNCERTAIN
}

internal fun LocalCapResult.recorded(): TransferActionResult = when (this) {
    LocalCapResult.SAVED, LocalCapResult.LIVE, LocalCapResult.UNCHANGED -> VERIFIED
    LocalCapResult.REFUSED -> REFUSED
    LocalCapResult.UNKNOWN -> UNCERTAIN
}

internal fun LocalSuperSeedingOutcome.recorded(): TransferActionResult = when (this) {
    LocalSuperSeedingOutcome.APPLIED, LocalSuperSeedingOutcome.APPLIED_NOT_SAVED -> VERIFIED
    LocalSuperSeedingOutcome.NOT_VERIFIED_SEED, LocalSuperSeedingOutcome.NOT_FOUND -> REFUSED
    LocalSuperSeedingOutcome.UNCONFIRMED -> UNCERTAIN
}

internal fun LocalUploadOnlyOutcome.recorded(): TransferActionResult = when (this) {
    LocalUploadOnlyOutcome.APPLIED, LocalUploadOnlyOutcome.APPLIED_NOT_SAVED, LocalUploadOnlyOutcome.OFF_HELD -> VERIFIED
    LocalUploadOnlyOutcome.NO_METADATA, LocalUploadOnlyOutcome.NOT_FOUND -> REFUSED
    LocalUploadOnlyOutcome.NOT_SAVED, LocalUploadOnlyOutcome.UNCONFIRMED -> UNCERTAIN
}

/** These setters cannot tell a refusal from an unconfirmed write, so false claims neither. */
internal fun recordedFlag(confirmed: Boolean): TransferActionResult = if (confirmed) VERIFIED else UNCERTAIN

internal fun LocalAddResult.recorded(): TransferActionResult = when (this) {
    is LocalAddResult.AddedStopped, is LocalAddResult.FetchingMetadata -> VERIFIED
    is LocalAddResult.Refused -> REFUSED
}

internal fun LocalDiscoveryOutcome.recorded(): TransferActionResult = when (this) {
    LocalDiscoveryOutcome.APPLIED, LocalDiscoveryOutcome.APPLIED_NOT_SAVED -> VERIFIED
    LocalDiscoveryOutcome.ENGINE_BLOCK, LocalDiscoveryOutcome.PRIVATE, LocalDiscoveryOutcome.NOT_FOUND -> REFUSED
    LocalDiscoveryOutcome.UNCONFIRMED -> UNCERTAIN
}

/** One change to this device's own engine settings rather than to a transfer. */
internal fun <T> deviceCommand(kind: TransferActionKind, result: (T) -> TransferActionResult, command: () -> T): T =
    TransferActionLog.blocking(EnvironmentSnapshots.LOCAL.value, kind, { ClientSettingRecord.WHOLE_CLIENT }, result, command)
