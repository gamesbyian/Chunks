package io.github.gamesbyian.chunks.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Capability-scoped platform-owned document publication, newly connected
 * only to bounded, single-file ZIP and finished-local-library Save actions
 * after explicit user confirmation. Android's MediaStore Downloads collection
 * is the one supported provider for this path.
 *
 * This only supports one fresh row on the primary Downloads volume. It is
 * NOT a generic SAF writer, ZIP tree extractor, native payload store, or a
 * permission to modify an arbitrary URI returned by a DocumentsProvider.
 *
 * The platform MediaStore is the trusted creation authority: insert creates
 * a new row, then the writer checks that exact row's identity, owner and
 * pending state before opening a descriptor. No path is reopened for writing,
 * no rename/replace is attempted, and failures preserve ambiguous pending
 * rows (letting the platform apply its own pending-expiration policy).
 */
internal object OwnedMediaStoreDocumentPublication {
    const val MAX_BYTES = 64 * 1024 * 1024
    /** Ceiling for an upstream-verified streamed source whose owner admits a larger size (archive output). */
    const val MAX_VERIFIED_BYTES = 64L * 1024 * 1024 * 1024
    const val EXPORT_FOLDER = "Chunks Exports"
    private const val REQUESTED_STEM = 156
    private const val PUBLISHED_STEM = 191
    /** File systems hold 255 bytes a name. This leaves room for the unique suffix, a language tag and the type. */
    private const val STEM_BYTES = 190
    private val documentTypes = mapOf(
        "txt" to "text/plain",
        "json" to "application/json",
        "torrent" to "application/x-bittorrent",
        "chunksnap" to "application/octet-stream",
        "bin" to "application/octet-stream"
    )
    private val mediaTypes = mapOf(
        "mp4" to "video/mp4",
        "mkv" to "video/x-matroska",
        "srt" to "application/x-subrip",
        "vtt" to "text/vtt"
    )
    // Android 10 normalizes both subtitle types. Android 37 also indexes VTT
    // as generic binary. Request the MIME that the exact Downloads row retains.
    private val normalizedSubtitleTypes = mapOf("srt" to "text/plain", "vtt" to "application/octet-stream")
    private const val CHUNK = 32 * 1024

    /**
     * Only names that MediaStore keeps exactly as given: it replaces the characters that shared storage
     * cannot hold, and a name that came back different would no longer prove the row. A comma keeps the
     * underscore that its callers have always shown before saving, so earlier receipts still match.
     */
    private fun validStem(stem: String, limit: Int): Boolean {
        if (stem.length !in 1..limit || stem[0] == '.' || stem[0].isWhitespace()) return false
        var at = 0
        while (at < stem.length) {
            val point = stem.codePointAt(at)
            if (Character.isISOControl(point) || point < 128 && point.toChar() in "\"*/:<>?\\|," ||
                Character.getType(point) == Character.FORMAT.toInt() || point in 0xD800..0xF8FF || point >= 0xF0000) return false
            at += Character.charCount(point)
        }
        return true
    }

    /** The longest start of [stem] that fits, never half a character. Plain names of up to 140 characters stay whole. */
    internal fun boundedStem(stem: String): String {
        var at = 0
        var bytes = 0
        while (at < stem.length) {
            val point = stem.codePointAt(at)
            bytes += when { point < 0x80 -> 1; point < 0x800 -> 2; point < 0x10000 -> 3; else -> 4 }
            if (bytes > STEM_BYTES || at + Character.charCount(point) > 140) break
            at += Character.charCount(point)
        }
        return stem.substring(0, at)
    }

    fun flatMemberMime(name: String): String? {
        val extension = extension(name, REQUESTED_STEM)
        return documentTypes[extension] ?: if (extension in mediaTypes) zipMemberMimeForExtension(extension) else null
    }

    fun zipMemberMime(name: String): String? = zipMemberMimeForExtension(extension(name, REQUESTED_STEM))

