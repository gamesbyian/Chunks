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
    if (source != match.source) return LocalSwarmHandoff.REFUSED
    return stopForSwarmReview(target, listOf(match), current)
}

internal fun LocalTorrentEngine.stopForSwarmReview(
    target: UnifiedTransferObservation, selected: List<LocalStoppedSwarmReview.Suggestion>, current: () -> Boolean
): LocalSwarmHandoff {
    val refused = LocalSwarmHandoff.REFUSED
    if (selected.size !in 1..LocalStoppedSwarmReview.MAX_BYTE_CHECKS) return refused
    val sources = selected.map { it.source }
    val proofs = selected.map { it.stopEvidence ?: return refused }
    if (!LocalStoppedSwarmReview.distinctFiles(sources) || selected.any { it.bytes <= 0 } ||
        sources.sumOf { it.readSize } > StoppedPieceComparison.LIMIT ||
        sources.size > 1 && selected.any { it.additional <= 0 }) return refused
    fun stillEligible() = sources.all { it in LocalStoppedSwarmReview.choices(this, it.copy(member = null)) }
    val matchedBytes = if (selected.size == 1) selected.single().bytes.toLong() else selected.sumOf { it.additional.toLong() }
    val uncertain = LocalSwarmHandoff.UNCERTAIN
    val member = proofs.first().member
    val limit = if (member == null) StoppedPieceComparison.LIMIT else StoppedPieceComparison.SEARCH_LIMIT
    if (!current() || target.started != true || sources.any { target.key == it.key } || target.localIdentityUnresolved ||
        (target.sizeBytes ?: 0L) !in 1L..limit.toLong()) return refused
    val hash = target.key.identity.legacyLocator()
    fun eligible(row: LocalTransferStatus) = target.matchesLocalLifecycle(row) &&
        row.state == LocalTransferState.DOWNLOADING && row.error == null && !row.stopsAfterCheck &&
        !row.waitingForSlot && row.wantedBytes == target.sizeBytes && row.doneBytes in 0L until row.wantedBytes &&
        (row.doneBytes > 0L || matchedBytes == row.wantedBytes)
    val roster = readVerifiedFileInventory(hash, if (member == null) 1 else StoppedPieceComparison.MAX_MEMBERS)
        ?: return refused
    if (!eligible(roster.status) || !stillEligible()) return refused
    val definition = comparisonMetainfo(hash) ?: return refused
    val file = member ?: roster.files.singleOrNull() ?: return refused
    if (!file.wanted || file.sizeBytes !in 1L..StoppedPieceComparison.LIMIT.toLong()) return refused
    val plan = if (member == null) {
        if (file.sizeBytes != target.sizeBytes) return refused
        StoppedPieceComparison.review(definition, target.key.identity)?.takeIf { it.name == file.path }
    } else {
        val owner = member.registration ?: return refused
        if (!member.belongsTo(target) || member !in roster.files || fileRenamePlaceProblem(owner.place) != null ||
            roster.files.any { !it.wanted || it != member && it.doneBytes != it.sizeBytes } ||
            roster.files.sumOf { it.sizeBytes } != target.sizeBytes ||
            declaredRelinkRoster(owner, roster.files) != roster.files) return refused
        val disk = LocalFileDiskCheck.check(java.io.File(owner.place), roster.files).results
        if (disk.size != roster.files.size || disk.zip(roster.files).any { (entry, file) ->
                entry.status != LocalFileDiskCheck.Status.PRESENT && (file != member ||
                    entry.status != LocalFileDiskCheck.Status.PARTIAL &&
                    !(entry.status == LocalFileDiskCheck.Status.NOT_STARTED && member.doneBytes == 0L))
            }) return refused
        StoppedPieceComparison.donors(definition, target.key.identity, roster.files,
            metadataOnly = true, destination = true)?.get(member)
    } ?: return refused
    if (plan.size.toLong() != file.sizeBytes ||
        (member != null || proofs.size > 1) && !proofs.first().covers(plan, proofs)) return refused
    if (roster.status.doneBytes == 0L) {
        val disk = LocalFileDiskCheck.check(java.io.File(roster.status.savePath), listOf(file))
            .results.singleOrNull() ?: return refused
        if (disk.status !in setOf(LocalFileDiskCheck.Status.NOT_STARTED, LocalFileDiskCheck.Status.PRESENT,
                LocalFileDiskCheck.Status.PARTIAL)) return refused
    }
    val paused = pauseIfMatching(roster.status) {
        eligible(it) && current() && proofs.indices.all { index -> proofs[index].current(this, it, sources[index]) } && current()
    }
    if (paused.outcome == LocalCommandOutcome.REFUSED) return refused
    val row = paused.status
    if (paused.outcome != LocalCommandOutcome.VERIFIED || row == null || !row.stopped ||
        !target.copy(started = false).matchesLocalLifecycle(row)) return uncertain
    // Even a last-moment completion or changed donor must not lose the requested Stop.
    if (!saveReviewedStop(row)) return uncertain
    val stopped = LocalSwarmHandoff.STOPPED
    val pieces = swarmSearchPieces(target.key.identity, row.nativeReviewToken, row.savePath) ?: return stopped
    if (pieces.all { it } || member == null && (LocalStoppedSwarmReview.job(row) == null || pieces.size != plan.count))
        return stopped
    if (member != null && (plan.firstNativePiece !in 0..(pieces.size - plan.count) ||
        pieces.indices.any { it !in plan.firstNativePiece until plan.firstNativePiece + plan.count && !pieces[it] }))
        return stopped
    if (pieces.none { it } && matchedBytes != row.wantedBytes) return stopped
    if (!checkpointStoppedSwarm(row, pieces)) return uncertain
    return if (registrationStillStopped(row) && current() &&
        stillEligible()) LocalSwarmHandoff.READY
    else stopped
}
