package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/** In-memory confirmation only. No persistence or automatic replay of a destructive command. */
internal data class LocalVerifiedDeletion(
    val identity: TorrentIdentity,
    val registration: String,
    val scope: LocalQueueDeletion.Scope
) {
    override fun toString() = "Verified removal review (private)"

    companion object {
        const val MAX_FILES = 32
        /** What the piece plan holds in memory. */
        const val MAX_BYTES = 8L * 1024 * 1024

        /** Require a complete original roster and independently verify every byte on both reads. */
        fun check(engine: LocalTorrentEngine, row: LocalTransferStatus, targets: List<java.io.File>): LocalVerifiedDeletion? {
            val owner = row.verifiedV2Identity ?: return null
            if (owner.v1 != null || owner.v2 == null || !row.stopped || row.identityUnresolved ||
                !engine.registrationCurrent(row) || engine.readStoppedFilePriorities(row.infoHash, owner) == null) return null
            if (targets.size !in 1..MAX_FILES) return null
            val files = engine.readVerifiedFileInventory(row.infoHash, MAX_FILES)?.files ?: return null
            if (files.map { java.io.File(row.savePath, it.path) } != targets) return null
            val plan = engine.readArchivePiecePlan(row.infoHash, row.nativeReviewToken, row.savePath, files)
                ?: return null
            val definition = plan.definition ?: return null
            if (definition.identity != owner || definition.files.size != files.size || plan.selected != files) return null
            val scope = LocalQueueDeletion.capture(targets) as? LocalQueueDeletion.Scope ?: return null
            val members = plan.pieces.groupBy { it.member }
            if (members.keys != files.indices.toSet()) return null
            for ((index, target) in targets.withIndex()) {
                if (scope.files[index].bytes != files[index].sizeBytes) return null
                DataInputStream(Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS)).use { input ->
                    var position = 0L
                    // Native piece numbering includes virtual padding. Merkle proofs restart at each file.
                    for ((local, piece) in members.getValue(index).withIndex()) {
                        val proof = definition.piece(index, local.toLong()) ?: return null
                        val slice = piece.slices.singleOrNull() ?: return null
                        if (slice.file != files[index] || slice.offset != position || slice.length != proof.length ||
                            proof.offsetInFile != position || !proof.matchesBlocks { _, block, count ->
                                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                                input.readFully(block, 0, count)
                            }) return null
                        position += proof.length
                    }
                    if (position != files[index].sizeBytes || input.read() != -1) return null
                }
            }
            if (engine.readStoppedFilePriorities(row.infoHash, owner) == null ||
                scope != LocalQueueDeletion.capture(targets)) return null
            return LocalVerifiedDeletion(owner, row.nativeReviewToken, scope)
        }
    }
}
