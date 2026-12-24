package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalCrossSeedComparison.Verification
import io.github.gamesbyian.chunks.LocalCrossSeedComparison.VerificationTicket
import io.github.gamesbyian.chunks.engine.LocalFolderHistory
import io.github.gamesbyian.chunks.engine.LocalFolderHistory.CandidateResult
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.conflictsWithLocal
import java.io.File

/** A copy proposal only. No Add, switch, mapping change, shared backing or deletion authority. */
internal object LocalCandidateCopy {
    fun supported(ticket: VerificationTicket): Boolean {
        return ticket.publicPair && ticket.length in 1..LocalPinnedPayloadRead.MAX_BYTES && (ticket.recut != null || ticket.candidatePaths() != null) &&
            !ticket.source.owner().identity.conflictsWithLocal(ticket.candidateIdentity)
    }

    /** Null when the candidate uses the source's own paths; otherwise its reviewed names. */
    fun renamed(ticket: VerificationTicket): Map<String, String>? =
        ticket.candidatePaths()?.takeIf { paths -> paths.any { (from, to) -> from != to } }

    fun run(engine: LocalTorrentEngine, ticket: VerificationTicket, destination: File,
            history: LocalFolderHistory, cancelled: () -> Boolean, progress: (Long) -> Unit): CandidateResult {
        if (!supported(ticket) || cancelled()) return CandidateResult.REFUSED
        val owner = ticket.source.owner()
        val hash = owner.identity.legacyLocator()
        val port = EngineLocalDetailsPort(engine)
        fun current(): Boolean = synchronized(engine) {
            val row = engine.status(hash) ?: return false
            ticket.source.current(row) && row.stopped && row.error == null && !row.automaticallyManaged &&
                !row.waitingForSlot && !row.stopsAfterCheck && row.progressPpm == 1_000_000 &&
                engine.registrationCurrent(row) && engine.completeIdentityInventory()?.all { key ->
                    engine.readVerifiedInfohashes(key)?.identity?.conflictsWithLocal(ticket.candidateIdentity) == false
                } == true
        }
        if (!current() || destination.canonicalFile != destination ||
            LocalCrossSeedComparison.verify(port, hash, ticket, cancelled) != Verification.MATCH ||
            cancelled() || !current()) return CandidateResult.REFUSED
        return history.candidate(owner, destination, ticket.candidateIdentity) {
            val renamed = renamed(ticket)
            // The ticket maps metadata names. Only a fresh exact native registration
            // can resolve them to physical sources. An independent copy is never a move.
            val physical = port.files(hash) ?: return@candidate CandidateResult.REFUSED
            val declared = port.declaredRelinkRoster(owner, physical) ?: return@candidate CandidateResult.REFUSED
            if (!current()) return@candidate CandidateResult.REFUSED
            val recut = ticket.recut
            val (_, result) = if (recut != null) {
                val files = ticket.candidateMembers.filterNot { it.padding }
                if (physical.size != recut.source.size) return@candidate CandidateResult.REFUSED
                engine.copyReviewedPayload(hash, destination, cancelled, progress, owner,
                    recut = LocalPayloadCopy.Recut(recut.source.map { physical[it].path },
                        recut.candidate.map { files[it].path to files[it].sizeBytes }))
            }
            else {
                val paths = ticket.candidatePaths() ?: return@candidate CandidateResult.REFUSED
                val targets = declared.indices.associate { i ->
                    physical[i].path to (paths[declared[i].path] ?: return@candidate CandidateResult.REFUSED)
                }
                if (targets.size != paths.size) return@candidate CandidateResult.REFUSED
                engine.copyReviewedPayload(hash, destination, cancelled, progress, owner, targets)
            }
            when (result) {
                is LocalPayloadCopy.Result.Refused -> CandidateResult.REFUSED
                is LocalPayloadCopy.Result.Stopped ->
                    if (result.cleaned) CandidateResult.CLEANED else CandidateResult.REMAINS
                is LocalPayloadCopy.Result.Copied -> {
                    val from = File(owner.place).toPath()
                    val to = destination.toPath()
                    val verified = result.destination == destination && !cancelled() && current() &&
                        LocalCrossSeedComparison.verifyAt(port, hash, ticket, destination, cancelled, renamed) == Verification.MATCH &&
                        result.created.all { !cancelled() && LocalPayloadCopy.intact(to, it) } &&
                        result.originals.all { !cancelled() && LocalPayloadCopy.originalIntact(from, it) } &&
                        !cancelled() && current()
                    if (verified) CandidateResult.VERIFIED else CandidateResult.REMAINS
                }
            }
        }
    }
}
