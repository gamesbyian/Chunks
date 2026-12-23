package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Environment
import android.os.StatFs
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.ZipArchiveInventory
import io.github.gamesbyian.chunks.model.ZipCentralDirectoryTypes
import io.github.gamesbyian.chunks.model.ZipEntryPreflight
import io.github.gamesbyian.chunks.model.ZipPreflightLimits
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.PublicationAlreadyRecorded
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * A complete ZIP inside a Local transfer, saved member by member to Downloads/Chunks Exports.
 *
 * The ZIP's bytes are checked against the torrent's verified pieces through the same descriptor
 * that is decoded (a private copy up to 128 MiB, otherwise the completed file pinned in place).
 * Review decodes every member once, checking its declared size and CRC, and records its SHA-256.
 * Save captures and checks the ZIP again, requires the same whole-file SHA-256, and streams each
 * chosen member through the same size and CRC check to the owned publisher, which independently
 * reads the new row back against the reviewed SHA-256 before publishing it. Each member has its
 * own durable operation ID; an existing record is reported, never replayed. The ZIP is never
 * modified or deleted.
 */
internal object LocalZipTransferExtraction {
    const val MAX_ZIP_BYTES = 64L * 1024 * 1024 * 1024
    const val MAX_FILES = 1_000
    private val LIMITS = ZipPreflightLimits(maxEntries = MAX_FILES, maxDeclaredBytes = MAX_ZIP_BYTES)

    data class Review(val hash: String, val token: String, val place: String, val full: TorrentIdentity?,
                      val zips: List<LocalTransferFile>)

    data class Member(val path: String, val size: Long, val sha256: String) {
        val name get() = path.substringAfterLast('/')
        /** The owned publisher disallows commas; shown before Save. */
        val requestedName get() = name.replace(',', '_')
        val supported get() = size <= OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES &&
            OwnedMediaStoreDocumentPublication.zipMemberMime(requestedName) != null
    }

    sealed interface Inspection {
        data class Verified(val file: LocalTransferFile, val zipSha256: String, val members: List<Member>,
                            /** Saving needs the archive password again; it is never kept with the review. */
                            val encrypted: Boolean = false) : Inspection
        /** Nothing was decoded: the ZIP has protected files and no password, or the wrong one, was given. */
        data class NeedsPassword(val refused: Boolean) : Inspection
        data class Refused(val reason: String) : Inspection
    }

    sealed interface Outcome {
        data class Saved(val saved: Int, val previously: Int, val unverified: Int, val requested: Int,
                         val wholeArchive: Boolean = false) : Outcome
        data class NeedsAttention(val saved: Int, val previously: Int, val unverified: Int, val requested: Int,
                                  val operationId: String) : Outcome
        data class Refused(val reason: String) : Outcome
        /** An unexpected failure with no counts: never described as nothing saved. */
        data object Uncertain : Outcome
    }

    fun complete(file: LocalTransferFile) = file.wanted && file.priority > 0 && file.doneBytes == file.sizeBytes &&
        file.sizeBytes in 22L..MAX_ZIP_BYTES

    fun review(engine: LocalTorrentEngine, infoHash: String): Review? {
        val inventory = engine.readVerifiedFileInventory(infoHash, RarVolumeCandidates.MAX_FILES) ?: return null
        val status = inventory.status
        val zips = inventory.files.filter { it.path.endsWith(".zip", ignoreCase = true) && it.sizeBytes > 0 }
        return Review(status.infoHash, status.nativeReviewToken, status.savePath, status.verifiedV2Identity, zips)
    }

    fun matches(engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile): Boolean {
        val current = review(engine, reviewed.hash) ?: return false
        return current.full == reviewed.full && current.token == reviewed.token && current.place == reviewed.place &&
            file in current.zips
    }

    private fun stage(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                      cancelled: () -> Boolean): LocalArchiveInputStage? {
        if (file !in reviewed.zips || !complete(file) || cancelled() || !matches(engine, reviewed, file)) return null
        return LocalArchiveInventory.captureFileInputStage(engine, reviewed.hash, reviewed.token, reviewed.place,
            reviewed.full, file, context.cacheDir, cancelled) { !cancelled() && matches(engine, reviewed, file) }
    }

