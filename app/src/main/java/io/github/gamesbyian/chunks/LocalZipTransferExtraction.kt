package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Environment
import android.os.StatFs
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.ZipArchiveInventory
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
import java.util.zip.ZipFile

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
        data class Verified(val file: LocalTransferFile, val zipSha256: String, val members: List<Member>) : Inspection
        data class Refused(val reason: String) : Inspection
    }

    sealed interface Outcome {
        data class Saved(val saved: Int, val previously: Int, val unverified: Int, val requested: Int) : Outcome
        data class NeedsAttention(val saved: Int, val operationId: String) : Outcome
        data class Refused(val reason: String) : Outcome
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
                authorized: () -> Boolean): Inspection {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        val staged = stage(context, engine, reviewed, file, ::cancelled)
            ?: return Inspection.Refused("The ZIP's bytes could not be matched to the torrent's verified pieces.")
        return staged.use { input ->
            val zipSha = input.sha256.singleOrNull() ?: return@use Inspection.Refused("The ZIP could not be read.")
            val members = try {
                withZip(input) { path -> decodeAll(path, ::cancelled) } ?: return@use Inspection.Refused("The ZIP could not be read.")
            } catch (refusal: Refusal) {
                return@use Inspection.Refused(refusal.reason)
            }
            when {
                cancelled() -> Inspection.Refused("Review was cancelled.")
                !input.intact() || !matches(engine, reviewed, file) ->
                    Inspection.Refused("The ZIP or its transfer changed during review.")
                else -> Inspection.Verified(file, zipSha, members)
            }
        }
    }

    internal class Refusal(val reason: String) : Exception()

    /** Every member decoded once, each checked against its declared size and CRC. */
    internal fun decodeAll(path: File, cancelled: () -> Boolean): List<Member> {
        val preflight = ZipArchiveInventory.inspect(path, LIMITS, MAX_ZIP_BYTES)
        if (preflight.status == ZipPreflightStatus.BLOCKED)
            throw Refusal(preflight.reasons.firstOrNull() ?: "The ZIP's directory is unsafe.")
        if (preflight.fileCount == 0) throw Refusal("The ZIP contains no files.")
        val members = mutableListOf<Member>()
        try {
            ZipFile(path).use { zip ->
                for (entry in zip.entries()) {
                    if (cancelled()) throw Refusal("Review was cancelled.")
                    if (entry.isDirectory) continue
                    if (ZipEntryPreflight.canonicalPath(entry.name, false, LIMITS.maxDepth) != entry.name)
                        throw Refusal("A ZIP member has an unsafe name.")
                    if (entry.size !in 0L..MAX_ZIP_BYTES || entry.crc < 0 || entry.compressedSize < 0)
                        throw Refusal("A ZIP member has an unknown size or CRC.")
                    members += Member(entry.name, entry.size,
                        LocalSingleZipMediaStoreExport.sha256Checked(zip, entry, entry.size, cancelled))
                }
            }
        } catch (refusal: Refusal) {
            throw refusal
        } catch (_: Exception) {
            throw Refusal(if (cancelled()) "Review was cancelled."
                else "A member is encrypted, uses an unsupported method, or failed its size or CRC check.")
        }
        if (members.size != preflight.fileCount) throw Refusal("The ZIP's directory changed during review.")
        return members
    }

    /** Free space left for saved files after a platform-like reserve of the shared volume. */
    fun fits(bytes: Long, available: Long, total: Long): Boolean =
        bytes >= 0 && available - (total / 10).coerceIn(64L shl 20, 500L shl 20) >= bytes

    fun save(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
             chosen: Set<String>, authorized: () -> Boolean): Outcome {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        val wanted = verified.members.filter { it.path in chosen && it.supported }
        if (wanted.isEmpty() || wanted.size != chosen.size) return Outcome.Refused("Choose supported files to save.")
        val room = try {
            StatFs(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).path)
                .let { it.availableBytes to it.totalBytes }
        } catch (_: Exception) { null } ?: return Outcome.Refused("Free space in Downloads could not be read.")
        val needed = wanted.filter { !Files.exists(journal(context, operationId(context, reviewed, verified, it)), LinkOption.NOFOLLOW_LINKS) }
            .sumOf { it.size }
        if (!fits(needed, room.first, room.second)) return Outcome.Refused("Downloads does not have enough free space.")
        val staged = stage(context, engine, reviewed, verified.file, ::cancelled)
            ?: return Outcome.Refused("The ZIP's bytes could not be matched to the torrent's verified pieces.")
        return staged.use { input ->
            if (input.sha256.singleOrNull() != verified.zipSha256)
                return@use Outcome.Refused("The ZIP changed since it was reviewed. Review it again.")
            withZip(input) { path -> saveMembers(context, engine, reviewed, verified, wanted, input, path, ::cancelled) }
                ?: Outcome.Refused("The ZIP could not be read.")
        }
    }

    private fun saveMembers(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
                            wanted: List<Member>, input: LocalArchiveInputStage, path: File,
                            cancelled: () -> Boolean): Outcome = ZipFile(path).use { zip ->
        var saved = 0
        var previously = 0
        var unverified = 0
        for (member in wanted) {
            val key = operationId(context, reviewed, verified, member)
            if (Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS)) {
                if (verifiedPublished(context, key)) previously++ else unverified++
                continue
            }
            if (cancelled() || !input.intact() || !matches(engine, reviewed, verified.file))
                return@use if (saved + previously + unverified == 0) Outcome.Refused("The ZIP or its transfer changed.")
                    else Outcome.Saved(saved, previously, unverified, wanted.size)
            val entry = zip.getEntry(member.path)
            if (entry == null || entry.isDirectory || entry.size != member.size)
                return@use Outcome.Refused("The ZIP's directory changed since it was reviewed.")
            val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(member.requestedName)
                ?: return@use Outcome.Refused("Unsupported file type.")
            try {
                LocalSingleZipMediaStoreExport.checkedStream(zip, entry, member.size, cancelled).use { stream ->
                    OwnedMediaStoreDocumentPublication.publishVerified(context, member.requestedName, mime, stream,
                        member.size, member.sha256, exactOperationId = key, cancelled = cancelled,
                        maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
                }
                saved++
            } catch (_: PublicationAlreadyRecorded) {
                if (verifiedPublished(context, key)) previously++ else return@use Outcome.NeedsAttention(saved, key)
            } catch (_: Exception) {
                when {
                    verifiedPublished(context, key) -> saved++
                    // A row may exist: never retry or guess; report the exact record.
                    Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS) -> return@use Outcome.NeedsAttention(saved, key)
                    // Refused before any record: nothing of this member was written.
                    saved + previously + unverified == 0 -> return@use Outcome.Refused("Saving was cancelled or the ZIP changed.")
                    else -> return@use Outcome.Saved(saved, previously, unverified, wanted.size)
                }
            }
        }
        Outcome.Saved(saved, previously, unverified, wanted.size)
    }

    private fun journal(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")

    private fun verifiedPublished(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.assess(context, key).verdict ==
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED

    fun operationId(context: Context, reviewed: Review, verified: Inspection.Verified, member: Member): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun record(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        listOf("local-zip-downloads-v1", context.packageName, reviewed.full?.encode() ?: reviewed.hash, reviewed.place,
            verified.file.index.toString(), verified.file.path, verified.zipSha256,
            member.path, member.size.toString(), member.sha256).forEach(::record)
        return digest.digest().take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}
