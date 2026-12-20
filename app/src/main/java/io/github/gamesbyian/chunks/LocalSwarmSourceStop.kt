package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/** Explicit source Stop only. No read authority, destination Stop or automatic continuation. */
internal object LocalSwarmSourceStop {
    data class Owner(val key: UnifiedTransferKey, val token: String, val place: String, val have: List<Boolean>)
    data class Review(val source: Owner, val target: Owner, val possible: Int) {
        override fun toString() = "Local source Stop review"
    }
    enum class Result(val message: String) {
        REFUSED("The jobs or matching pieces changed. No source Stop was sent."),
        UNCERTAIN("Could not confirm the source Stop and saved pieces. Refresh both jobs before continuing."),
        SAVED("Source stopped and saved. Refresh and search again to check its bytes. Resume the source manually.")
    }

    private fun inspect(engine: LocalTorrentEngine, row: LocalTransferStatus): Pair<Owner, StoppedPieceComparison>? {
        if (row.stopped || row.automaticallyManaged || row.waitingForSlot || row.stopsAfterCheck ||
            row.error != null || !row.metadataKnown || row.identityUnresolved || row.state != LocalTransferState.DOWNLOADING ||
            row.wantedBytes !in 1L..StoppedPieceComparison.LIMIT.toLong() || row.doneBytes !in 1L until row.wantedBytes) return null
        val key = UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val inventory = engine.readVerifiedFileInventory(row.infoHash, 1) ?: return null
        val file = inventory.files.singleOrNull() ?: return null
        if (!file.wanted || file.sizeBytes != row.wantedBytes || inventory.status.nativeReviewToken != row.nativeReviewToken ||
            inventory.status.savePath != row.savePath) return null
        val plan = StoppedPieceComparison.review(engine.comparisonMetainfo(row.infoHash) ?: return null, key.identity)
            ?: return null
        if (plan.name != file.path || plan.size.toLong() != file.sizeBytes) return null
        val have = engine.swarmSearchPieces(key.identity, row.nativeReviewToken, row.savePath) ?: return null
        if (have.size != plan.count || have.none { it } || have.all { it }) return null
        return Owner(key, row.nativeReviewToken, row.savePath, have) to plan
    }

    fun review(engine: LocalTorrentEngine, target: UnifiedTransferObservation, input: String,
               current: () -> Boolean): Review? {
        if (!current() || target.started != true || target.localIdentityUnresolved) return null
        val topics = LocalStoppedSwarmReview.sourceTopics(input) ?: return null
        val source = engine.list().singleOrNull { row ->
            val identity = row.verifiedV2Identity ?: TorrentIdentity(row.infoHash, null)
            (topics.v1 == null || topics.v1 == identity.v1) && (topics.v2 == null || topics.v2 == identity.v2)
        } ?: return null
        if (source.infoHash == target.key.identity.legacyLocator() || !current()) return null
        return compare(engine, target, source)?.takeIf { current() }
    }

    private fun compare(engine: LocalTorrentEngine, target: UnifiedTransferObservation, source: LocalTransferStatus): Review? {
        val row = engine.status(target.key.identity.legacyLocator())?.takeIf(target::matchesLocalLifecycle) ?: return null
        val (left, donor) = inspect(engine, source) ?: return null
        val (right, destination) = inspect(engine, row) ?: return null
        val bits = destination.suggestedPieces(donor, left.have, right.have)
        if (bits.isEmpty) return null
        val possible = destination.coverage(right.have, listOf(bits), null)?.matched ?: return null
        return Review(left, right, possible)
    }

    fun stop(engine: LocalTorrentEngine, target: UnifiedTransferObservation, reviewed: Review,
             current: () -> Boolean): Result {
        if (!current()) return Result.REFUSED
        val owner = reviewed.source
        val live = engine.status(owner.key.identity.legacyLocator()) ?: return Result.REFUSED
        val paused = engine.pauseIfMatching(live) {
            current() && compare(engine, target, it) == reviewed && current()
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