    /** The ZIP through its lent descriptor; /proc reopens that exact open file, never the pathname. */
    private fun <T> withZip(staged: LocalArchiveInputStage, use: (File) -> T): T? =
        staged.withReadOnlyVolumes { volumes ->
            val volume = volumes.singleOrNull() ?: return@withReadOnlyVolumes null
            use(File("/proc/self/fd/${volume.descriptor.fd}"))
        }

    fun inspect(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                password: CharArray? = null, authorized: () -> Boolean): Inspection {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        val staged = stage(context, engine, reviewed, file, ::cancelled)
            ?: return Inspection.Refused("The ZIP's bytes could not be matched to the torrent's verified pieces.")
        return staged.use { input ->
            val zipSha = input.sha256.singleOrNull() ?: return@use Inspection.Refused("The ZIP could not be read.")
            // A refusal is returned from inside the lending lambda so its reason survives either stage.
            val decoded = withZip(input) { path ->
                try { decodeAll(path, password, ::cancelled) to encrypted(path) } catch (refusal: Refusal) { refusal }
            }
            val members = when (decoded) {
                is Refusal -> return@use decoded.password?.let(Inspection::NeedsPassword) ?: Inspection.Refused(decoded.reason)
                is Pair<*, *> -> (decoded.first as List<*>).filterIsInstance<Member>()
                else -> return@use Inspection.Refused("The ZIP could not be read.")
            }
            when {
                cancelled() -> Inspection.Refused("Review was cancelled.")
                !input.intact() || !matches(engine, reviewed, file) ->
                    Inspection.Refused("The ZIP or its transfer changed during review.")
                else -> Inspection.Verified(file, zipSha, members, encrypted = (decoded as Pair<*, *>).second == true)
            }
        }
    }

    /** [password] is set when only a password, or a different one (true), is missing. */
    internal class Refusal(val reason: String, val password: Boolean? = null) : Exception()

    private fun encrypted(path: File) = ZipCentralDirectoryTypes.scan(path, MAX_FILES).encrypted

    /** Every member decoded once, each checked against its declared size and CRC. */
    internal fun decodeAll(path: File, password: CharArray? = null, cancelled: () -> Boolean): List<Member> {
        val preflight = ZipArchiveInventory.inspect(path, LIMITS, MAX_ZIP_BYTES, LocalZipMemberSource::describe)
        if (preflight.status == ZipPreflightStatus.BLOCKED)
            throw Refusal(preflight.reasons.firstOrNull() ?: "The ZIP's directory is unsafe.")
        if (preflight.fileCount == 0) throw Refusal("The ZIP contains no files.")
        val encrypted = encrypted(path)
        if (encrypted && (password == null || password.isEmpty())) throw Refusal("This ZIP needs a password.", password = false)
        val members = mutableListOf<Member>()
        try {
            LocalZipMemberSource.open(path, encrypted, password).use { zip ->
                for (entry in zip.entries) {
                    if (cancelled()) throw Refusal("Review was cancelled.")
                    if (entry.directory) continue
                    if (ZipEntryPreflight.canonicalPath(entry.name, false, LIMITS.maxDepth) != entry.name)
                        throw Refusal("A ZIP member has an unsafe name.")
                    if (entry.size !in 0L..MAX_ZIP_BYTES || entry.crc?.let { it < 0 } == true || entry.compressedSize < 0)
                        throw Refusal("A ZIP member has an unknown size or CRC.")
                    members += Member(entry.name, entry.size,
                        LocalSingleZipMediaStoreExport.sha256Checked(
                            LocalSingleZipMediaStoreExport.checkedStream(entry.open(), entry.size, entry.crc, cancelled)))
                }
            }
        } catch (refusal: Refusal) {
            throw refusal
        } catch (_: Exception) {
            if (cancelled()) throw Refusal("Review was cancelled.")
            // ZipCrypto recognises only most wrong passwords; the rest surface as a failed check. Either may be retyped.
            if (encrypted) throw Refusal("The password is wrong, or a file failed its integrity check.", password = true)
            throw Refusal("A file uses an unsupported method or failed its size or CRC check.")
        }
        if (members.size != preflight.fileCount) throw Refusal("The ZIP's directory changed during review.")
        return members
    }

    /** Free space left for saved files after a platform-like reserve of the shared volume. */
    fun reserve(total: Long) = (total / 10).coerceIn(64L shl 20, 500L shl 20)

    fun fits(bytes: Long, available: Long, total: Long): Boolean =
        bytes >= 0 && total > 0 && available in 0..total && available - reserve(total) >= bytes

