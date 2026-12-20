package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/** Stop only. A fresh comparison must acquire its own pinned files and copy approval. */
internal enum class LocalSwarmHandoff(val message: String) {
    REFUSED("The selected jobs are no longer eligible. No Stop was sent."),
    UNCERTAIN("Stop or its saved state could not be confirmed. Refresh before continuing. Nothing was copied."),
    STOPPED("Destination stopped. Refresh and check the files again before comparing. Nothing was copied."),
    READY("Destination stopped. The saved pieces match the native check. Refresh to review the selected source. Nothing was copied.")
}

internal fun LocalTorrentEngine.stopForSwarmReview(
    target: UnifiedTransferObservation, source: LocalStoppedSwarmReview.Job,
    match: LocalStoppedSwarmReview.Suggestion, current: () -> Boolean
): LocalSwarmHandoff {
    val refused = LocalSwarmHandoff.REFUSED
    val proof = match.stopEvidence ?: return refused
    if (match.source != source || match.bytes <= 0) return refused
    val matchedBytes = match.bytes.toLong()
    val uncertain = LocalSwarmHandoff.UNCERTAIN
    if (!current() || target.started != true || target.key == source.key || target.localIdentityUnresolved ||
        (target.sizeBytes ?: 0L) !in 1L..StoppedPieceComparison.LIMIT.toLong()) return refused
    val hash = target.key.identity.legacyLocator()
    fun eligible(row: LocalTransferStatus) = target.matchesLocalLifecycle(row) &&
        row.state == LocalTransferState.DOWNLOADING && row.error == null && !row.stopsAfterCheck &&
        !row.waitingForSlot && row.wantedBytes == target.sizeBytes && row.doneBytes in 0L until row.wantedBytes &&
        (row.doneBytes > 0L || matchedBytes == row.wantedBytes)
    val roster = readVerifiedFileInventory(hash, 1) ?: return refused
    val file = roster.files.singleOrNull() ?: return refused
    if (!eligible(roster.status) || !file.wanted || file.sizeBytes != target.sizeBytes ||
        source !in LocalStoppedSwarmReview.choices(this, source.copy(member = null))) return refused
    val plan = StoppedPieceComparison.review(comparisonMetainfo(hash) ?: return refused, target.key.identity)
        ?: return refused
    if (plan.name != file.path || plan.size.toLong() != file.sizeBytes) return refused
    if (roster.status.doneBytes == 0L) {
        val disk = LocalFileDiskCheck.check(java.io.File(roster.status.savePath), listOf(file))
            .results.singleOrNull() ?: return refused
        if ((disk.observedBytes ?: 0L) <= 0L ||
            disk.status != LocalFileDiskCheck.Status.PRESENT && disk.status != LocalFileDiskCheck.Status.PARTIAL) return refused
    }
    val paused = pauseIfMatching(roster.status) {
        eligible(it) && current() && proof.current(this, it, source) && current()
    }
    if (paused.outcome == LocalCommandOutcome.REFUSED) return refused
    val row = paused.status
    if (paused.outcome != LocalCommandOutcome.VERIFIED || row == null || !row.stopped ||
        !target.copy(started = false).matchesLocalLifecycle(row)) return uncertain
    // Even a last-moment completion or changed donor must not lose the requested Stop.
    if (!saveReviewedStop(row)) return uncertain
    val stopped = LocalSwarmHandoff.STOPPED
    val job = LocalStoppedSwarmReview.job(row) ?: return stopped
    val pieces = swarmSearchPieces(job.key.identity, job.token, job.place) ?: return stopped
    if (pieces.size != plan.count || pieces.all { it }) return stopped
    if (pieces.none { it } && matchedBytes != row.wantedBytes) return stopped
    if (!checkpointStoppedSwarm(row, pieces)) return uncertain
    return if (registrationStillStopped(row) && current() &&
        source in LocalStoppedSwarmReview.choices(this, source.copy(member = null))) LocalSwarmHandoff.READY
    else stopped
}
