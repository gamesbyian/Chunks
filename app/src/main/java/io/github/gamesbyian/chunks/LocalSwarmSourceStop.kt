package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** Explicit source Stop only. No read authority, destination Stop or automatic continuation. */
internal object LocalSwarmSourceStop {
    data class Owner(val key: UnifiedTransferKey, val token: String, val place: String, val have: List<Boolean>, val stopped: Boolean)
    data class Review(val source: Owner, val target: Owner, val possible: Long, val memberPaths: List<String> = emptyList(),
                      val targetFile: LocalTransferFile? = null) {
        override fun toString() = "Local source Stop review"
    }
    enum class Result(private val messageMessage: Message) {
        REFUSED(message("local_swarm_source_stop.the_jobs_or_matching_pieces_changed_no",
            "The jobs or matching pieces changed. No source Stop was sent.")),
        UNCERTAIN(message("local_swarm_source_stop.could_not_confirm_the_source_stop_and",
            "Could not confirm the source Stop and saved pieces. Refresh both jobs before continuing.")),
        SAVED(message("local_swarm_source_stop.source_stopped_and_saved_refresh_and_search",
            "Source stopped and saved. Refresh and search again to check its bytes. Resume the source manually."));
        val message: String get() = messageMessage.text
    }

    private class Inventory(val owner: Owner, val plans: Map<String, StoppedPieceComparison>, val multiple: Boolean)

    private fun inspect(engine: LocalTorrentEngine, row: LocalTransferStatus, source: Boolean,
                        member: LocalTransferFile? = null): Inventory? {
        if (source && row.stopped || row.automaticallyManaged || row.waitingForSlot || row.stopsAfterCheck ||
            row.error != null || !row.metadataKnown || row.identityUnresolved || row.state != LocalTransferState.DOWNLOADING ||
            row.wantedBytes !in 1L..StoppedPieceComparison.SEARCH_LIMIT || row.doneBytes !in 0L until row.wantedBytes ||
            source && row.doneBytes == 0L) return null
        val key = UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val inventory = engine.readVerifiedFileInventory(row.infoHash,
            if (source || member != null) StoppedPieceComparison.MAX_MEMBERS else 1) ?: return null
        val files = inventory.files
        if (files.isEmpty() || files.any { !it.wanted || it.priority <= 0 } || files.sumOf { it.sizeBytes } != row.wantedBytes ||
            inventory.status.nativeReviewToken != row.nativeReviewToken || inventory.status.savePath != row.savePath) return null
        val bytes = engine.comparisonMetainfo(row.infoHash) ?: return null
        val have = engine.swarmSearchPieces(key.identity, row.nativeReviewToken, row.savePath) ?: return null
        // The checkpoint covers the whole source including padded members.
        if (have.all { it } || source && have.none { it }) return null
        val plans = if (member != null) {
            val owner = member.registration ?: return null
            if (source || !member.belongsTo(row) || member !in files || member.sizeBytes !in 1L..StoppedPieceComparison.SEARCH_LIMIT ||
                engine.fileRenamePlaceProblem(owner.place) != null) return null
            val plan = LocalStoppedSwarmReview.destinationPlans(engine, bytes, key.identity, files)
                ?.get(member)?.takeIf { it.reconstructible } ?: return null
            val start = plan.firstNativePiece
            if (start !in 0..(have.size - plan.count)) return null
            mapOf(member.path to plan)
        } else if (files.size == 1) {
            val plan = (if (source) StoppedPieceComparison.searchMetadata(bytes, key.identity)
                else StoppedPieceComparison.recovery(bytes, key.identity)) ?: return null
            val file = files.single()
            if (plan.name != file.path || plan.size.toLong() != file.sizeBytes || plan.count != have.size) return null
            if (!source && (file.doneBytes != row.doneBytes ||
                    plan.missingBytes(have)?.toLong() != row.wantedBytes - row.doneBytes)) return null
            mapOf(file.path to plan)
        } else {
            if (!source) return null
            val job = LocalStoppedSwarmReview.Job(key, row.nativeReviewToken, row.savePath, row.name, row.wantedBytes)
            val members = LocalStoppedSwarmReview.memberPlans(engine, bytes, job, files) ?: return null
            members.mapKeys { it.key.path }.takeIf { it.size == members.size } ?: return null
        }
        return Inventory(Owner(key, row.nativeReviewToken, row.savePath, have, row.stopped), plans, files.size > 1)
    }

