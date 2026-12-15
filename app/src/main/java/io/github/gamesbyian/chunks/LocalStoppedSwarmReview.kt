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
    data class Job(val key: UnifiedTransferKey, val token: String, val place: String, val name: String, val size: Long,
                   val member: LocalTransferFile? = null, val complete: Boolean = false) {
        val readSize: Long get() = member?.sizeBytes ?: size
        fun matches(row: LocalTransferStatus) = copy(member = null) == candidate(row, allowComplete = complete)
        override fun toString() = "Stopped Local job"
    }

    fun job(row: LocalTransferStatus): Job? = candidate(row, allowComplete = false)

    private fun candidate(row: LocalTransferStatus, allowComplete: Boolean): Job? {
        val complete = allowComplete && row.doneBytes == row.wantedBytes && row.progressPpm == 1_000_000 &&
            row.state in setOf(LocalTransferState.FINISHED, LocalTransferState.SEEDING)
        if (row.identityUnresolved || !row.stopped || row.automaticallyManaged || row.waitingForSlot || row.stopsAfterCheck || !row.metadataKnown || row.error != null ||
            (!complete && row.state != LocalTransferState.DOWNLOADING) || row.nativeReviewToken.isBlank() ||
            row.wantedBytes !in 1L..StoppedPieceComparison.LIMIT.toLong() || !File(row.savePath).isAbsolute ||
            (!complete && row.doneBytes !in 0 until row.wantedBytes))
            return null
        return Job(UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row), row.nativeReviewToken,
            row.savePath, row.name, row.wantedBytes, complete = complete)
    }

    class Suggestion(val source: Job, val bytes: Int, val additional: Int) {
        fun summary() = "$bytes possible bytes · " + when (additional) {
            0 -> "all also listed above"
            bytes -> "no overlap with earlier matches"
            else -> "$additional bytes beyond earlier matches"
        }
    }

    /** User-requested metadata search. No payload, network or writer access. */
    fun suggestions(engine: LocalTorrentEngine, target: Job, current: () -> Boolean): List<Suggestion>? =
        search(engine, target.key, target.token, target.size, target::matches, current)

    /** A running destination never becomes a stopped Job or a reconstruction review. */
    fun activeSuggestions(engine: LocalTorrentEngine, expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation,
                          current: () -> Boolean): List<Suggestion>? {
        val key = expected.key
        val token = expected.localRegistration ?: return null
        if (key.environment != EnvironmentSnapshots.LOCAL || expected.started != true || token.isBlank() ||
            expected.localIdentityUnresolved || !current()) return null
        val row = engine.status(key.identity.legacyLocator()) ?: return null
        fun matches(now: LocalTransferStatus) = !now.stopped && !now.waitingForSlot && !now.identityUnresolved &&
            now.error == null && now.metadataKnown && !now.stopsAfterCheck && now.state == LocalTransferState.DOWNLOADING &&
            now.nativeReviewToken == token && now.savePath == expected.reportedSaveFolder &&
            now.wantedBytes == row.wantedBytes && now.wantedBytes in 1L..StoppedPieceComparison.LIMIT.toLong() &&
            now.doneBytes in 0 until now.wantedBytes && UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, now) == key
        if (!matches(row)) return null
        return search(engine, key, token, row.wantedBytes, ::matches, current)
    }

    private fun search(engine: LocalTorrentEngine, key: UnifiedTransferKey, token: String, size: Long,
                       matches: (LocalTransferStatus) -> Boolean, current: () -> Boolean): List<Suggestion>? {
        val fence = LocalMutationFence.revision
        val revision = fence.snapshot()
        fun valid() = current() && fence.isCurrent(revision) && !fence.blocksMutations()
        fun definition(ownerKey: UnifiedTransferKey, registration: String): ByteArray? {
            if (!valid()) return null
            val hash = ownerKey.identity.legacyLocator()
            val owner = engine.readVerifiedInfohashes(hash) ?: return null
            if (owner.identity != ownerKey.identity || owner.nativeRegistration != registration) return null
            return engine.comparisonMetainfo(hash)
        }
        fun coverage(job: Job, plan: StoppedPieceComparison): List<Boolean>? {
            val hash = job.key.identity.legacyLocator()
            if (plan.size.toLong() != job.readSize) return null
            val have = List(plan.count) {
                if (!valid()) return null
                engine.hasVerifiedPiece(hash, plan.firstNativePiece + it) ?: return null
            }
            if (engine.status(hash)?.let(job::matches) != true) return null
            return have
        }
        val destination = StoppedPieceComparison.review(definition(key, token) ?: return null,
            key.identity) ?: return null
        if (destination.size.toLong() != size) return null
        val locator = key.identity.legacyLocator()
        fun targetMap(): List<Boolean>? {
            if (!valid() || engine.status(locator)?.let(matches) != true) return null
            return List(destination.count) {
                if (!valid()) return null
                engine.hasVerifiedPiece(locator, it) ?: return null
            }
        }
        val targetHave = targetMap() ?: return null
        fun members(job: Job): List<Pair<Job, java.util.BitSet>>? {
            val bytes = definition(job.key, job.token) ?: return null
            val inventory = engine.readVerifiedFileInventory(job.key.identity.legacyLocator(),
                StoppedPieceComparison.MAX_MEMBERS) ?: return null
            if (!job.matches(inventory.status) || inventory.files.any { !it.wanted } ||
                inventory.files.sumOf { it.sizeBytes } != job.size) return null
            val single = inventory.files.size == 1
            val plans = if (single) mapOf(inventory.files.single() to
                (StoppedPieceComparison.review(bytes, job.key.identity) ?: return null))
                else StoppedPieceComparison.donors(bytes, job.key.identity, inventory.files) ?: return null
            val matches = mutableListOf<Pair<Job, java.util.BitSet>>()
            for (file in inventory.files) {
                if (!valid()) return null
                if (file.doneBytes <= 0) continue
                val candidate = if (single) job else job.copy(member = file)
                val plan = plans[file]
                if (plan == null || plan.name != file.path) continue
                val have = coverage(candidate, plan) ?: return null
                val possible = destination.suggestedPieces(plan, have, targetHave)
                if (!possible.isEmpty) matches += candidate to possible
            }
            return matches
        }
        val rows = engine.list().filter { it.doneBytes > 0 }.mapNotNull { candidate(it, true) }
            .filter { it.key != key }
        val results = mutableListOf<Pair<Job, java.util.BitSet>>()
        for (job in rows.take(32)) {
            if (!valid()) return null
            try { members(job)?.let(results::addAll) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* A malformed source does not qualify. */ }
        }
        val ranked = destination.rank(results)
        if (targetMap() != targetHave || !valid() || engine.status(locator)?.let(matches) != true) return null
        return ranked.map { (job, bytes, additional) -> Suggestion(job, bytes, additional) }
    }

    /** Match a full displayed digest, never a v2 prefix. Reject two possible owners. */
    fun source(engine: LocalTorrentEngine, digest: String): Job? {
        if (!digest.matches(Regex("[0-9a-f]{40}([0-9a-f]{24})?"))) return null
        val rows = engine.list().filter { row ->
            val identity = row.verifiedV2Identity
            !row.identityUnresolved && if (identity == null) row.infoHash == digest
            else identity.v1 == digest || identity.v2 == digest
        }
        return rows.singleOrNull()?.let { candidate(it, allowComplete = true) }
    }

    /** Only list bounded members of a stopped public source. No path is accepted from text input. */
    fun choices(engine: LocalTorrentEngine, source: Job): List<Job> {
        val hash = source.key.identity.legacyLocator()
        val inventory = engine.readVerifiedFileInventory(hash, StoppedPieceComparison.MAX_MEMBERS)
            ?: return emptyList()
        if (source.member != null || !source.matches(inventory.status)) return emptyList()
        if (inventory.files.size == 1) return listOf(source)
        if (inventory.files.any { !it.wanted } ||
            inventory.files.sumOf { it.sizeBytes } != source.size) return emptyList()
        val bytes = engine.comparisonMetainfo(hash) ?: return emptyList()
        val info = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(bytes)
        if (info.isPrivate || info.v2InfoHash != source.key.identity.v2 || info.infoHashV1 != source.key.identity.v1)
            return emptyList()
        var offset = 0L
        return inventory.files.filter {
            val from = offset
            offset += it.sizeBytes
            val independent = info.v2InfoHash != null || from % info.pieceLength == 0L &&
                (offset == source.size || offset % info.pieceLength == 0L)
            independent && it.priority > 0 && it.doneBytes in 1L..it.sizeBytes
        }
            .map { source.copy(member = it) }
    }

    internal class Sample(val job: Job, val plan: StoppedPieceComparison, val file: LocalTransferFile,
                         val have: List<Boolean>, val physical: LocalPinnedReadIdentity) {
        val root = File(job.place)
        val backing = File(root, file.path)
        fun unchanged(other: Sample?) = other != null && job == other.job && file == other.file &&
            have == other.have && physical == other.physical
    }

    private fun sample(engine: LocalTorrentEngine, expected: Job): Sample? {
        val key = expected.key
        val hash = key.identity.legacyLocator()
        val registration = engine.readVerifiedInfohashes(hash) ?: return null
        if (registration.identity != key.identity || registration.nativeRegistration != expected.token) return null
        val member = expected.member
        val inventory = engine.readVerifiedFileInventory(hash, if (member == null) 1 else StoppedPieceComparison.MAX_MEMBERS)
            ?: return null
        if (!expected.matches(inventory.status) ||
            !engine.independentStoppedBacking(inventory.status, donor = member != null)) return null
        val file = member ?: inventory.files.singleOrNull() ?: return null
        val definition = engine.comparisonMetainfo(hash) ?: return null
        val plan = if (member == null) {
            if (file.index != 0) return null
            StoppedPieceComparison.review(definition, key.identity)
        } else {
            if (inventory.files.any { !it.wanted } || inventory.files.sumOf { it.sizeBytes } != expected.size)
                return null
            StoppedPieceComparison.donor(definition, key.identity, inventory.files, member)
        } ?: return null
        if (!file.wanted || file.priority <= 0 || file.path != plan.name ||
            file.sizeBytes != expected.readSize || file.sizeBytes != plan.size.toLong()) return null
        val root = File(expected.place)
        if (LocalFileDiskCheck.check(root, listOf(file)).count(LocalFileDiskCheck.Status.PRESENT) != 1) return null
        val stat = Os.lstat(File(root, file.path).absolutePath)
        val physical = LocalPinnedReadIdentity.from(stat)
        if (stat.st_nlink != 1L || !physical.matches(stat) || physical.size != expected.readSize) return null
        val have = List(plan.count) { engine.hasVerifiedPiece(hash, plan.firstNativePiece + it) ?: return null }
        // A stopped complete donor must have every native piece. Conversely, a
        // complete member must not be reported as partial by the file inventory.
        val completeMap = have.all { it }
        if (completeMap != (file.doneBytes == file.sizeBytes) || expected.complete && !completeMap ||
            member == null && expected.complete != completeMap) return null
        if (engine.status(hash)?.let(expected::matches) != true) return null
        return Sample(expected, plan, file, have, physical)
    }

    class Review internal constructor(
        val evidence: StoppedPieceComparison.Evidence,
        internal val a: Sample, internal val b: Sample, private val sourceDigest: String, private val targetDigest: String
    ) {
        /** Reopen both original files after the switch and compare the entire pinned contents. */
        fun originalsIntact(): Boolean {
            fun matches(sample: Sample, expected: String): Boolean {
                val bytes = LocalPinnedPayloadRead.captureForReview(
                    sample.root, sample.backing, sample.physical, { false }) {}
                return java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == expected
            }
            return matches(a, sourceDigest) && matches(b, targetDigest)
        }

        val recoverable get() = evidence.recoverable
        val expected = b.have.mapIndexed { index, present -> present || index in evidence.pieces }
        val remaining get() = evidence.missing - evidence.compatible
        val completeTarget: Boolean get() =
            recoverable && remaining == 0
        fun same(other: Review) = a.unchanged(other.a) && b.unchanged(other.b) && evidence == other.evidence &&
            sourceDigest == other.sourceDigest && targetDigest == other.targetDigest
    }

    fun check(engine: LocalTorrentEngine, source: Job, target: Job, current: () -> Boolean,
              fence: LocalScreenObservationRevision, progress: (Long) -> Unit): StoppedPieceComparison.Evidence? =
        review(engine, source, target, current, fence, progress)?.evidence

    fun review(engine: LocalTorrentEngine, source: Job, target: Job, current: () -> Boolean,
               fence: LocalScreenObservationRevision = LocalMutationFence.revision,
               progress: (Long) -> Unit): Review? {
        val revision = fence.snapshot()
        return observe(engine, source, target, { !current() || !fence.isCurrent(revision) || fence.blocksMutations() },
            progress) { result, _, _ -> result }
    }

    /** Caller owns the process mutation fence. Only fresh bytes can be staged. */
    fun prepare(engine: LocalTorrentEngine, approved: Review, cancelled: () -> Boolean,
                progress: (Long) -> Unit): ByteArray? {
        if (!approved.recoverable) return null
        return observe(engine, approved.a.job, approved.b.job, cancelled, progress) { result, source, target ->
            if (!approved.same(result)) null else result.b.plan.reconstruct(source, target, result.b.have, result.evidence, cancelled)
        }
    }

    fun unchanged(engine: LocalTorrentEngine, approved: Review): Boolean =
        approved.a.unchanged(sample(engine, approved.a.job)) && approved.b.unchanged(sample(engine, approved.b.job))

    private fun <T> observe(
        engine: LocalTorrentEngine, source: Job, target: Job, cancelled: () -> Boolean,
        progress: (Long) -> Unit, accept: (Review, ByteArray, ByteArray) -> T?
    ): T? {
        fun digest(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        if (target.complete || target.member != null || source.key == target.key || cancelled()) return null
        return try {
            val a = sample(engine, source) ?: return null
            val b = sample(engine, target) ?: return null
            if (a.physical.dev == b.physical.dev && a.physical.inode == b.physical.inode) return null
            fun read(sample: Sample, base: Long) = LocalPinnedPayloadRead.captureForReview(
                sample.root, sample.backing, sample.physical, cancelled) { progress(base + it) }
            val sourceBytes = read(a, 0)
            val targetBytes = read(b, source.readSize * 2)
            val evidence = b.plan.compare(a.plan, sourceBytes, a.have, targetBytes, b.have, cancelled) ?: return null
            if (cancelled() || !a.unchanged(sample(engine, source)) || !b.unchanged(sample(engine, target)) ||
                cancelled()) null else accept(Review(evidence, a, b, digest(sourceBytes), digest(targetBytes)),
                    sourceBytes, targetBytes)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}
