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
    private fun id(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

    private fun pin(file: File): LocalPinnedReadIdentity {
        val stat = Os.lstat(file.path)
        return LocalPinnedReadIdentity.from(stat).also { check(it.matches(stat) && stat.st_nlink == 1L) }
    }

    class Review internal constructor(
        val target: UnifiedTransferObservation, val match: LocalStoppedSwarmReview.Suggestion,
        val file: File, val physical: LocalPinnedReadIdentity, val before: String,
        val missing: List<Int>, val expected: String
    )

    /** Reviews both files a piece at a time. [use] runs with only the donor still pinned: the client rewrites the
     * destination during an import, so nothing may read retained pieces through this proof. */
    private fun <T : Any> staged(engine: LocalTorrentEngine, target: UnifiedTransferObservation,
                                 match: LocalStoppedSwarmReview.Suggestion, current: () -> Boolean, progress: (Long) -> Unit,
                                 use: (Review, StoppedPieceComparison, donor: (Int) -> ByteArray) -> T): T? {
        val proof = match.stopEvidence ?: return null
        val source = proof.source
        if (target.started != true || target.localIdentityUnresolved || source.job.key == target.key ||
            proof.member != null || match.inProgressPieces != 0 || match.bytes <= 0 ||
            !current() || match.source != source.job) return null
        val key = target.key.identity.legacyLocator()
        val roster = engine.readVerifiedFileInventory(key, 1) ?: return null
        val row = roster.status
        if (!target.matchesLocalLifecycle(row) || !row.uploadOnlyChosen || !row.uploadOnly ||
            row.automaticallyManaged || row.error != null || !proof.current(engine, row, source.job)) return null
        val entry = roster.files.singleOrNull() ?: return null
        val plan = StoppedPieceComparison.recovery(engine.comparisonMetainfo(key) ?: return null, target.key.identity)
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
        // withOriginal cannot return null itself, so an unproved pair leaves this unset.
        var result: T? = null
        source.withOriginal(::cancelled, progress) { donor, _ ->
            val reviewed = LocalPinnedPayloadRead.withPinnedBytes(root, file, physical, ::cancelled,
                { progress(donor.size * 2L + it) }) { original, before ->
                val evidence = plan.compare(source.plan, donor, source.have, original, have, ::cancelled)
                    ?.takeIf { it.pieces == missing && it.compatible == match.bytes }
                val image = evidence?.let { plan.assembled({ donor }, original, have, it, ::cancelled) }
                image?.let { evidence to Review(target, match, file, physical, before, missing, it.sha256(::cancelled)) }
            }
            if (reviewed != null && current() && proof.current(engine, row, source.job) && pin(file) == physical) {
                val (evidence, review) = reviewed
                result = use(review, plan) { piece -> plan.donorPiece(donor, evidence, piece) }
            }
        }
        return result
    }

    fun review(engine: LocalTorrentEngine, target: UnifiedTransferObservation,
               match: LocalStoppedSwarmReview.Suggestion, progress: (Long) -> Unit = {}, current: () -> Boolean): Review? =
        staged(engine, target, match, current, progress) { review, _, _ -> review }

    private fun backingScope(target: UnifiedTransferObservation, file: File, pin: LocalPinnedReadIdentity) =
        id(target.key.storedIdentity() + " " + pin.dev + " " + pin.inode + " " + file.absolutePath)

    private fun directory(root: File) = File(root, "active-piece-imports").toPath()

    fun execute(root: File, engine: LocalTorrentEngine, review: Review,
                beforePiece: (Int) -> Boolean = { true }, space: (File) -> Long = File::getUsableSpace,
                current: () -> Boolean): LocalCommandOutcome {
        val refused = LocalCommandOutcome.REFUSED
        val target = review.target
        val proof = review.match.stopEvidence ?: return refused
        var log: ExclusiveFsyncJournal? = null
        var dispatching = false
        try {
            return staged(engine, target, review.match, current, {}) staged@{ fresh, plan, donor ->
                if (fresh.file != review.file || fresh.physical != review.physical || fresh.before != review.before ||
                    fresh.missing != review.missing || fresh.expected != review.expected) return@staged refused
                val row = engine.status(target.key.identity.legacyLocator()) ?: return@staged refused
                val folder = directory(root)
                if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectory(folder)
                    FileChannel.open(root.toPath()).use { it.force(true) }
                }
                val scope = backingScope(target, review.file, review.physical)
                if (!Files.notExists(folder.resolve(scope.take(32) + ".log"), LinkOption.NOFOLLOW_LINKS)) return@staged refused
                val gaps = review.missing.toHashSet()
                val intent = listOf(scope, id(proof.source.job.key.storedIdentity()),
                    StoppedPieceComparison.encodeMap(List(plan.count) { it in gaps }).let { "m$it" },
                    review.match.bytes, review.before, review.expected, row.payloadDownloadedBytes).joinToString(" ")
                // Pieces already written into a sparse file have used their space.
                val left = LongArray(review.missing.size + 1)
                for (i in review.missing.indices.reversed()) left[i] = left[i + 1] + plan.pieceBytes(review.missing[i])
                val stride = maxOf(1, review.missing.size / 128)
                dispatching = true
                val outcome = engine.importActivePieces(row, plan, review.missing, donor, { submitted ->
                    val observed = pin(review.file)
                    val sameBacking = observed.dev == review.physical.dev && observed.inode == review.physical.inode &&
                        observed.size == review.physical.size && (submitted > 0 || observed == review.physical)
                    current() && target.matchesLocalLifecycle(row) &&
                        // The engine checks the destination and every donor piece itself. Sampling the whole donor
                        // again holds up other commands, so between checkpoints only its owner and file are checked.
                        (if (submitted % stride == 0) proof.current(engine, row, review.match.source)
                            else proof.source.sameFile(engine)) &&
                        space(review.file) >= left[submitted] + LocalPayloadCopy.SPACE_MARGIN_BYTES &&
                        sameBacking && current()
                }, beforePiece) {
                    log = ExclusiveFsyncJournal.create(folder, scope.take(32))
                    requireNotNull(log).append(intent)
                }
                if (outcome != LocalCommandOutcome.VERIFIED) return@staged outcome
                if (!current() || !confirmed(engine, target, review.file, scope, review.expected, current))
                    return@staged LocalCommandOutcome.UNCERTAIN
                requireNotNull(log).append("VERIFIED " + id(intent))
                outcome
            } ?: refused
        } catch (_: Exception) {
            // Nothing was journaled or submitted before the engine was asked to import.
            return if (dispatching) LocalCommandOutcome.UNCERTAIN else refused
        } finally { log?.close() }
    }

    private fun confirmed(engine: LocalTorrentEngine, target: UnifiedTransferObservation, file: File,
                          scope: String, expected: String, current: () -> Boolean): Boolean {
        val key = target.key.identity.legacyLocator()
        val pin = pin(file)
        if (backingScope(target, file, pin) != scope) return false
        val plan = StoppedPieceComparison.recovery(engine.comparisonMetainfo(key) ?: return false, target.key.identity)
            ?: return false
        val complete = List(plan.count) { true }
        fun matches(): Boolean {
            val row = engine.status(key) ?: return false
            return current() && row.nativeReviewToken == target.localRegistration && row.savePath == target.reportedSaveFolder &&
                !row.identityUnresolved && row.error == null && File(row.savePath, plan.name) == file &&
                engine.swarmSearchPieces(plan.identity, row.nativeReviewToken, row.savePath) == complete
        }
        if (!matches()) return false
        return LocalPinnedPayloadRead.withPinnedBytes(File(requireNotNull(target.reportedSaveFolder)),
            file, pin, { !current() }, {}) { bytes, sha256 ->
            sha256 == expected && plan.verifiedMap(bytes, complete) { !current() }
        } && matches()
    }

    /** Cold readback can establish completion but cannot attribute an interrupted write to the donor. */
    sealed interface Recovery {
        data class Verified(val bytes: Long) : Recovery
        data object CompleteUnattributed : Recovery
        data class Partial(val remaining: Long) : Recovery
        data object NeedsRecheck : Recovery
        /** A large file is not read again just to show its history. These two rest on the native piece map alone. */
        data class Recorded(val bytes: Long) : Recovery
        data class Unread(val remaining: Long) : Recovery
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
        val settled = lines == listOf(intent, "VERIFIED " + id(intent))
        val gained = fields[3].toLongOrNull()?.takeIf { it in 1L..entry.sizeBytes }
        val large = entry.sizeBytes > StoppedPieceComparison.LIMIT
        if (large || !confirmed(engine, target, file, scope, fields[5], current)) {
            val owner = target.key.identity
            val token = row.status.nativeReviewToken
            val place = row.status.savePath
            val plan = StoppedPieceComparison.recovery(engine.comparisonMetainfo(owner.legacyLocator())
                ?: return Recovery.NeedsRecheck, owner) ?: return Recovery.NeedsRecheck
            val have = engine.swarmSearchPieces(owner, token, place) ?: return Recovery.NeedsRecheck
            val remaining = plan.missingBytes(have) ?: return Recovery.NeedsRecheck
            if (large && settled) return if (remaining == 0L && gained != null) Recovery.Recorded(gained) else Recovery.NeedsRecheck
            val originalGaps = gaps(fields[2]) ?: return Recovery.NeedsRecheck
            if (remaining == 0L && !large || originalGaps.any { it !in have.indices } ||
                have.indices.any { !have[it] && it !in originalGaps }) return Recovery.NeedsRecheck
            val physical = pin(file)
            if (backingScope(target, file, physical) != scope || physical.size != entry.sizeBytes)
                return Recovery.NeedsRecheck
            if (large) return if (current()) Recovery.Unread(remaining) else null
            val agrees = LocalPinnedPayloadRead.withPinnedBytes(File(place), file, physical, { !current() }, {}) { bytes, _ ->
                plan.verifiedOriginalMap(bytes, have) { !current() }
            }
            return if (agrees && engine.swarmSearchPieces(owner, token, place) == have && current()) Recovery.Partial(remaining)
                else Recovery.NeedsRecheck
        }
        if (!settled) return Recovery.CompleteUnattributed
        return gained?.let { Recovery.Verified(it) } ?: Recovery.NeedsRecheck
    }

    /** Older records list the missing pieces by number; newer ones hold a piece map. */
    private fun gaps(field: String): List<Int>? =
        if (field.startsWith("m")) StoppedPieceComparison.decodeMap(field.drop(1))?.let { map -> map.indices.filter { map[it] } }
        else field.split(",").map { it.toIntOrNull() ?: return null }
}
