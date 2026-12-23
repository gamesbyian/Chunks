package io.github.gamesbyian.chunks

import android.system.Os
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** One active piece import attempt per backing. Only libtorrent opens the destination for writing.
 * A recovered intent is evidence to inspect, never authority to replay a native command. */
internal object LocalActiveMerge {
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun id(text: String) = digest(text.toByteArray())

    private fun pin(file: File): LocalPinnedReadIdentity {
        val stat = Os.lstat(file.path)
        return LocalPinnedReadIdentity.from(stat).also { check(it.matches(stat) && stat.st_nlink == 1L) }
    }

    class Review internal constructor(
        val target: UnifiedTransferObservation, val match: LocalStoppedSwarmReview.Suggestion,
        val file: File, val physical: LocalPinnedReadIdentity, val before: String,
        val missing: List<Int>, val expected: String
    )

    private class Stage(val review: Review, val plan: StoppedPieceComparison, val image: ByteArray)

    private fun stage(engine: LocalTorrentEngine, target: UnifiedTransferObservation,
                      match: LocalStoppedSwarmReview.Suggestion, current: () -> Boolean): Stage? {
        val proof = match.stopEvidence ?: return null
        val source = proof.source
        if (target.started != true || target.localIdentityUnresolved || source.job.key == target.key ||
            proof.member != null || match.inProgressPieces != 0 || match.bytes <= 0 ||
            // Active import holds both files in memory and hands them to the native writer.
            source.job.readSize > StoppedPieceComparison.LIMIT ||
            !current() || match.source != source.job) return null
        val key = target.key.identity.legacyLocator()
        val roster = engine.readVerifiedFileInventory(key, 1) ?: return null
        val row = roster.status
        if (!target.matchesLocalLifecycle(row) || !row.uploadOnlyChosen || !row.uploadOnly ||
            row.automaticallyManaged || row.error != null || !proof.current(engine, row, source.job)) return null
        val entry = roster.files.singleOrNull() ?: return null
        val plan = StoppedPieceComparison.review(engine.comparisonMetainfo(key) ?: return null, target.key.identity)
            ?: return null
        if (entry.path != plan.name || !entry.wanted || entry.index != 0 || entry.sizeBytes != plan.size.toLong() ||
            entry.doneBytes + match.bytes != entry.sizeBytes || !proof.covers(plan, listOf(proof))) return null
        val have = engine.swarmSearchPieces(plan.identity, row.nativeReviewToken, row.savePath) ?: return null
        val missing = have.indices.filterNot { have[it] }.takeIf { it.isNotEmpty() } ?: return null
        val root = File(row.savePath)
        val file = File(root, entry.path)
        val physical = pin(file)
        if (physical.size != entry.sizeBytes ||
            physical.dev == source.physical.dev && physical.inode == source.physical.inode) return null
        fun cancelled() = !current()
        val original = LocalPinnedPayloadRead.captureForReview(root, file, physical, ::cancelled) {}
        val donor = source.readOriginal(::cancelled) {}
        val evidence = plan.compare(source.plan, donor, source.have, original, have, ::cancelled) ?: return null
        if (evidence.pieces != missing || evidence.compatible != match.bytes) return null
        val image = plan.reconstruct(donor, original, have, evidence, ::cancelled) ?: return null
        if (!current() || !proof.current(engine, row, source.job) || pin(file) != physical) return null
        return Stage(Review(target, match, file, physical, digest(original), missing, digest(image)), plan, image)
    }

    fun review(engine: LocalTorrentEngine, target: UnifiedTransferObservation,
               match: LocalStoppedSwarmReview.Suggestion, current: () -> Boolean): Review? =
        stage(engine, target, match, current)?.review

    private fun backingScope(target: UnifiedTransferObservation, file: File, pin: LocalPinnedReadIdentity) =
        id(target.key.storedIdentity() + " " + pin.dev + " " + pin.inode + " " + file.absolutePath)

    private fun directory(root: File) = File(root, "active-piece-imports").toPath()

