package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalCrossSeedComparison.Verification
import io.github.gamesbyian.chunks.LocalCrossSeedComparison.VerificationTicket
import io.github.gamesbyian.chunks.engine.LocalFolderHistory
import io.github.gamesbyian.chunks.engine.LocalFolderHistory.CandidateResult
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.File

/** A copy proposal only. No Add, switch, mapping change, shared backing or deletion authority. */
internal object LocalCandidateCopy {
    fun supported(ticket: VerificationTicket): Boolean {
        val source = ticket.members.filterNot { it.padding }
        val target = ticket.candidateMembers.filterNot { it.padding }
        return ticket.publicPair && ticket.length in 1..64L * 1024 * 1024 &&
            source == target && ticket.candidateSourceOrdinals.filterNotNull() == source.indices.toList() &&
            ticket.source.owner().identity.legacyLocator() != ticket.candidateIdentity.legacyLocator()
    }

    fun run(engine: LocalTorrentEngine, ticket: VerificationTicket, destination: File,
            history: LocalFolderHistory, cancelled: () -> Boolean, progress: (Long) -> Unit): CandidateResult {
        if (!supported(ticket) || cancelled()) return CandidateResult.REFUSED
        val owner = ticket.source.owner()
        val hash = owner.identity.legacyLocator()
        val port = EngineLocalDetailsPort(engine)
        fun current(): Boolean {
            val row = engine.status(hash) ?: return false
            return ticket.source.current(row) && row.stopped && row.error == null && !row.automaticallyManaged &&
                !row.waitingForSlot && !row.stopsAfterCheck && row.progressPpm == 1_000_000 &&
                engine.registrationCurrent(row) && engine.completeIdentityInventory()?.let {
                    ticket.candidateIdentity.legacyLocator() !in it
                } == true
        }
        if (!current() || destination.canonicalFile != destination ||
            LocalCrossSeedComparison.verify(port, hash, ticket, cancelled) != Verification.MATCH ||
            cancelled() || !current()) return CandidateResult.REFUSED
        return history.candidate(owner, destination, ticket.candidateIdentity) {
            val (_, result) = engine.copyReviewedPayload(hash, destination, cancelled, progress, owner)
            when (result) {
                is LocalPayloadCopy.Result.Refused -> CandidateResult.REFUSED
                is LocalPayloadCopy.Result.Stopped ->
                    if (result.cleaned) CandidateResult.CLEANED else CandidateResult.REMAINS
                is LocalPayloadCopy.Result.Copied -> {
                    val from = File(owner.place).toPath()
                    val to = destination.toPath()
                    val verified = result.destination == destination && !cancelled() && current() &&
                        LocalCrossSeedComparison.verifyAt(port, hash, ticket, destination, cancelled) == Verification.MATCH &&
                        result.created.all { !cancelled() && LocalPayloadCopy.intact(to, it) } &&
                        result.originals.all { !cancelled() && LocalPayloadCopy.originalIntact(from, it) } &&
                        !cancelled() && current()
                    if (verified) CandidateResult.VERIFIED else CandidateResult.REMAINS
                }
            }
        }
    }
}
