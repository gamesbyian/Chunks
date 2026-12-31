package io.github.gamesbyian.chunks

import android.system.Os
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.engine.LocalBackingIdentity
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import io.github.gamesbyian.chunks.l10n.tr

/** Complete one independently verifiable file. A native layout checkpoint owns recovery
 * after dispatch. Before dispatch even an interrupted copy cannot change a registration. */
internal object LocalMemberRecovery {
    class Plan(
        val review: LocalStoppedSwarmReview.Review,
        val place: LocalReattachmentBackingProof.Place,
        val roster: List<LocalTransferFile>,
        val pins: Map<String, LocalPinnedReadIdentity>,
        /** Never-started siblings, which must still not exist when the layout changes. */
        val missing: List<String>,
        /** The whole transfer's verified pieces. Only the chosen file's may change. */
        val have: List<Boolean>,
        val folder: File
    ) {
        val file = review.b.file
        val relative = folder.name + "/" + file.path.substringAfterLast('/')
        val copy = File(place.root, relative)
        fun originalsCurrent() = place.current() && (!review.b.absent || review.b.absentCurrent()) && pins.all { (path, pin) ->
            LocalReattachmentBackingProof.stillCurrent(place, path, pin)
        } && missing.all { LocalExclusiveRename.absent(File(place.root, it).toPath()) }

        /** Nothing held was lost and this file is whole. A full recheck may also find valid bytes in unfinished files. */
        fun keptPieces(pieces: List<Boolean>): Boolean {
            val first = review.b.plan.firstNativePiece
            return pieces.size == have.size && pieces.indices.all { piece ->
                pieces[piece] || !have[piece] && piece !in first until first + review.b.plan.count
            }
        }
    }

    fun check(engine: LocalTorrentEngine, row: UnifiedTransferObservation, member: LocalTransferFile,
              sources: List<LocalStoppedSwarmReview.Job>, current: () -> Boolean): Plan? {
        if (!current()) return null
        val job = LocalStoppedSwarmReview.memberTarget(engine, row, member) ?: return null
        val root = LocalReattachmentBackingProof.Place.observe(File(job.place)) ?: return null
        val hash = job.key.identity.legacyLocator()
        // Its first Start still owns the check of the declared names, so the switch would be refused after the copy.
        if (engine.firstStartPending(hash)) return null
        val files = engine.files(hash) ?: return null
        if (member !in files || files.any { !it.belongsTo(row) }) return null
        val review = LocalStoppedSwarmReview.reviewSources(engine, sources, job, current) {} ?: return null
        if (!review.completeTarget) return null
        val missing = files.filter { it != member && it.doneBytes == 0L && it.sizeBytes > 0 &&
            LocalExclusiveRename.absent(File(root.root, it.path).toPath()) }.map { it.path }
        val pins = files.filterNot { it == member && review.b.absent || it.path in missing }.associate {
            val pin = LocalPinnedReadIdentity.from(Os.lstat(File(root.root, it.path).path))
            if (it != member && (pin.size !in it.doneBytes..it.sizeBytes || it.doneBytes == it.sizeBytes && pin.size != it.sizeBytes) ||
                !LocalReattachmentBackingProof.stillCurrent(root, it.path, pin)) return null
            it.path to pin
        }
        if (!review.b.absent && review.b.physical != pins[member.path]) return null
        val have = engine.swarmSearchPieces(job.key.identity, job.token, job.place) ?: return null
        val range = review.b.plan.firstNativePiece.let { it until it + review.b.plan.count }
        if (range.last >= have.size || have.slice(range) != review.b.have) return null
        val folder = LocalStoppedReconstruction.destination(root.root, LocalStoppedReconstruction.newId())
        return Plan(review, root, files, pins, missing, have, folder).takeIf {
            current() && it.originalsCurrent() && engine.files(hash) == files &&
                LocalExclusiveRename.absent(folder.toPath()) && engine.availableMemberCopy(File(job.place), it.relative)
        }
    }