    fun review(engine: LocalTorrentEngine, target: UnifiedTransferObservation, input: String,
               member: LocalTransferFile? = null, current: () -> Boolean): Review? {
        if (!current() || target.started == null || target.localIdentityUnresolved) return null
        val topics = LocalStoppedSwarmReview.sourceTopics(input) ?: return null
        val source = engine.baseInventory().singleOrNull { row ->
            val identity = row.verifiedV2Identity ?: TorrentIdentity(row.infoHash, null)
            (topics.v1 == null || topics.v1 == identity.v1) && (topics.v2 == null || topics.v2 == identity.v2)
        } ?: return null
        if (source.infoHash == target.key.identity.legacyLocator() || !current()) return null
        return compare(engine, target, source, member)?.takeIf { current() }
    }

    private fun compare(engine: LocalTorrentEngine, target: UnifiedTransferObservation, source: LocalTransferStatus,
                        member: LocalTransferFile?): Review? {
        val row = engine.status(target.key.identity.legacyLocator())?.takeIf(target::matchesLocalLifecycle) ?: return null
        val left = inspect(engine, source, source = true) ?: return null
        val right = inspect(engine, row, source = false, member = member) ?: return null
        val destination = right.plans.values.single()
        val offset = destination.firstNativePiece
        val targetHave = right.owner.have.subList(offset, offset + destination.count)
        val members = mutableListOf<String>()
        val matches = java.util.BitSet()
        for ((path, donor) in left.plans) {
            val first = donor.firstNativePiece
            if (first !in 0..(left.owner.have.size - donor.count)) return null
            val have = left.owner.have.subList(first, first + donor.count)
            val bits = destination.suggestedPieces(donor, have, targetHave)
            // With no verified target bytes a single selectable member must cover
            // everything. Never pause a job on a union of unselectable members.
            if (member != null && bits.cardinality() != targetHave.count { !it }) continue
            if (bits.isEmpty || targetHave.none { it } && bits.cardinality() != destination.count) continue
            if (left.multiple) members += path
            matches.or(bits)
        }
        if (matches.isEmpty) return null
        val possible = destination.coverage(targetHave, listOf(matches), null)?.matched ?: return null
        return Review(left.owner, right.owner, possible, members, member)
    }

    fun stop(engine: LocalTorrentEngine, target: UnifiedTransferObservation, reviewed: Review,
             current: () -> Boolean): Result {
        if (!current()) return Result.REFUSED
        val owner = reviewed.source
        val live = engine.status(owner.key.identity.legacyLocator()) ?: return Result.REFUSED
        val paused = engine.pauseIfMatching(live) {
            current() && compare(engine, target, it, reviewed.targetFile) == reviewed && current()
        }
        if (paused.outcome == LocalCommandOutcome.REFUSED) return Result.REFUSED
        val row = paused.status ?: return Result.UNCERTAIN
        if (paused.outcome != LocalCommandOutcome.VERIFIED || !row.stopped || row.nativeReviewToken != owner.token ||
            row.savePath != owner.place || UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row) != owner.key ||
            !engine.saveReviewedStop(row)) return Result.UNCERTAIN
        val have = engine.swarmSearchPieces(owner.key.identity, owner.token, owner.place) ?: return Result.UNCERTAIN
        if (have.size != owner.have.size || have.indices.any { owner.have[it] && !have[it] } ||
            !engine.checkpointStoppedSwarm(row, have)) return Result.UNCERTAIN
        return Result.SAVED
    }
}