    fun downloadsSpace(): Pair<Long, Long>? = try {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        StatFs(downloads.path).let { it.availableBytes to it.totalBytes }
            .takeIf { (free, total) -> total > 0 && free in 0..total }
    } catch (_: Exception) { null }

    fun forecast(zipBytes: Long, output: Long, room: Pair<Long, Long>?): String {
        val staging = if (zipBytes <= io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan.CaptureBudget.DISK.selectedBytes)
            zipBytes else 0L
        val peak = Math.addExact(output, staging)
        val estimate = "Extract all supported files · up to $output output bytes and $staging temporary ZIP bytes. " +
            "Estimated peak growth if both use one volume · $peak bytes before filesystem overhead."
        val (free, total) = room ?: return "$estimate Downloads free space unknown. Saving requires a fresh check."
        val headroom = (free - reserve(total)).coerceAtLeast(0L)
        val warning = when {
            !fits(output, free, total) -> "All new outputs may not fit. Choose fewer files or free space."
            peak > headroom -> "Temporary storage could exceed headroom. Choose fewer files or free space."
            else -> "Estimated remaining headroom on one volume · ${headroom - peak} bytes."
        }
        return "$estimate At review, Downloads had $free bytes available, with ${reserve(total)} bytes reserved. $warning"
    }

    fun save(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
             chosen: Set<String>, password: CharArray? = null, authorized: () -> Boolean): Outcome =
        saveChosen(context, engine, reviewed, verified, chosen, password, authorized).also {
            val saved = when (it) {
                is Outcome.Saved -> it.saved
                is Outcome.NeedsAttention -> it.saved
                else -> 0
            }
            recordSavedFiles(engine, reviewed.hash, io.github.gamesbyian.chunks.model.TransferActionKind.EXTRACT, saved,
                all = it is Outcome.Saved && it.unverified == 0 && it.saved + it.previously == it.requested)
        }

    private fun saveChosen(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
                           chosen: Set<String>, password: CharArray?, authorized: () -> Boolean): Outcome {
        if (verified.encrypted && (password == null || password.isEmpty())) return Outcome.Refused("Enter the ZIP's password to save its files.")
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        val wanted = verified.members.filter { it.path in chosen && it.supported }
        if (wanted.isEmpty() || wanted.size != chosen.size) return Outcome.Refused("Choose supported files to save.")
        val room = downloadsSpace() ?: return Outcome.Refused("Free space in Downloads could not be read.")
        val needed = wanted.filter { !Files.exists(journal(context, operationId(context, reviewed, verified, it)), LinkOption.NOFOLLOW_LINKS) }
            .sumOf { it.size }
        if (!fits(needed, room.first, room.second)) return Outcome.Refused("Downloads does not have enough free space.")
        val staged = stage(context, engine, reviewed, verified.file, ::cancelled)
            ?: return Outcome.Refused("The ZIP's bytes could not be matched to the torrent's verified pieces.")
        return staged.use { input ->
            if (input.sha256.singleOrNull() != verified.zipSha256)
                return@use Outcome.Refused("The ZIP changed since it was reviewed. Review it again.")
            // Staging may consume the same volume as Downloads. Check with the stage still held.
            val afterStage = downloadsSpace() ?: return@use Outcome.Refused("Downloads space could not be confirmed after staging.")
            if (!fits(needed, afterStage.first, afterStage.second))
                return@use Outcome.Refused("Too little space after preparing the ZIP. Choose fewer files or free space.")
            val outcome = withZip(input) { path -> saveMembers(context, engine, reviewed, verified, wanted, input, path, password, ::cancelled) }
                ?: return@use Outcome.Refused("The ZIP could not be read.")
            if (outcome !is Outcome.Saved) return@use outcome
            // Every file of this exact ZIP is verified in Downloads: record it for source cleanup.
            val keys = verified.members.map { operationId(context, reviewed, verified, it) }
            val whole = verified.members.size <= LocalRarGroupOutputs.MAX_RECORDED &&
                keys.all { verifiedPublished(context, it) } &&
                LocalRarGroupOutputs.record(context, groupId(context, reviewed, verified.file, verified.zipSha256), keys)
            outcome.copy(wholeArchive = whole)
        }
    }

