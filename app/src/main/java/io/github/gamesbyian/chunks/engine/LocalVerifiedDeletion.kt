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
        /** Require one complete original file and independently verify every byte on both reads. */
        fun check(engine: LocalTorrentEngine, row: LocalTransferStatus, target: java.io.File): LocalVerifiedDeletion? {
            val owner = row.verifiedV2Identity ?: return null
            if (owner.v1 != null || owner.v2 == null || !row.stopped || row.identityUnresolved ||
                !engine.registrationCurrent(row) || engine.readStoppedFilePriorities(row.infoHash, owner) == null) return null
            val file = engine.readVerifiedFileInventory(row.infoHash)?.files?.singleOrNull() ?: return null
            if (file.sizeBytes !in 1L..LocalArchivePiecePlan.CaptureBudget.MEMORY.selectedBytes ||
                file.doneBytes != file.sizeBytes || file.priority == 0) return null
            val plan = engine.readArchivePiecePlan(row.infoHash, row.nativeReviewToken, row.savePath, listOf(file))
                ?: return null
            val definition = plan.definition ?: return null
            if (definition.identity != owner || definition.files.size != 1 ||
                target != java.io.File(row.savePath, file.path)) return null
            val scope = LocalQueueDeletion.capture(listOf(target)) as? LocalQueueDeletion.Scope ?: return null
            if (scope.bytes != file.sizeBytes) return null
            DataInputStream(Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS)).use { input ->
                var position = 0L
                for (piece in plan.pieces) {
                    val proof = definition.piece(0, piece.index.toLong()) ?: return null
                    if (proof.offsetInFile != position || !proof.matchesBlocks { _, block, count ->
                            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                            input.readFully(block, 0, count)
                        }) return null
                    position += proof.length
                }
                if (position != scope.bytes || input.read() != -1) return null
            }
            if (engine.readStoppedFilePriorities(row.infoHash, owner) == null ||
                scope != LocalQueueDeletion.capture(listOf(target))) return null
            return LocalVerifiedDeletion(owner, row.nativeReviewToken, scope)
        }
    }
}
