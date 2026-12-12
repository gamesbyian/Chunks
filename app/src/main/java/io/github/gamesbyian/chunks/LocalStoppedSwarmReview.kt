package io.github.gamesbyian.chunks

import android.system.Os
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.File
import kotlinx.coroutines.CancellationException

/** Read-only review. No locks or writer guarantees survive the sample. */
internal object LocalStoppedSwarmReview {
    data class Job(val key: UnifiedTransferKey, val token: String, val place: String, val name: String, val size: Long) {
        override fun toString() = "Stopped Local job"
    }

    fun job(row: LocalTransferStatus): Job? {
        if (!row.stopped || row.automaticallyManaged || row.waitingForSlot || row.stopsAfterCheck || !row.metadataKnown || row.error != null ||
            row.state != LocalTransferState.DOWNLOADING || row.nativeReviewToken.isBlank() ||
            row.wantedBytes !in 1L..StoppedPieceComparison.LIMIT.toLong() || !File(row.savePath).isAbsolute ||
            row.doneBytes !in 0 until row.wantedBytes || row.verifiedV2Identity?.let { it.v1 == null } == true)
            return null
        return Job(UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row), row.nativeReviewToken,
            row.savePath, row.name, row.wantedBytes)
    }

    private class Sample(val job: Job, val plan: StoppedPieceComparison, val file: LocalTransferFile,
                         val have: List<Boolean>, val physical: LocalPinnedReadIdentity) {
        val root = File(job.place)
        val backing = File(root, file.path)
        fun unchanged(other: Sample?) = other != null && job == other.job && file == other.file &&
            have == other.have && physical == other.physical
    }

    private fun sample(engine: LocalTorrentEngine, expected: Job): Sample? {
        val key = expected.key
        val hash = key.infoHash
        val registration = engine.readVerifiedInfohashes(hash) ?: return null
        if (registration.identity != key.identity || registration.nativeRegistration != expected.token) return null
        val inventory = engine.readVerifiedFileInventory(hash, 1) ?: return null
        if (job(inventory.status) != expected) return null
        val file = inventory.files.singleOrNull() ?: return null
        val definition = engine.comparisonMetainfo(hash) ?: return null
        val plan = StoppedPieceComparison.review(definition, key.identity) ?: return null
        if (file.index != 0 || !file.wanted || file.priority <= 0 || file.path != plan.name ||
            file.sizeBytes != expected.size || file.sizeBytes != plan.size.toLong()) return null
        val root = File(expected.place)
        if (LocalFileDiskCheck.check(root, listOf(file)).count(LocalFileDiskCheck.Status.PRESENT) != 1) return null
        val stat = Os.lstat(File(root, file.path).absolutePath)
        val physical = LocalPinnedReadIdentity.from(stat)
        if (stat.st_nlink != 1L || !physical.matches(stat) || physical.size != expected.size) return null
        val have = List(plan.count) { engine.hasVerifiedPiece(hash, it) ?: return null }
        if (engine.status(hash)?.let(::job) != expected) return null
        return Sample(expected, plan, file, have, physical)
    }

    fun check(engine: LocalTorrentEngine, source: Job, target: Job, current: () -> Boolean,
              progress: (Long) -> Unit): StoppedPieceComparison.Evidence? {
        val fence = LocalMutationFence.revision
        val revision = fence.snapshot()
        fun cancelled() = !current() || !fence.isCurrent(revision) || fence.blocksMutations()
        if (source.key == target.key || source.size != target.size || cancelled()) return null
        return try {
            val a = sample(engine, source) ?: return null
            val b = sample(engine, target) ?: return null
            if (a.physical.dev == b.physical.dev && a.physical.inode == b.physical.inode) return null
            fun read(sample: Sample, base: Long) = LocalPinnedPayloadRead.captureForReview(
                sample.root, sample.backing, sample.physical, ::cancelled) { progress(base + it) }
            val sourceBytes = read(a, 0)
            val targetBytes = read(b, source.size * 2)
            val evidence = b.plan.compare(a.plan, sourceBytes, a.have, targetBytes, b.have, ::cancelled) ?: return null
            if (cancelled() || !a.unchanged(sample(engine, source)) || !b.unchanged(sample(engine, target)) ||
                cancelled()) null else evidence
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}
