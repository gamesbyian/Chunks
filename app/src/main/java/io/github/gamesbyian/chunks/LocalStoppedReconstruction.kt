package io.github.gamesbyian.chunks

import android.system.Os
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalMovedFolderRebind
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID

/** An independent copy. Neither original nor any existing destination is opened for writing. */
internal object LocalStoppedReconstruction {
    private val idPattern = Regex("[a-f0-9]{32}")
    private const val REFUSED = "The stopped jobs, storage or verified pieces changed. No folder switch was attempted."
    private const val UNCERTAIN = "Check the destination folder and run Recheck files before starting. No retry occurred."
    fun newId() = UUID.randomUUID().toString().replace("-", "")
    fun destination(root: File, id: String): File {
        require(idPattern.matches(id))
        return File(root, "merged-$id")
    }
    private fun records(root: File) = File(root, "stopped-merge-receipts")
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun sync(folder: File) = FileChannel.open(folder.toPath(), StandardOpenOption.READ).use { it.force(true) }

    class Result(val recovered: Long, val message: String)
    private fun blocked(message: String) = Result(0, message)

    // Preserve existing v1 receipt keys. A hybrid must never inherit its v1-only history.
    private fun TorrentIdentity.receiptKey() = if (v2 == null) requireNotNull(v1) else encode()

    private fun confirmedOnDisk(folder: File, engine: LocalTorrentEngine, owner: TorrentIdentity, expected: String, bitmap: String?): Boolean {
        val hash = owner.legacyLocator()
        val inventory = engine.readVerifiedFileInventory(hash, 1) ?: return false
        val row = inventory.status
        if (!row.stopped || row.savePath != folder.path || row.error != null ||
            row.automaticallyManaged || row.waitingForSlot) return false
        val file = inventory.files.singleOrNull() ?: return false
        val identity = engine.readVerifiedInfohashes(hash)?.identity ?: return false
        if (identity != owner) return false
        val plan = io.github.gamesbyian.chunks.engine.StoppedPieceComparison.review(
            engine.comparisonMetainfo(hash) ?: return false, identity) ?: return false
        if (file.path != plan.name || file.sizeBytes != plan.size.toLong() || file.doneBytes != row.doneBytes) return false
        val pieces = if (bitmap == null) List(plan.count) { true } else {
            if (bitmap.length != plan.count || bitmap.any { it != '0' && it != '1' }) return false
            bitmap.map { it == '1' }
        }
        if (!engine.registrationCurrent(row) || pieces.indices.any { engine.hasVerifiedPiece(hash, it) != pieces[it] }) return false
        val backing = File(folder, file.path)
        val physical = LocalPinnedReadIdentity.from(Os.lstat(backing.absolutePath))
        val bytes = LocalPinnedPayloadRead.captureForReview(folder, backing, physical, { false }) {}
        return digest(bytes) == expected && plan.verifiedMap(bytes, pieces) { false } && engine.registrationStillStopped(row)
    }