    private fun sync(dir: File) = FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }

    private fun records(root: File) = File(root, "member-recovery-receipts")
    private fun stamp(owner: String, path: String, index: Int, pin: LocalPinnedReadIdentity): String {
        val value = "$owner\u0000$path\u0000$index\u0000${pin.dev}:${pin.inode}:${pin.size}"
        return java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()
    }

    class Interrupted(val id: String, val file: LocalTransferFile, val witness: String)

    private fun confirmations(root: File) = File(root, "member-recovery-checkpoints")

    /** A second, explicit checkpoint never supplies attribution for a lost completion. */
    fun checkpoint(root: File, engine: LocalTorrentEngine, row: UnifiedTransferObservation,
                   reviewed: Interrupted, current: () -> Boolean): Boolean {
        val hash = row.key.identity.legacyLocator()
        fun stillCurrent(): Boolean {
            if (!current()) return false
            var found = false
            history(root, engine, row) {
                if (it.id == reviewed.id && it.file == reviewed.file && it.witness == reviewed.witness) found = true
            }
            return found && current()
        }
        return try {
            if (row.started != false || !stillCurrent()) return false
            val before = engine.status(hash)?.takeIf(row::matchesLocalLifecycle) ?: return false
            val check = engine.recheckRegistration(before, engine.checkTime(before.wantedBytes))
            if (check.outcome != io.github.gamesbyian.chunks.engine.LocalCommandOutcome.VERIFIED) return false
            val live = check.status?.takeIf(row::matchesLocalLifecycle) ?: return false
            // Other files may still be incomplete. This one has to be verified.
            if (!live.stopped || engine.files(hash, 32)?.singleOrNull { it.index == reviewed.file.index }
                    ?.let { it.path == reviewed.file.path && it.doneBytes == it.sizeBytes } != true || !stillCurrent()) return false
            val pieces = engine.swarmSearchPieces(row.key.identity, live.nativeReviewToken, live.savePath) ?: return false
            if (!engine.checkpointStoppedReconstruction(live, pieces) || !stillCurrent()) return false
            val directory = confirmations(root)
            if (directory.mkdir()) sync(root)
            if (directory.canonicalFile != directory || !current()) return false
            ExclusiveFsyncJournal.create(directory.toPath(), reviewed.id).use { it.append(reviewed.witness) }
            ExclusiveFsyncJournal.readCompleteLines(File(directory, "${reviewed.id}.log").toPath()) ==
                listOf(reviewed.witness) && engine.registrationCurrent(live)
        } catch (_: Exception) { false }
    }

    /** Only an exact retained mapping can display this historical credit. It grants no write authority. */
    fun history(root: File, engine: LocalTorrentEngine, row: UnifiedTransferObservation,
                pending: (Interrupted) -> Unit = {}): List<String> {
        val directory = records(root)
        if (!directory.isDirectory || directory.canonicalFile != directory) return emptyList()
        val hash = row.key.identity.legacyLocator()
        val owner = row.key.identity.encode()
        val current = engine.status(hash)?.takeIf(row::matchesLocalLifecycle) ?: return emptyList()
        val files = engine.files(hash, 32) ?: return emptyList()
        val registration = files.firstOrNull()?.registration ?: return emptyList()
        if (registration.token != row.localRegistration || registration.identity != row.key.identity) return emptyList()
        val declared = engine.declaredRelinkRoster(registration, files) ?: return emptyList()
        val offers = mutableListOf<Interrupted>()
        val messages = files.zip(declared).mapNotNull { (file, original) ->
            val id = file.path.substringBefore('/').removePrefix("merged-")
            if (file.path == original.path || !id.matches(Regex("[a-f0-9]{32}")) ||
                file.path != "merged-$id/${original.path.substringAfterLast('/')}" || file.doneBytes != file.sizeBytes)
                return@mapNotNull null
            val log = File(directory, "$id.log")
            if (!log.isFile) return@mapNotNull null
            val lines = ExclusiveFsyncJournal.readCompleteLines(log.toPath()) ?: return@mapNotNull null
            val fields = lines.firstOrNull()?.split(' ') ?: return@mapNotNull null
            if (fields.size != 4 || fields[0] != "M1" || fields[1] != owner) return@mapNotNull null
            val donors = fields[2].split('/').map { TorrentIdentity.decode(it) ?: return@mapNotNull null }
            val gain = fields[3].toLongOrNull()?.takeIf { it in 1..file.sizeBytes } ?: return@mapNotNull null
            if (donors.size !in 1..LocalStoppedSwarmReview.MAX_BYTE_CHECKS ||
                donors.distinct().size != donors.size || row.key.identity in donors) return@mapNotNull null
            val path = File(current.savePath, file.path)
            val pin = LocalPinnedReadIdentity.from(Os.lstat(path.path))
            if (lines.getOrNull(1) != "ATTACH " + stamp(lines.first(), path.canonicalPath, file.index, pin)) return@mapNotNull null
            if (lines.size == 3 && lines.last() == "VERIFIED")
                return@mapNotNull tr("local_member_recovery.recovered_bytes_from",
                    "{path} · {gain} recovered bytes from {donors}",
                    file.path, gain, donors.joinToString { it.encode() })
            if (lines.size != 2) return@mapNotNull null
            val witness = "CHECKPOINT " + stamp(lines.joinToString("\n"), path.canonicalPath, file.index, pin)
            val directory = confirmations(root)
            val saved = File(directory, "$id.log")
            if (directory.canonicalFile == directory && saved.isFile &&
                ExclusiveFsyncJournal.readCompleteLines(saved.toPath()) == listOf(witness))
                return@mapNotNull tr("local_member_recovery.saved_after_a_separate_recheck_no_recovery",
                    "{path} · Saved after a separate recheck. No recovery credit confirmed.",
                    file.path)
            if (current.stopped &&
                LocalExclusiveRename.absent(saved.toPath())) offers += Interrupted(id, file, witness)
            tr("local_member_recovery.recovery_of_was_interrupted_no_recovery_credit",
                "Recovery of {path} was interrupted. No recovery credit confirmed.",
                file.path)
        }
        if (!engine.registrationCurrent(current)) return emptyList()
        offers.forEach(pending)
        return messages
    }

    fun run(engine: LocalTorrentEngine, plan: Plan, privateRoot: File,
            progress: (Long) -> Unit = {}, switching: () -> Unit = {},
            cancelled: () -> Boolean): LocalStoppedReconstruction.Result {
        val review = plan.review
        val job = review.b.job
        val hash = job.key.identity.legacyLocator()
        var created = false
        var sent = false
        fun stopped() = LocalStoppedReconstruction.Result(0, when {
            sent -> tr("local_member_recovery.the_mapping_or_recheck_is_uncertain_refresh",
                "The mapping or recheck is uncertain. Refresh Details and check the stopped layout. No retry occurred.")
            created -> tr("local_member_recovery.the_transfer_was_not_switched_an_independent",
                "The transfer was not switched. An independent copy may remain at {copy}.",
                plan.copy)
            else -> tr("local_member_recovery.no_copy_made_check_the_files_and", "No copy made. Check the files and available space again.")
        })
        return try {
            if (job.member != plan.file || !review.completeTarget || !plan.originalsCurrent() ||
                plan.place.root.usableSpace < job.readSize + LocalPayloadCopy.SPACE_MARGIN_BYTES) return stopped()
            LocalStoppedSwarmReview.prepare(engine, review, cancelled, progress) { image ->
            val imageDigest = image.sha256(cancelled)
            val directory = records(privateRoot)
            if (directory.mkdir()) sync(privateRoot)
            if (directory.canonicalFile != directory || cancelled()) return@prepare stopped()
            val id = plan.folder.name.removePrefix("merged-")
            if (plan.folder != LocalStoppedReconstruction.destination(plan.place.root, id)) return@prepare stopped()
            ExclusiveFsyncJournal.create(directory.toPath(), id).use { journal ->
                val owner = job.key.identity.encode()
                val donors = review.donors.map { it.sample.job.key.identity.encode() }.distinct().joinToString("/")
                val header = "M1 $owner $donors ${review.evidence.compatible}"
                journal.append(header)
                synchronized(engine) {
                    if (cancelled() || !plan.originalsCurrent() || engine.files(hash) != plan.roster ||
                        !engine.availableMemberCopy(File(job.place), plan.relative)) return@use stopped()
                    Files.createDirectory(plan.folder.toPath())
                    created = true
                }
                val folder = LocalReattachmentBackingProof.Place.observe(plan.folder) ?: return@use stopped()
                sync(plan.place.root)
                FileChannel.open(plan.copy.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS).use { out ->
                    with(LocalStoppedReconstruction) { out.writeImage(image, cancelled) }
                    out.force(true)
                }
                sync(plan.folder)
                val pin = LocalPinnedReadIdentity.from(Os.lstat(plan.copy.path))
                fun current() = folder.current() && plan.originalsCurrent() &&
                    LocalReattachmentBackingProof.stillCurrent(plan.place, plan.relative, pin)
                fun matches() = current() && LocalPinnedPayloadRead.withPinnedBytes(plan.place.root, plan.copy, pin,
                    { false }, {}) { copied, digest ->
                    digest == imageDigest && review.b.plan.verifiedMap(copied, review.expected) { false }
                } && current()
                if (cancelled() || !matches() ||
                    !LocalStoppedSwarmReview.unchanged(engine, review) || engine.files(hash) != plan.roster) return@use stopped()
                val index = plan.file.index
                val identity = LocalBackingIdentity(pin.dev, pin.inode, pin.size)
                if (cancelled()) return@use stopped()
                switching()
                journal.append("ATTACH " + stamp(header, plan.copy.canonicalPath, index, pin))
                sent = true
                val result = engine.relinkFiles(hash, job.token, job.place, mapOf(index to plan.relative),
                    // The check after a layout change takes proportionally longer for a large roster.
                    mapOf(index to identity), checkTimeoutMs = engine.checkTime(plan.roster.sumOf { it.sizeBytes }, 120_000L),
                    reviewCurrent = {
                        !cancelled() && current() && review.donors.all { donor ->
                            val source = donor.sample
                            engine.status(source.job.key.identity.legacyLocator())?.let(source.job::matches) == true &&
                                source.physical.matches(Os.lstat(source.backing.path))
                        }
                    })
                if (result is LocalFileRelink.Refused) {
                    sent = false
                    return@use stopped()
                }
                if (result !is LocalFileRelink.Relinked || !result.verified) return@use stopped()
                val live = engine.status(hash) ?: return@use stopped()
                val proof = engine.readVerifiedInfohashes(hash) ?: return@use stopped()
                val files = engine.files(hash) ?: return@use stopped()
                val pieces = engine.swarmSearchPieces(job.key.identity, live.nativeReviewToken, job.place) ?: return@use stopped()
                val left = files.count { it.index != index && it.doneBytes != it.sizeBytes }
                if (proof.identity != job.key.identity || proof.nativeRegistration != live.nativeReviewToken ||
                    !live.stopped || (live.progressPpm == 1_000_000) != (left == 0) || live.savePath != job.place ||
                    files.size != plan.roster.size || files.zip(plan.roster).any { (file, prior) ->
                        // A finished file stays finished. The piece map decides about the unfinished ones: a stopped
                        // download can count blocks of a partial piece that the recheck drops.
                        val finished = prior.index == index || prior.doneBytes == prior.sizeBytes
                        file != prior.copy(registration = file.registration,
                            doneBytes = if (finished) prior.sizeBytes else file.doneBytes,
                            path = if (prior.index == index) plan.relative else prior.path)
                    } || !plan.keptPieces(pieces) || !engine.checkpointStoppedReconstruction(live, pieces) ||
                    !matches() || !review.originalsIntact()) return@use stopped()
                journal.append("VERIFIED")
                LocalStoppedReconstruction.Result(review.evidence.compatible.toLong(),
                    tr("local_member_recovery.recovered_bytes_in_transfer_stopped_existing_files",
                        "Recovered {compatible} bytes in {relative}. {detail} Transfer stopped. Existing files were kept.",
                        review.evidence.compatible, plan.relative, (if (left == 0) tr("local_member_recovery.all_files_verified", "All files verified.") else tr("local_member_recovery.that_file_is_verified_other_file_is",
                            "That file is verified. {left} other file{left, plural, one { is} other {s are}} still incomplete.",
                            left))))
            }
            } ?: stopped()
        } catch (_: Exception) { stopped() }
    }
}
