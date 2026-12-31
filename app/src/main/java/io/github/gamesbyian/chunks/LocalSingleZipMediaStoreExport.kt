package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.model.ZipPayloadStatus
import io.github.gamesbyian.chunks.model.ZipPayloadVerifier
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import io.github.gamesbyian.chunks.l10n.tr

/**
 * First deliberately limited #809 production adapter: one regular ZIP member,
 * in any folder of the ZIP, to a *new* owned MediaStore Downloads/Chunks Exports row (Android 10+).
 *
 * No generic SAF tree mutation, replace, rename, deletion, or archive cleanup.
 * The existing MediaStore adapter establishes new-row identity, fsyncs, rereads
 * the exact bytes, publishes and journals uncertain postconditions.
 */
internal object LocalSingleZipMediaStoreExport {
    const val MAX_MEMBER_BYTES = 8 * 1024 * 1024
    fun supports(name: String): Boolean =
        OwnedMediaStoreDocumentPublication.zipMemberMime(name) != null

    fun supportedExtension(name: String): String? =
        name.substringAfterLast('.', "").takeIf { supports("file.$it") }

    fun readChecked(zip: ZipFile, entry: ZipEntry, cancelled: () -> Boolean): ByteArray {
        if (entry.size !in 0L..MAX_MEMBER_BYTES.toLong()) throw IOException(tr("local_single_zip_media_store_export.unexpected_zip_member",
            "Unexpected ZIP member"))
        val bytes = ByteArray(entry.size.toInt())
        DataInputStream(checkedStream(zip, entry, MAX_MEMBER_BYTES.toLong(), cancelled)).use { input ->
            input.readFully(bytes)
            // The checked stream verifies size and CRC when it reaches EOF.
            if (input.read() != -1) throw IOException(tr("local_single_zip_media_store_export.zip_expanded_beyond_its_verified_size",
                "ZIP expanded beyond its verified size"))
        }
        return bytes
    }

    /** Members are streamed, never held in memory, up to the most that a ZIP document is checked for. */
    const val MAX_STREAMED_BYTES: Long = ZipPayloadVerifier.MAX_ACCEPTED_EXPANDED_BYTES

    /**
     * The member's bytes exactly as its central directory declares them. Reading past the
     * declared size, ending early or a CRC mismatch at the end throws, so a consumer that reads
     * to the end only ever completes on verified bytes.
     */
    fun checkedStream(zip: ZipFile, entry: ZipEntry, limit: Long, cancelled: () -> Boolean): InputStream {
        if (entry.isDirectory || entry.size !in 0L..limit || entry.crc < 0) throw IOException(tr("local_single_zip_media_store_export.unexpected_zip_member",
            "Unexpected ZIP member"))
        return checkedStream(zip.getInputStream(entry), entry.size, entry.crc, cancelled)
    }

