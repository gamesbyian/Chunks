package io.github.gamesbyian.chunks

import android.system.Os
import io.github.gamesbyian.chunks.engine.LocalBackingIdentity
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/** Complete one independently verifiable file. A native layout checkpoint owns recovery
 * after dispatch. Before dispatch even an interrupted copy cannot change a registration. */
internal object LocalMemberRecovery {
    class Plan(
        val review: LocalStoppedSwarmReview.Review,
        val place: LocalReattachmentBackingProof.Place,
        val roster: List<LocalTransferFile>,
        val pins: Map<String, LocalPinnedReadIdentity>,
        val folder: File
    ) {
        val file = review.b.file
        val relative = folder.name + "/" + file.path.substringAfterLast('/')
        val copy = File(place.root, relative)
        fun originalsCurrent() = place.current() && pins.all { (path, pin) ->
            LocalReattachmentBackingProof.stillCurrent(place, path, pin)
        }
    }

    fun check(engine: LocalTorrentEngine, row: UnifiedTransferObservation, member: LocalTransferFile,
              sources: List<LocalStoppedSwarmReview.Job>, current: () -> Boolean): Plan? {
        if (!current()) return null
        val job = LocalStoppedSwarmReview.memberTarget(engine, row, member) ?: return null
        val root = LocalReattachmentBackingProof.Place.observe(File(job.place)) ?: return null
        val hash = job.key.identity.legacyLocator()
        val files = engine.files(hash) ?: return null
        if (member !in files || files.any { !it.belongsTo(row) }) return null
        val pins = files.associate {
            val pin = LocalPinnedReadIdentity.from(Os.lstat(File(root.root, it.path).path))
            if (it != member && pin.size != it.sizeBytes ||
                !LocalReattachmentBackingProof.stillCurrent(root, it.path, pin)) return null
            it.path to pin
        }
        val review = LocalStoppedSwarmReview.reviewSources(engine, sources, job, current) {} ?: return null
        if (!review.completeTarget || review.b.absent || review.b.physical != pins[member.path]) return null
        val folder = LocalStoppedReconstruction.destination(root.root, LocalStoppedReconstruction.newId())
        return Plan(review, root, files, pins, folder).takeIf {
            current() && it.originalsCurrent() && engine.files(hash) == files &&
                LocalExclusiveRename.absent(folder.toPath()) && engine.availableMemberCopy(File(job.place), it.relative)
        }
    }

    private fun sync(dir: File) = FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }

    fun run(engine: LocalTorrentEngine, plan: Plan, cancelled: () -> Boolean): LocalStoppedReconstruction.Result {
        val review = plan.review
        val job = review.b.job
        val hash = job.key.identity.legacyLocator()
        var created = false
        var sent = false
        fun stopped() = LocalStoppedReconstruction.Result(0, when {
            sent -> "The mapping or recheck is uncertain. Refresh Details and check the stopped layout. No retry occurred."
            created -> "The transfer was not switched. An independent copy may remain at ${plan.copy}."
            else -> "No copy made. Check the files and available space again."
        })
        return try {
            if (job.member != plan.file || !review.completeTarget || !plan.originalsCurrent() ||
                plan.place.root.usableSpace < job.readSize + LocalPayloadCopy.SPACE_MARGIN_BYTES) return stopped()
            val bytes = LocalStoppedSwarmReview.prepare(engine, review, cancelled) {} ?: return stopped()
            synchronized(engine) {
                if (cancelled() || !plan.originalsCurrent() || engine.files(hash) != plan.roster ||
                    !engine.availableMemberCopy(File(job.place), plan.relative)) return stopped()
                Files.createDirectory(plan.folder.toPath())
                created = true
            }
            val folder = LocalReattachmentBackingProof.Place.observe(plan.folder) ?: return stopped()
            sync(plan.place.root)
            FileChannel.open(plan.copy.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS).use { out ->
                val data = ByteBuffer.wrap(bytes)
                while (data.hasRemaining()) check(!cancelled() && out.write(data) > 0)
                out.force(true)
            }
            sync(plan.folder)
            val pin = LocalPinnedReadIdentity.from(Os.lstat(plan.copy.path))
            fun current() = folder.current() && plan.originalsCurrent() &&
                LocalReattachmentBackingProof.stillCurrent(plan.place, plan.relative, pin)
            fun matches() = current() && LocalPinnedPayloadRead.captureForReview(plan.place.root, plan.copy, pin,
                { false }) {}.contentEquals(bytes) && current()
            if (cancelled() || !matches() || !review.b.plan.verifiedMap(bytes, review.expected, cancelled) ||
                !LocalStoppedSwarmReview.unchanged(engine, review) || engine.files(hash) != plan.roster) return stopped()
            val index = plan.file.index
            val identity = LocalBackingIdentity(pin.dev, pin.inode, pin.size)
            sent = true
            val result = engine.relinkFiles(hash, job.token, job.place, mapOf(index to plan.relative),
                mapOf(index to identity), reviewCurrent = {
                    !cancelled() && current() && review.donors.all { donor ->
                        val source = donor.sample
                        engine.status(source.job.key.identity.legacyLocator())?.let(source.job::matches) == true &&
                            source.physical.matches(Os.lstat(source.backing.path))
                    }
                })
            if (result is LocalFileRelink.Refused) {
                sent = false
                return stopped()
            }
            if (result !is LocalFileRelink.Relinked || !result.verified) return stopped()
            val live = engine.status(hash) ?: return stopped()
            val proof = engine.readVerifiedInfohashes(hash) ?: return stopped()
            val files = engine.files(hash) ?: return stopped()
            val pieces = engine.swarmSearchPieces(job.key.identity, live.nativeReviewToken, job.place) ?: return stopped()
            if (proof.identity != job.key.identity || proof.nativeRegistration != live.nativeReviewToken ||
                !live.stopped || live.progressPpm != 1_000_000 || live.savePath != job.place ||
                files.size != plan.roster.size || files.zip(plan.roster).any { (file, prior) ->
                    file != prior.copy(registration = file.registration, doneBytes = prior.sizeBytes,
                        path = if (prior.index == index) plan.relative else prior.path)
                } || !pieces.all { it } || !engine.checkpointStoppedReconstruction(live, pieces) ||
                !matches() || !review.originalsIntact()) return stopped()
            LocalStoppedReconstruction.Result(review.evidence.compatible.toLong(),
                "Recovered ${review.evidence.compatible} bytes in ${plan.relative}. All files verified. Transfer stopped. The original was kept.")
        } catch (_: Exception) { stopped() }
    }
}