    private fun zipMemberMimeForExtension(extension: String): String? {
        val platformType = when {
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> normalizedSubtitleTypes[extension]
            Build.VERSION.SDK_INT == 37 && extension == "vtt" -> normalizedSubtitleTypes[extension]
            else -> null
        }
        return documentTypes[extension] ?: platformType ?: mediaTypes[extension] ?: platformMediaType(extension)
    }

    /**
     * Common extracted media, images, documents and archives. Never executables or scripts. Their MIME
     * is the platform's own for the extension, the one MediaStore keeps for the row; an extension the
     * platform does not type stays unsupported.
     */
    val extractedMediaExtensions = setOf(
        "avi", "mov", "webm", "m4v", "mpg", "mpeg", "wmv", "ts",
        "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma",
        "jpg", "jpeg", "png", "gif", "webp", "bmp",
        "pdf", "epub", "cbz", "cbr",
        "zip", "rar", "7z"
    )

    private fun platformMediaType(extension: String): String? {
        if (extension !in extractedMediaExtensions) return null
        val mime = try {
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        } catch (_: RuntimeException) { null } ?: return null
        // A generic or executable type would not keep its meaning in Downloads.
        return mime.takeIf { it != "application/octet-stream" && "android.package" !in it && it.length <= 100 }
    }

    fun validPublication(name: String, mime: String, publishedName: Boolean): Boolean {
        val extension = extension(name, if (publishedName) PUBLISHED_STEM else REQUESTED_STEM)
        if (extension in documentTypes) return mime in documentTypes.values
        return if (publishedName) mediaTypes[extension] == mime || normalizedSubtitleTypes[extension] == mime ||
            platformMediaType(extension) == mime
        else zipMemberMimeForExtension(extension) == mime
    }

    private fun extension(name: String, limit: Int): String {
        val dot = name.lastIndexOf('.')
        if (dot < 1 || !validStem(name.substring(0, dot), limit)) return ""
        // Types are matched case-insensitively (".MKV", ".JPG"); the row keeps the name as given.
        return name.substring(dot + 1).lowercase(java.util.Locale.ROOT)
    }

    data class Receipt(
        /** Exact durable operation journal, for recovery without guessing filenames. */
        val operationId: String,
        val uri: Uri,
        val publishedName: String,
        val sizeBytes: Long,
        val sha256: String
    )

    private data class Row(
        val id: Long,
        val name: String,
        val owner: String?,
        val relativePath: String,
        val mime: String,
        val pending: Int,
        val size: Long
    )