    /** The same check on an opened member; without a [expectedCrc], [input] itself authenticates the bytes it ends on. */
    fun checkedStream(input: InputStream, size: Long, expectedCrc: Long?, cancelled: () -> Boolean): InputStream {
        return object : InputStream() {
            private val crc = CRC32()
            private var total = 0L
            private var ended = false
            private val one = ByteArray(1)
            override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (cancelled()) throw IOException(tr("local_single_zip_media_store_export.cancelled", "Cancelled"))
                if (ended) return -1
                val count = input.read(buffer, offset, length)
                if (count < 0) {
                    if (total != size || expectedCrc != null && crc.value != expectedCrc)
                        throw IOException(tr("local_single_zip_media_store_export.zip_bytes_changed_after_verification",
                            "ZIP bytes changed after verification"))
                    ended = true
                    return -1
                }
                if (count == 0 || count.toLong() > size - total)
                    throw IOException(tr("local_single_zip_media_store_export.zip_expanded_beyond_its_verified_size",
                        "ZIP expanded beyond its verified size"))
                crc.update(buffer, offset, count)
                total += count
                return count
            }
            override fun close() = input.close()
        }
    }

    /** SHA-256 of a member's verified bytes, streamed. */
    fun sha256Checked(checked: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        checked.use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHexString()
    }

    enum class State { EXPORTED, BLOCKED, NEEDS_ATTENTION }
    data class Result(
        val state: State,
        val message: String,
        val publishedName: String? = null,
        val publishedUri: Uri? = null,
        /** Forensic, never shown: which publisher check refused, without names or paths. */
        val cause: String? = null
    )

    /**
     * Read-only interruption display; this is not a lifetime integrity monitor
     * for documents a user deliberately edits or deletes after successful Save.
     * Never classify a durably VERIFIED_PUBLISHED operation as interrupted.
     */
    fun unfinishedPublications(context: Context): List<String> {
        val root = io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.journalRoot(context)
        if (!java.nio.file.Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            return emptyList()
        if (!java.nio.file.Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            return listOf(tr("local_single_zip_media_store_export.earlier_downloads_export_records_could_not_be",
                "Earlier Downloads export records could not be checked safely."))
        val files = root.toFile().listFiles()
            ?: return listOf(tr("local_single_zip_media_store_export.earlier_downloads_export_records_could_not_be",
                "Earlier Downloads export records could not be checked safely."))
        val name = Regex("[a-f0-9]{32}\\.log")
        val unknown = files.any { !name.matches(it.name) }
        val issues = files.asSequence()
            .filter { name.matches(it.name) }
            .map { it.name.removeSuffix(".log") }
            .sorted()
            .map { id ->
                val assessment = io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.assess(context, id)
                // A completed Save may later be moved/modified/deleted by the
                // user. That must not become a spurious "interrupted" warning.
                if (assessment.phase ==
                    io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED)
                    return@map null
                when (assessment.verdict) {
                    io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED -> null
                    io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PENDING ->
                        tr("local_single_zip_media_store_export.a_verified_new_downloads_file_is_still",
                            "A verified new Downloads file is still pending publication; no automatic action was taken.")
                    io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Verdict.NEEDS_ATTENTION ->
                        tr("local_single_zip_media_store_export.an_interrupted_downloads_export_needs_review_chunks",
                            "An interrupted Downloads export needs review; Chunks did not retry or remove any file.")
                }
            }.filterNotNull().toMutableList()
        if (unknown) issues += tr("local_single_zip_media_store_export.an_unrecognized_downloads_export_record_needs_review",
            "An unrecognized Downloads export record needs review.")
        return issues
    }

    fun eligible(review: LocalZipReview): Boolean =
        review.inventory?.status != null &&
            review.inventory.status != ZipPreflightStatus.BLOCKED &&
            review.verification?.status == ZipPayloadStatus.VERIFIED_READ_ONLY &&
            review.verification.verifiedFiles == 1 &&
            (review.verification.actualOutputBytes ?: -1L) in 0L..MAX_STREAMED_BYTES &&
            review.inventory.fileCount == 1

    /** The one file of a checked ZIP, by its canonical path. Folders carry no bytes. */
    internal fun files(zip: ZipFile): List<Pair<String, ZipEntry>> = zip.entries().asSequence().filterNot { it.isDirectory }.map {
        (io.github.gamesbyian.chunks.model.ZipEntryPreflight.canonicalPath(it.name, false, 32) ?: throw IOException(tr("local_single_zip_media_store_export.unsafe_zip_path",
            "Unsafe ZIP path"))) to it
    }.toList()

    fun extractNew(
        context: Context,
        source: Uri,
        cancelled: () -> Boolean = { false }
    ): Result {
        if (source.scheme != "content" || cancelled())
            return Result(State.BLOCKED, tr("local_single_zip_media_store_export.no_export_was_started", "No export was started."))
        val staged = LocalZipDocumentInspector.stage(context, source, cancelled = cancelled)
        return staged.use { owned ->
            val file = owned.file
                ?: return@use Result(State.BLOCKED,
                    if (cancelled()) tr("common.cancelled_before_destination_creation", "Cancelled before destination creation.") else owned.failure ?: tr("local_single_zip_media_store_export.the_zip_could_not_be_opened_for",
                        "The ZIP could not be opened for extraction."))
            // Reinspect the actual newly staged bytes, not the earlier UI review.
            val observation = ZipPayloadVerifier.observe(file, maxExpandedBytes = MAX_STREAMED_BYTES,
                cancelled = cancelled, captureMemberDigests = true)
            val inventory = observation.inventory
            val verified = observation.payload
            if (cancelled()) return@use Result(State.BLOCKED, tr("common.cancelled_before_destination_creation",
                "Cancelled before destination creation."))
            if (inventory.status == ZipPreflightStatus.BLOCKED ||
                verified.status != ZipPayloadStatus.VERIFIED_READ_ONLY ||
                verified.verifiedFiles != 1 ||
                (verified.actualOutputBytes ?: -1L) !in 0L..MAX_STREAMED_BYTES ||
                inventory.fileCount != 1)
                return@use Result(State.BLOCKED,
                    tr("local_single_zip_media_store_export.save_one_verified_file_up_to_1",
                        "Save one verified file up to 1 GiB. Nothing was created."))

            LocalDownloadsCopyNames.shortage(context, verified.actualOutputBytes ?: 0L)?.let { return@use Result(State.BLOCKED, it) }
            // Set only by the publisher immediately before its provider create request.
            var reached: OwnedMediaStoreDocumentPublication.Stage? = null
            try {
                ZipFile(file).use { zip ->
                    val (path, entry) = files(zip).singleOrNull() ?: throw IOException(tr("local_single_zip_media_store_export.unexpected_zip_structure",
                        "Unexpected ZIP structure"))
                    if (path !in inventory.names) throw IOException(tr("local_single_zip_media_store_export.unexpected_zip_structure",
                        "Unexpected ZIP structure"))
                    val name = RemoteFileSave.downloadsName(path.substringAfterLast('/'))
                    val mime = checkNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(name))
                    val sha256 = observation.memberDigests[entry.name] ?: throw IOException(tr("common.unverified_zip_member",
                        "Unverified ZIP member"))
                    if (cancelled()) return@use Result(State.BLOCKED, tr("common.cancelled_before_destination_creation",
                        "Cancelled before destination creation."))
                    // Stream the member again through its checks. The publisher
                    // independently rereads the new row against the verified digest.
                    val receipt = checkedStream(zip, entry, MAX_STREAMED_BYTES, cancelled).use { input ->
                        OwnedMediaStoreDocumentPublication.publishVerified(
                            context, name, mime, input, entry.size, sha256, cancelled = cancelled,
                            stage = { reached = it }, maxBytes = MAX_STREAMED_BYTES)
                    }
                    Result(State.EXPORTED, tr("local_single_zip_media_store_export.verified_new_downloads_file_original_zip_preserved",
                        "Verified new Downloads file; original ZIP preserved."),
                        receipt.publishedName, receipt.uri)
                }
            } catch (error: Exception) {
                val stage = reached ?: return@use Result(State.BLOCKED,
                    tr("local_single_zip_media_store_export.extraction_was_cancelled_or_the_verified_zip",
                        "Extraction was cancelled or the verified ZIP changed. No destination was created."))
                // An interrupted insert/write/update may leave a pending row.
                // Keep the exact-row forensic journal; never guess a path for
                // deletion or claim that no destination was modified.
                Result(State.NEEDS_ATTENTION,
                    tr("local_single_zip_media_store_export.publication_is_uncertain_review_downloads_chunks_exports",
                        "Publication is uncertain. Review Downloads/Chunks Exports and the saved operation record; Chunks did not " +
                        "automatically delete or retry anything."),
                    cause = forensicCause(stage, error))
            }
        }
    }

    // Only an enumerated phase and allowlisted exact-row tokens: provider and
    // descriptor exception text can carry a URI or pathname, so it is never kept.
    internal fun forensicCause(stage: OwnedMediaStoreDocumentPublication.Stage, error: Exception): String =
        "stage=${stage.token}; category=" +
            ((error as? OwnedMediaStoreDocumentPublication.RowMismatch)?.category ?: "unclassified")
}