    /** Cold readback only. A receipt never grants access to another folder or authorizes a replay. */
    fun history(root: File, engine: LocalTorrentEngine, owner: TorrentIdentity, token: String): List<String> {
        val hash = owner.legacyLocator()
        val folder = records(root)
        if (Files.notExists(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        require(folder.canonicalFile == folder)
        val logs = requireNotNull(folder.listFiles()).also { require(it.size <= 256) }
        val before = requireNotNull(engine.status(hash))
        require(token.isNotBlank() && before.nativeReviewToken == token && !before.identityUnresolved)
        require(engine.readVerifiedInfohashes(hash)?.identity == owner)
        val entries = logs.mapNotNull { log ->
            if (!log.name.endsWith(".log") || !idPattern.matches(log.nameWithoutExtension)) return@mapNotNull null
            val lines = ExclusiveFsyncJournal.readCompleteLines(log.toPath()) ?: error("Unreadable stopped merge record")
            val fields = lines.firstOrNull()?.split(' ') ?: error("Interrupted stopped merge record")
            if (fields.getOrNull(2) != owner.receiptKey()) return@mapNotNull null
            val partial = fields[0] == "R2" && fields.size == 8
            require(partial || fields[0] == "V1" && fields.size == 6)
            val remainder = if (partial) " ${fields[7].toLong()} bytes remained missing." else ""
            val expected = destination(root, log.nameWithoutExtension)
            val stage = when (lines.last()) {
                "VERIFIED" -> "Previously verified ${fields[3].toLong()} recovered bytes.$remainder"
                "REFUSED" -> "Folder switch refused. Both originals were kept."
                "SWITCH" -> if (before.savePath == expected.path && confirmedOnDisk(expected, engine, owner, fields[5], fields.getOrNull(6)))
                    "Interrupted switch. The current stopped piece map independently verifies.$remainder No action was repeated."
                else "Folder switch unconfirmed. Recheck the current destination before starting."
                else -> "Interrupted before switching. An incomplete copy may remain."
            }
            val location = if (before.savePath == expected.path) "Current destination." else "Not the current destination."
            "$stage $location ${expected.path}"
        }
        require(engine.registrationCurrent(before))
        return entries
    }

    /** Called under LocalDetailsRuns. After native dispatch, settle by observation even if the screen closes. */
    fun run(engine: LocalTorrentEngine, review: LocalStoppedSwarmReview.Review, root: File, id: String,
            cancelled: () -> Boolean, switching: () -> Unit = {}, progress: (Long) -> Unit): Result {
        val source = review.a.job
        val target = review.b.job
        val hash = target.key.identity.legacyLocator()
        val receipt = target.key.identity.receiptKey()
        val folder = destination(root, id)
        val name = review.b.file.path
        val file = File(folder, name)
        var attempted = false
        var created = false
        return try {
            if (!review.recoverable || cancelled() || root.canonicalFile != root || file.parentFile != folder ||
                !Files.notExists(folder.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                root.usableSpace < target.size + LocalPayloadCopy.SPACE_MARGIN_BYTES) return blocked(REFUSED)
            val bytes = LocalStoppedSwarmReview.prepare(engine, review, cancelled, progress) ?: return blocked(REFUSED)
            val left = engine.status(source.key.identity.legacyLocator())?.takeIf { LocalStoppedSwarmReview.job(it) == source }
                ?: return blocked(REFUSED)
            val right = engine.status(hash)?.takeIf { LocalStoppedSwarmReview.job(it) == target }
                ?: return blocked(REFUSED)
            val directory = records(root)
            if (directory.mkdir()) sync(root)
            if (directory.canonicalFile != directory || !directory.isDirectory || cancelled()) return blocked(REFUSED)
            val prior = directory.listFiles() ?: return blocked(REFUSED)
            if (prior.size >= 256 || prior.any { log ->
                    val lines = ExclusiveFsyncJournal.readCompleteLines(log.toPath())
                    lines.isNullOrEmpty() || lines.first().split(' ').getOrNull(2) == receipt &&
                        "SWITCH" in lines && lines.last() !in setOf("VERIFIED", "REFUSED")
                }) return blocked("Review earlier stopped merge receipts first. Nothing was copied.")
            ExclusiveFsyncJournal.create(directory.toPath(), id).use { journal ->
                val details = "${source.key.identity.encode()} $receipt ${review.evidence.compatible} ${bytes.size} ${digest(bytes)}"
                val bitmap = review.expected.joinToString("") { if (it) "1" else "0" }
                journal.append(if (review.completeTarget) "V1 $details" else "R2 $details $bitmap ${review.remaining}")
                if (cancelled()) return blocked(REFUSED)
                Files.createDirectory(folder.toPath())
                created = true
                sync(root)
                FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS).use { out ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) {
                        check(!cancelled() && out.write(buffer) > 0)
                    }
                    out.force(true)
                }
                sync(folder)
                val staged = requireNotNull(LocalExclusiveRename.observe(file.toPath()))
                check(staged.links == 1)
                fun identical(stop: () -> Boolean): Boolean {
                    val stat = Os.lstat(file.absolutePath)
                    if (stat.st_nlink != 1L || LocalExclusiveRename.observe(file.toPath()) != staged) return false
                    val observed = LocalPinnedPayloadRead.captureForReview(folder, file, LocalPinnedReadIdentity.from(stat), stop) {}
                    return bytes.contentEquals(observed) && review.b.plan.verifiedMap(observed, review.expected, stop)
                }
                check(identical(cancelled) && LocalStoppedSwarmReview.unchanged(engine, review) && !cancelled())
                switching()
                if (cancelled()) return blocked("Stopped before switching. Independent copy kept at ${folder.path}.")
                journal.append("SWITCH")
                attempted = true
                val result = engine.switchToReconstruction(left, right, folder, name, staged) { !cancelled() }
                if (result is LocalMovedFolderRebind.Refused) {
                    journal.append("REFUSED")
                    return blocked("The folder switch was refused. Independent copy kept at ${folder.path}.")
                }
                check(result is LocalMovedFolderRebind.Rebound && result.persisted && result.untouched)
                val moved = requireNotNull(engine.status(hash))
                check(moved.nativeReviewToken == target.token && moved.savePath == folder.path && moved.stopped)
                val checked = engine.recheckRegistration(moved)
                check(checked.outcome == LocalCommandOutcome.VERIFIED)
                val row = requireNotNull(checked.status)
                val expectedState = if (review.completeTarget) row.progressPpm == 1_000_000 &&
                    row.state in setOf(LocalTransferState.SEEDING, LocalTransferState.FINISHED)
                else row.progressPpm < 1_000_000 && row.state == LocalTransferState.DOWNLOADING
                check(expectedState && row.stopped && row.doneBytes == target.size - review.remaining &&
                    row.nativeReviewToken == target.token && row.savePath == folder.path &&
                    row.payloadDownloadedBytes == right.payloadDownloadedBytes && row.payloadUploadedBytes == right.payloadUploadedBytes)
                check(engine.checkpointStoppedReconstruction(row, review.expected) && identical { false } &&
                    review.originalsIntact() && engine.registrationStillStopped(moved) &&
                    LocalStoppedSwarmReview.job(requireNotNull(engine.status(source.key.identity.legacyLocator()))) == source)
                journal.append("VERIFIED")
                val coverage = if (review.completeTarget) "Every piece verified." else "${review.remaining} bytes still missing."
                Result(review.evidence.compatible.toLong(),
                    "Recovered ${review.evidence.compatible} bytes. $coverage Destination stopped in ${folder.path}. Both originals were kept.")
            }
        } catch (_: Exception) {
            blocked(when {
                attempted -> "$UNCERTAIN Check ${folder.path}."
                created -> "Stopped before switching. A partial copy may remain in ${folder.path}. Both originals were kept."
                else -> REFUSED
            })
        }
    }
}
