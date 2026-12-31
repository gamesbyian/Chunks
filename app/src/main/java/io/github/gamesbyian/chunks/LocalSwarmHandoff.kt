package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** Stop only. A fresh comparison must acquire its own pinned files and copy approval. */
internal enum class LocalSwarmHandoff(private val messageMessage: Message) {
    REFUSED(message("local_swarm_handoff.the_selected_jobs_are_no_longer_eligible",
        "The selected jobs are no longer eligible. No Stop was sent.")),
    UNCERTAIN(message("local_swarm_handoff.stop_or_its_saved_state_could_not",
        "Stop or its saved state could not be confirmed. Refresh before continuing. Nothing was copied.")),
    STOPPED(message("local_swarm_handoff.destination_stopped_refresh_and_check_the_files",
        "Destination stopped. Refresh and check the files again before comparing. Nothing was copied.")),
    READY(message("local_swarm_handoff.destination_stopped_the_saved_pieces_match_the",
        "Destination stopped. The saved pieces match the native check. Refresh to review the selected source. Nothing was copied."));
    val message: String get() = messageMessage.text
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
        sources.sumOf { it.readSize } > 2L * StoppedPieceComparison.SEARCH_LIMIT ||
        sources.size > 1 && selected.any { it.additional <= 0 }) return refused
    fun stillEligible() = LocalStoppedSwarmReview.choicesStillCurrent(this, sources)
    val matchedBytes = if (selected.size == 1) selected.single().bytes.toLong() else selected.sumOf { it.additional.toLong() }
    val uncertain = LocalSwarmHandoff.UNCERTAIN
    val member = proofs.first().member
    if (!current() || target.started != true || sources.any { target.key == it.key } || target.localIdentityUnresolved ||
        (target.sizeBytes ?: 0L) !in 1L..StoppedPieceComparison.SEARCH_LIMIT) return refused
    val hash = target.key.identity.legacyLocator()
    fun eligible(row: LocalTransferStatus) = target.matchesLocalLifecycle(row) &&
        row.state == LocalTransferState.DOWNLOADING && row.error == null && !row.stopsAfterCheck &&
        !row.waitingForSlot && row.wantedBytes == target.sizeBytes && row.doneBytes in 0L until row.wantedBytes &&
        (row.doneBytes > 0L || member != null || matchedBytes == row.wantedBytes)
    val roster = readVerifiedFileInventory(hash, if (member == null) 1 else StoppedPieceComparison.MAX_MEMBERS)
        ?: return refused
    if (!eligible(roster.status) || !stillEligible()) return refused
    val definition = comparisonMetainfo(hash) ?: return refused
    val file = member ?: roster.files.singleOrNull() ?: return refused
    if (!file.wanted || file.sizeBytes !in 1L..StoppedPieceComparison.SEARCH_LIMIT) return refused
    val plan = if (member == null) {
        if (file.sizeBytes != target.sizeBytes) return refused
        StoppedPieceComparison.recovery(definition, target.key.identity)?.takeIf { it.name == file.path }
    } else {
        val owner = member.registration ?: return refused
        if (!member.belongsTo(target) || member !in roster.files || fileRenamePlaceProblem(owner.place) != null ||
            roster.files.any { !it.wanted } || roster.files.sumOf { it.sizeBytes } != target.sizeBytes) return refused
        val disk = LocalFileDiskCheck.check(java.io.File(owner.place), roster.files).results
        if (disk.size != roster.files.size || disk.zip(roster.files).any { (entry, file) ->
                entry.status != LocalFileDiskCheck.Status.PRESENT && (file.doneBytes == file.sizeBytes && file.sizeBytes > 0L ||
                    entry.status != LocalFileDiskCheck.Status.PARTIAL &&
                    !(entry.status == LocalFileDiskCheck.Status.NOT_STARTED && file.doneBytes == 0L))
            }) return refused
        LocalStoppedSwarmReview.destinationPlans(this, definition, target.key.identity, roster.files)
            ?.get(member)?.takeIf { it.reconstructible }
    } ?: return refused
    if (plan.size.toLong() != file.sizeBytes ||
        (member != null || proofs.size > 1) && !proofs.first().covers(plan, proofs)) return refused
    if (roster.status.doneBytes == 0L) {
        val disk = LocalFileDiskCheck.check(java.io.File(roster.status.savePath), file)
        if (disk.status !in setOf(LocalFileDiskCheck.Status.NOT_STARTED, LocalFileDiskCheck.Status.PRESENT,
                LocalFileDiskCheck.Status.PARTIAL)) return refused
    }
    val paused = pauseIfMatching(roster.status) {
        eligible(it) && current() && LocalStoppedSwarmReview.StopEvidence.current(this, it, sources, proofs) && current()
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
        (plan.firstNativePiece until plan.firstNativePiece + plan.count).all { pieces[it] })) return stopped
    if (member == null && pieces.none { it } && matchedBytes != row.wantedBytes) return stopped
    if (!checkpointStoppedSwarm(row, pieces)) return uncertain
    return if (registrationStillStopped(row) && current() &&
        stillEligible()) LocalSwarmHandoff.READY
    else stopped
}
