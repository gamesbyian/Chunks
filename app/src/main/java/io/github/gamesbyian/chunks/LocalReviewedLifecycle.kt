package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.LocalBatchLifecycle
import io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/** Keep the selected registrations through dispatch and the shared post-Stop save budget. */
internal fun LocalTorrentEngine.runReviewedBatch(
    rows: List<LocalTransferStatus>, selected: List<String>, start: Boolean
): Pair<LocalBatchLifecycle.Report?, Int> {
    val reviewed = rows.associateBy { it.infoHash }
    if (rows.size != selected.size || reviewed.size != rows.size || reviewed.keys != selected.toSet())
        return null to 0
    val stopped = mutableListOf<LocalTransferStatus>()
    val report = try {
        LocalBatchLifecycle.run(rows.map { LocalBatchLifecycle.Target(it.infoHash, it.stopped) }, start) { hash, wanted ->
            val result = toggleReviewed(reviewed.getValue(hash))
            if (!wanted && result.outcome == LocalCommandOutcome.VERIFIED) stopped += requireNotNull(result.status)
            result.outcome
        }
    } catch (_: IllegalArgumentException) { return null to 0 }
    val budget = LocalStoppedCheckpointBudget()
    return report to stopped.count { row ->
        !budget.confirm(row.infoHash) { _, timeout -> saveReviewedStop(row, timeout) }
    }
}

/** Combined observations keep a process-only registration alongside the portable identity. */
internal fun UnifiedTransferObservation.matchesLocalLifecycle(row: LocalTransferStatus): Boolean =
    key.environment == EnvironmentSnapshots.LOCAL && !localRegistration.isNullOrBlank() &&
        localRegistration == row.nativeReviewToken && reportedSaveFolder == row.savePath &&
        metadataPending == !row.metadataKnown && localIdentityUnresolved == (row.identityUnresolved || !row.metadataKnown) &&
        started == !row.stopped && key == UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row)

/** The file read can race a remove and re-add after the parent inventory was displayed. */
internal fun LocalTransferFile.belongsTo(row: UnifiedTransferObservation): Boolean =
    registration != null && row.key.environment == EnvironmentSnapshots.LOCAL &&
        !row.localIdentityUnresolved && row.metadataPending == false &&
        row.key.identity == registration.identity && row.localRegistration == registration.token &&
        row.reportedSaveFolder == registration.place

internal fun LocalTransferFile.belongsTo(row: LocalTransferStatus): Boolean =
    registration != null && localTransferKey(row)?.identity == registration.identity &&
        row.nativeReviewToken == registration.token && row.savePath == registration.place

/** Resolve the reviewed Place again after the asynchronous command acquires the mutation fence. */
internal fun LocalTorrentEngine.recheckDetail(expected: UnifiedTransferObservation): LocalCommandResult {
    val refused = LocalCommandResult(LocalCommandOutcome.REFUSED, null)
    if (expected.key.environment != EnvironmentSnapshots.LOCAL || expected.started != false ||
        expected.metadataPending != false || expected.localIdentityUnresolved) return refused
    val id = expected.key.identity
    val row = (if (id.v2 != null) exactStatus(id) else exactStatus(id.legacyLocator())) ?: return refused
    if (!expected.matchesLocalLifecycle(row)) return refused
    return recheckRegistration(row)
}