    /**
     * Automatic extraction (O053) for an approved transfer: every supported file already at the ZIP's top
     * level under its exact name, each with its own receipt. Nothing is renamed or flattened automatically;
     * other files stay available to manual review. Null when nothing qualified.
     */
    fun extractAutomatically(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                             authorized: () -> Boolean): Outcome? {
        val verified = when (val inspected = inspect(context, engine, reviewed, file, null, authorized)) {
            is Inspection.Verified -> inspected
            is Inspection.Refused -> return Outcome.Refused(inspected.reason)
            is Inspection.NeedsPassword -> return Outcome.Refused("This ZIP needs a password. Review it in Details to save its files.")
        }
        val chosen = verified.members.filter { it.supported && it.requestedName == it.path }.map { it.path }.toSet()
        if (chosen.isEmpty() || !authorized()) return null
        return save(context, engine, reviewed, verified, chosen, null, authorized)
    }

    private class Tally(val requested: Int) {
        var saved = 0
        var previously = 0
        var unverified = 0
        val any get() = saved + previously + unverified > 0
        fun done() = Outcome.Saved(saved, previously, unverified, requested)
        /** Stops the batch; never claims nothing was saved once something was. */
        fun stop(reason: String) = if (any) done() else Outcome.Refused(reason)
        fun uncertain(key: String) = Outcome.NeedsAttention(saved, previously, unverified, requested, key)
    }

    private fun saveMembers(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
                            wanted: List<Member>, input: LocalArchiveInputStage, path: File,
                            password: CharArray?, cancelled: () -> Boolean): Outcome {
        val tally = Tally(wanted.size)
        var attempting: String? = null
        return try {
            LocalZipMemberSource.open(path, verified.encrypted, password).use { zip ->
                val byName = zip.entries.associateBy { it.name }
                for (member in wanted) {
                    val key = operationId(context, reviewed, verified, member)
                    if (Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS)) {
                        if (verifiedPublished(context, key)) tally.previously++ else tally.unverified++
                        continue
                    }
                    if (cancelled() || !input.intact() || !matches(engine, reviewed, verified.file))
                        return@use tally.stop("Saving was cancelled or the ZIP or its transfer changed.")
                    val entry = byName[member.path]
                    if (entry == null || entry.directory || entry.size != member.size)
                        return@use tally.stop("The ZIP's directory changed since it was reviewed.")
                    val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(member.requestedName)
                        ?: return@use tally.stop("Unsupported file type.")
                    attempting = key
                    try {
                        LocalSingleZipMediaStoreExport.checkedStream(entry.open(), member.size, entry.crc, cancelled).use { stream ->
                            OwnedMediaStoreDocumentPublication.publishVerified(context, member.requestedName, mime, stream,
                                member.size, member.sha256, exactOperationId = key, cancelled = cancelled,
                                maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
                        }
                        tally.saved++
                    } catch (_: PublicationAlreadyRecorded) {
                        if (verifiedPublished(context, key)) tally.previously++ else return@use tally.uncertain(key)
                    } catch (_: Exception) {
                        when {
                            verifiedPublished(context, key) -> tally.saved++
                            // A row may exist: never retry or guess; report the exact record.
                            Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS) -> return@use tally.uncertain(key)
                            // Refused before any record: nothing of this member was written.
                            else -> return@use tally.stop(if (verified.encrypted && !cancelled())
                                "The password is wrong or the ZIP changed." else "Saving was cancelled or the ZIP changed.")
                        }
                    }
                    attempting = null
                }
                tally.done()
            }
        } catch (_: Exception) {
            // Outside a member's own handling (open, lookup, readback): report what is known so far.
            val key = attempting
            if (key != null && Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS) && !verifiedPublished(context, key))
                tally.uncertain(key)
            else tally.stop("The ZIP could not be read.")
        }
    }

    private fun journal(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")

    private fun verifiedPublished(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.assess(context, key).verdict ==
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED

    fun operationId(context: Context, reviewed: Review, verified: Inspection.Verified, member: Member): String =
        digest("local-zip-downloads-v1", context.packageName, reviewed.full?.encode() ?: reviewed.hash, reviewed.place,
            verified.file.index.toString(), verified.file.path, verified.zipSha256,
            member.path, member.size.toString(), member.sha256)

    /** The whole ZIP's group record key, re-derived by cleanup from freshly hashed bytes. */
    fun groupId(context: Context, reviewed: Review, file: LocalTransferFile, zipSha256: String): String =
        digest("local-zip-group-v1", context.packageName, reviewed.full?.encode() ?: reviewed.hash, reviewed.place,
            file.index.toString(), file.path, zipSha256)

    private fun digest(vararg values: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (value in values) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}