    private fun row(resolver: ContentResolver, uri: Uri): Row {
        val columns = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.SIZE
        )
        return (resolver.query(uri, columns, null, null, null)
            ?: throw IOException(tr("storage.owned_media_store_document_publication.mediastore_refused_the_exact_row_identity_read",
                "MediaStore refused the exact-row identity read"))).use { cursor ->
            if (!cursor.moveToFirst())
                throw IOException(tr("storage.owned_media_store_document_publication.new_mediastore_row_was_not_visible_to",
                    "New MediaStore row was not visible to its owner"))
            fun str(index: Int) = cursor.getString(index)
            val result = Row(cursor.getLong(0), str(1) ?: "",
                str(2), str(3) ?: "", str(4) ?: "",
                cursor.getInt(5), cursor.getLong(6))
            if (cursor.moveToNext()) throw IOException(tr("storage.owned_media_store_document_publication.mediastore_returned_multiple_rows_for_one_uri",
                "MediaStore returned multiple rows for one URI"))
            result
        }
    }

    private fun requireRow(
        resolver: ContentResolver,
        uri: Uri,
        expectedId: Long,
        expectedName: String,
        expectedOwner: String,
        expectedPath: String,
        expectedMime: String,
        pending: Int,
        expectedSize: Long? = null
    ) {
        val actual = row(resolver, uri)
        // Report only *which* independent assertion failed, never private
        // filenames, exact URI, filesystem path or personally identifying
        // values. A stale platform SIZE index must be distinguished from
        // wrong owner/row ID before deciding how to handle an API variation.
        val mismatches = buildList {
            if (actual.id != expectedId) add("row-id")
            if (actual.name != expectedName) add("name")
            if (actual.owner != expectedOwner) add("owner")
            if (actual.relativePath.trimEnd('/') != expectedPath.trimEnd('/')) add("relative-path")
            if (actual.mime != expectedMime) add("mime-type")
            if (actual.pending != pending) add("pending-state")
            if (expectedSize != null && actual.size != expectedSize) add("provider-size")
        }
        if (mismatches.isNotEmpty())
            throw RowMismatch(mismatches, expectedSize?.let { lengthCategory(it, actual.size) })
    }

    /**
     * Fixed publication phases, reported to an owner before each one starts.
     * [CREATE_REQUESTED] is the last notice before any provider write request.
     */
    enum class Stage(val token: String) {
        CREATE_REQUESTED("create"),
        PENDING_IDENTITY("pending-identity"),
        PENDING_WRITE("pending-write"),
        PENDING_READBACK("pending-readback"),
        PUBLICATION_REQUESTED("publication"),
        FINAL_IDENTITY("final-identity"),
        FINAL_READBACK("final-readback")
    }

    /** An exact-row refusal naming only allowlisted field tokens, never row values. */
    class RowMismatch(val fields: List<String>, val sizeCategory: String?) : IOException(
        tr("storage.owned_media_store_document_publication.mediastore_rejected_no_unknown_document_was_modified",
            "MediaStore rejected {fields}; no unknown document was modified or deleted",
            fields.joinToString(","))) {
        val category: String = fields.joinToString(",") + (sizeCategory?.let { ":$it" } ?: "")
    }

    private fun lengthCategory(expected: Long, observed: Long): String = when {
        observed == expected -> "observed-equal"
        observed == 0L -> "observed-zero"
        observed < expected -> "observed-short"
        else -> "observed-long"
    }

    /** Verify bytes through a new read-only descriptor after the caller proves the exact row. */
    internal fun readIndependent(
        resolver: ContentResolver,
        uri: Uri,
        expectedSize: Long,
        expectedSha256: String,
        cancelled: () -> Boolean = { false }
    ) {
        if (cancelled()) throw IOException(tr("storage.owned_media_store_document_publication.mediastore_readback_was_cancelled",
            "MediaStore readback was cancelled"))
        val parcel = resolver.openFileDescriptor(uri, "r")
            ?: throw IOException(tr("storage.owned_media_store_document_publication.published_row_cannot_be_independently_reopened",
                "Published row cannot be independently reopened"))
        parcel.use { descriptor ->
            val stat = Os.fstat(descriptor.fileDescriptor)
            // MediaColumns.SIZE is provider-indexed metadata that can lag
            // actual fsynced bytes while IS_PENDING=1. The fresh, reopened
            // descriptor's physical length and content are the prepublication
            // receipt. Do NOT weaken owner/row-id/scope/name/pending checks.
            if (!OsConstants.S_ISREG(stat.st_mode) ||
                stat.st_size != expectedSize)
                throw IOException(tr("storage.owned_media_store_document_publication.mediastore_reopened_object_type_or_physical_length",
                    "MediaStore reopened object type or physical length disagrees"))
            if (PinnedRegularFile.digest(descriptor.fileDescriptor, expectedSize, cancelled) != expectedSha256)
                throw IOException(tr("storage.owned_media_store_document_publication.independent_mediastore_readback_did_not_match_original",
                    "Independent MediaStore readback did not match original bytes"))
        }
    }

    fun publish(
        context: Context,
        requestedName: String,
        mime: String,
        bytes: ByteArray,
        cancelled: () -> Boolean = { false }
    ): Receipt {
        require(bytes.size <= MAX_BYTES) { tr("storage.owned_media_store_document_publication.oversized_standalone_export",
            "Oversized standalone export") }
        return publishVerified(context, requestedName, mime, bytes.inputStream(), bytes.size.toLong(),
            sha256(bytes), cancelled = cancelled)
    }

    /**
     * Publish exactly the upstream-verified size and digest to one new owned row.
     * The caller keeps the input open and grants publication before invoking this operation.
     * Refusals after insertion leave the exact journal and pending row for read-only recovery.
     * An exact operation ID, when provided by a scoped owner, admits one journal and one
     * possible create across retries and process restarts.
     */
    fun publishVerified(
        context: Context, requestedName: String, mime: String, input: InputStream,
        expectedSize: Long, expectedSha256: String, exactOperationId: String? = null,
        cancelled: () -> Boolean = { false },
        stage: (Stage) -> Unit = {},
        maxBytes: Long = MAX_BYTES.toLong(),
        libraryGroup: UUID? = null, subtitleTag: String = ""
    ): Receipt {
        require(Build.VERSION.SDK_INT >= 29) { tr("storage.owned_media_store_document_publication.scoped_mediastore_requires_android_10_or_later",
            "Scoped MediaStore requires Android 10 or later") }
        require(validPublication(requestedName, mime, publishedName = false) &&
            maxBytes in 0L..MAX_VERIFIED_BYTES && expectedSize in 0L..maxBytes) {
            tr("storage.owned_media_store_document_publication.unsafe_or_oversized_standalone_export",
                "Unsafe or oversized standalone export")
        }
        if (cancelled()) throw IOException(tr("storage.owned_media_store_document_publication.export_was_cancelled_before_creation",
            "Export was cancelled before creation"))
        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val extension = requestedName.substringAfterLast('.')
        val requestedStem = requestedName.substringBeforeLast('.')
        if (subtitleTag.isNotEmpty()) {
            require(libraryGroup != null && extension in setOf("srt", "vtt") &&
                subtitleTag.matches(Regex("[.][a-z]{2,3}([.](forced|sdh))?")) &&
                requestedStem.endsWith(subtitleTag) && requestedStem.removeSuffix(subtitleTag).length in 1..140)
        }
        val stem = boundedStem(requestedStem.removeSuffix(subtitleTag))
        // Even simultaneous same-title publishes request distinct names.
        val unique = "${stem}-" + (libraryGroup ?: UUID.randomUUID()).toString().replace("-", "") +
            subtitleTag + "." + extension
        val relative = Environment.DIRECTORY_DOWNLOADS + "/" + EXPORT_FOLDER + "/"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, unique)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val operation = OwnedMediaStorePublicationJournal.begin(context, unique, mime,
            expectedSize, expectedSha256, exactOperationId)
        return operation.use { journal ->
            val resolver = context.contentResolver
            // Never call insert without a durably fsynced, exclusive intent.
            // The journal is forensic evidence only, not provider write authority.
            // Do not ever delete an uncertain row on an exception.
            // Do not treat an arbitrary returned content URI as an exclusive row.
            if (cancelled()) throw IOException(tr("storage.owned_media_store_document_publication.export_cancelled_before_sending_the_create_request",
                "Export cancelled before sending the create request"))
            stage(Stage.CREATE_REQUESTED)
            val returned = resolver.insert(root, values)
                ?: throw IOException(tr("storage.owned_media_store_document_publication.mediastore_refused_fresh_downloads_creation",
                    "MediaStore refused fresh Downloads creation"))
            val id = try { ContentUris.parseId(returned) }
                catch (error: Exception) { throw IOException(tr("storage.owned_media_store_document_publication.mediastore_did_not_return_a_stable_numeric",
                    "MediaStore did not return a stable numeric row"), error) }
            if (id <= 0 || returned != ContentUris.withAppendedId(root, id))
                throw IOException(tr("storage.owned_media_store_document_publication.mediastore_returned_an_unexpected_document_target",
                    "MediaStore returned an unexpected document target"))
            journal.rowReceived(returned)
            stage(Stage.PENDING_IDENTITY)
            requireRow(resolver, returned, id, unique, context.packageName, relative, mime, 1, 0)
            stage(Stage.PENDING_WRITE)
            val descriptor = resolver.openFileDescriptor(returned, "rw")
                ?: throw IOException(tr("storage.owned_media_store_document_publication.new_pending_row_has_no_writable_descriptor",
                    "New pending row has no writable descriptor"))
            descriptor.use { out ->
                val stat = Os.fstat(out.fileDescriptor)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != 0L)
                    throw IOException(tr("storage.owned_media_store_document_publication.new_mediastore_row_is_not_an_empty",
                        "New MediaStore row is not an empty regular file"))
                val chunk = ByteArray(expectedSize.coerceIn(1L, CHUNK.toLong()).toInt())
                var offset = 0L
                while (offset < expectedSize) {
                    if (cancelled()) throw IOException(tr("storage.owned_media_store_document_publication.export_was_cancelled_pending_row_preserved",
                        "Export was cancelled; pending row preserved"))
                    val remaining = minOf(chunk.size.toLong(), expectedSize - offset).toInt()
                    val read = input.read(chunk, 0, remaining)
                    if (read !in 1..remaining) throw IOException(tr("storage.owned_media_store_document_publication.verified_source_ended_or_stopped_making_progress",
                        "Verified source ended or stopped making progress"))
                    var written = 0
                    while (written < read) {
                        val count = Os.pwrite(out.fileDescriptor, chunk, written, read - written, offset)
                        if (count <= 0) throw IOException(tr("storage.owned_media_store_document_publication.mediastore_write_stopped_making_progress",
                            "MediaStore write stopped making progress"))
                        written += count
                        offset += count
                    }
                }
                if (input.read() != -1) throw IOException(tr("storage.owned_media_store_document_publication.verified_source_exceeds_its_declared_size",
                    "Verified source exceeds its declared size"))
                Os.fsync(out.fileDescriptor)
            }
            // Pre-publish MediaStore's indexed SIZE can remain zero until the
            // platform's synchronous publication scan. Accept this *one*
            // metadata lag ONLY after checking all other exact-row fields.
            // Immediately require physical length and source-independent digest
            // through a freshly opened FD, before any unpend mutation.
            stage(Stage.PENDING_READBACK)
            requireRow(resolver, returned, id, unique, context.packageName, relative, mime, 1)
            readIndependent(resolver, returned, expectedSize, expectedSha256, cancelled)
            journal.bytesSynced()
            if (cancelled()) throw IOException(tr("storage.owned_media_store_document_publication.export_cancelled_verified_row_left_pending",
                "Export cancelled; verified row left pending"))
            journal.publicationRequested()
            stage(Stage.PUBLICATION_REQUESTED)
            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (cancelled()) throw IOException(tr("storage.owned_media_store_document_publication.export_cancelled_before_sending_the_publication_request",
                "Export cancelled before sending the publication request"))
            if (resolver.update(returned, published, null, null) != 1)
                throw IOException(tr("storage.owned_media_store_document_publication.mediastore_publication_was_not_acknowledged_exactly_once",
                    "MediaStore publication was not acknowledged exactly once"))
            stage(Stage.FINAL_IDENTITY)
            requireRow(resolver, returned, id, unique, context.packageName, relative, mime, 0,
                expectedSize)
            stage(Stage.FINAL_READBACK)
            readIndependent(resolver, returned, expectedSize, expectedSha256)
            journal.publicationVerified()
            return@use Receipt(journal.operationId, returned, unique, expectedSize, expectedSha256)
        }
    }
}