    fun execute(root: File, engine: LocalTorrentEngine, review: Review,
                beforePiece: (Int) -> Boolean = { true }, current: () -> Boolean): LocalCommandOutcome {
        val refused = LocalCommandOutcome.REFUSED
        val target = review.target
        val staged = stage(engine, target, review.match, current) ?: return refused
        val fresh = staged.review
        if (fresh.file != review.file || fresh.physical != review.physical || fresh.before != review.before ||
            fresh.missing != review.missing || fresh.expected != review.expected) return refused
        val proof = review.match.stopEvidence ?: return refused
        val row = engine.status(target.key.identity.legacyLocator()) ?: return refused
        val folder = directory(root)
        if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(folder)
            FileChannel.open(root.toPath()).use { it.force(true) }
        }
        val scope = backingScope(target, review.file, review.physical)
        if (!Files.notExists(folder.resolve(scope.take(32) + ".log"), LinkOption.NOFOLLOW_LINKS)) return refused
        val intent = listOf(scope, id(proof.source.job.key.storedIdentity()), review.missing.joinToString(","),
            review.match.bytes, review.before, review.expected, row.payloadDownloadedBytes).joinToString(" ")
        var log: ExclusiveFsyncJournal? = null
        try {
            val outcome = engine.importActivePieces(row, staged.plan, review.missing, staged.image, { submitted ->
                val observed = pin(review.file)
                val sameBacking = observed.dev == review.physical.dev && observed.inode == review.physical.inode &&
                    observed.size == review.physical.size && (submitted > 0 || observed == review.physical)
                current() && target.matchesLocalLifecycle(row) && proof.current(engine, row, review.match.source) &&
                    review.file.usableSpace >= staged.plan.size + LocalPayloadCopy.SPACE_MARGIN_BYTES &&
                    sameBacking && current()
            }, beforePiece) {
                log = ExclusiveFsyncJournal.create(folder, scope.take(32))
                requireNotNull(log).append(intent)
            }
            if (outcome != LocalCommandOutcome.VERIFIED) return outcome
            if (!current() || !confirmed(engine, target, review.file, scope, review.expected, current))
                return LocalCommandOutcome.UNCERTAIN
            requireNotNull(log).append("VERIFIED " + id(intent))
            return outcome
        } catch (_: Exception) {
            return LocalCommandOutcome.UNCERTAIN
        } finally { log?.close() }
    }

    private fun confirmed(engine: LocalTorrentEngine, target: UnifiedTransferObservation, file: File,
                          scope: String, expected: String, current: () -> Boolean): Boolean {
        val key = target.key.identity.legacyLocator()
        val pin = pin(file)
        if (backingScope(target, file, pin) != scope) return false
        val plan = StoppedPieceComparison.review(engine.comparisonMetainfo(key) ?: return false, target.key.identity)
            ?: return false
        fun matches(): Boolean {
            val row = engine.status(key) ?: return false
            return current() && row.nativeReviewToken == target.localRegistration && row.savePath == target.reportedSaveFolder &&
                !row.identityUnresolved && row.error == null && File(row.savePath, plan.name) == file &&
                engine.swarmSearchPieces(plan.identity, row.nativeReviewToken, row.savePath) == List(plan.count) { true }
        }
        if (!matches()) return false
        val bytes = LocalPinnedPayloadRead.captureForReview(File(requireNotNull(target.reportedSaveFolder)),
            file, pin, { !current() }) {}
        return digest(bytes) == expected && plan.verifiesWholeFile(bytes) { !current() } && matches()
    }

    /** Cold readback can establish completion but cannot attribute an interrupted write to the donor. */
    sealed interface Recovery {
        data class Verified(val bytes: Long) : Recovery
        data object CompleteUnattributed : Recovery
        data class Partial(val remaining: Int) : Recovery
        data object NeedsRecheck : Recovery
    }

    fun recover(root: File, engine: LocalTorrentEngine, target: UnifiedTransferObservation,
                       current: () -> Boolean): Recovery? {
        if (!current() || !Files.isDirectory(directory(root), LinkOption.NOFOLLOW_LINKS)) return null
        val row = engine.readVerifiedFileInventory(target.key.identity.legacyLocator(), 1) ?: return null
        if (!current() || !target.matchesLocalLifecycle(row.status)) return null
        val entry = row.files.singleOrNull() ?: return null
        val file = File(row.status.savePath, entry.path)
        val scope = backingScope(target, file, pin(file))
        val path = directory(root).resolve(scope.take(32) + ".log")
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        val lines = ExclusiveFsyncJournal.readCompleteLines(path) ?: return Recovery.NeedsRecheck
        val intent = lines.firstOrNull() ?: return Recovery.NeedsRecheck
        val fields = intent.split(" ")
        if (fields.size != 7 || fields.first() != scope) return Recovery.NeedsRecheck
        if (!confirmed(engine, target, file, scope, fields[5], current)) {
            val owner = target.key.identity
            val token = row.status.nativeReviewToken
            val place = row.status.savePath
            val plan = StoppedPieceComparison.review(engine.comparisonMetainfo(owner.legacyLocator())
                ?: return Recovery.NeedsRecheck, owner) ?: return Recovery.NeedsRecheck
            val have = engine.swarmSearchPieces(owner, token, place) ?: return Recovery.NeedsRecheck
            val remaining = plan.missingBytes(have) ?: return Recovery.NeedsRecheck
            val originalGaps = fields[2].split(",").map { it.toIntOrNull() ?: return Recovery.NeedsRecheck }
            if (remaining == 0 || originalGaps.any { it !in have.indices } ||
                have.indices.any { !have[it] && it !in originalGaps }) return Recovery.NeedsRecheck
            val physical = pin(file)
            if (backingScope(target, file, physical) != scope || physical.size != entry.sizeBytes)
                return Recovery.NeedsRecheck
            val bytes = LocalPinnedPayloadRead.captureForReview(File(place), file, physical, { !current() }) {}
            return if (plan.verifiedOriginalMap(bytes, have) { !current() } &&
                engine.swarmSearchPieces(owner, token, place) == have && current()) Recovery.Partial(remaining)
                else Recovery.NeedsRecheck
        }
        if (lines != listOf(intent, "VERIFIED " + id(intent))) return Recovery.CompleteUnattributed
        return fields[3].toLongOrNull()?.takeIf { it in 1L..entry.sizeBytes }
            ?.let { Recovery.Verified(it) } ?: Recovery.NeedsRecheck
    }
}
