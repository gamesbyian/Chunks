package io.github.gamesbyian.chunks.storage

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import java.io.Closeable
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/**
 * An app-private, exclusive and fsynced forensic journal for a single owned
 * platform MediaStore Downloads publication. The narrowly bounded single-file
 * ZIP/library Save actions are connected; broad SAF/Replace and OEM acceptance
 * remain unqualified and disabled.
 *
 * A record cannot grant authority to open a provider URI for writing or to
 * delete any document. Recovery is intentionally read-only; unknown/torn
 * records and any collision return NEEDS_ATTENTION without cleanup/retry.
 */
internal class OwnedMediaStorePublicationJournal private constructor(
    val operationId: String,
    private val journal: ExclusiveFsyncJournal
) : Closeable {
    enum class Phase { INTENT, ROW_RECEIVED, BYTES_SYNCED, PUBLISH_REQUESTED, VERIFIED_PUBLISHED }
    enum class Verdict { NEEDS_ATTENTION, VERIFIED_PENDING, VERIFIED_PUBLISHED }

    data class Evidence(
        val operationId: String,
        val phase: Phase,
        val requestedName: String,
        val mime: String,
        val expectedSize: Long,
        val expectedSha256: String,
        val rowUri: String?
    )

    data class Assessment(
        val verdict: Verdict,
        val phase: Phase?,
        val operationId: String,
        /** The exact receipt whose published row and bytes were just verified. */
        val publishedEvidence: Evidence? = null
    )

    companion object {
        private const val VERSION = "CHUNKS_MS1"
        private const val DIRECTORY = "owned-mediastore-publications"
        private val ID = Regex("[0-9a-f]{32}")
        private val SHA = Regex("[0-9a-f]{64}")
        private const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

        private fun validPayload(size: Long, sha256: String): Boolean =
            size in 0..OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES &&
                SHA.matches(sha256) && (size != 0L || sha256 == EMPTY_SHA256)

        /** Caller-provided context must use internal app files, never external Downloads. */
        fun journalRoot(context: Context): Path = context.filesDir.toPath().resolve(DIRECTORY)

        fun begin(
            context: Context, name: String, mime: String, size: Long, sha256: String,
            exactOperationId: String? = null
        ):
            OwnedMediaStorePublicationJournal {
            require(OwnedMediaStoreDocumentPublication.validPublication(name, mime, publishedName = true) &&
                validPayload(size, sha256) &&
                (exactOperationId == null || ID.matches(exactOperationId))) {
                tr("storage.owned_media_store_publication_journal.unsafe_publication_receipt", "Unsafe publication receipt")
            }
            val dir = journalRoot(context)
            try {
                Files.createDirectory(dir)
            } catch (_: FileAlreadyExistsException) {
                // A concurrent operation may have created the directory.
            }
            check(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                tr("storage.owned_media_store_publication_journal.publication_journal_root_must_be_an_owned",
                    "Publication journal root must be an owned private directory")
            }
            // Always flush the parent, even if the directory preexisted:
            // another thread could have just created it but not yet fsynced
            // its parent before our own operation starts.
            FileChannel.open(context.filesDir.toPath(), StandardOpenOption.READ)
                .use { it.force(true) }
            for (attempt in 1..16) {
                val id = exactOperationId ?: UUID.randomUUID().toString().replace("-", "")
                val out = try { ExclusiveFsyncJournal.create(dir, id) }
                    catch (_: FileAlreadyExistsException) {
                        if (exactOperationId != null) throw PublicationAlreadyRecorded()
                        continue
                    }
                try {
                    out.append("$VERSION\tINTENT\t$id\t$name\t$mime\t$size\t$sha256")
                    return OwnedMediaStorePublicationJournal(id, out)
                } catch (error: Exception) {
                    out.close()
                    // Preserve possibly durable intent as forensic evidence.
                    throw error
                }
            }
            throw IOException(tr("storage.owned_media_store_publication_journal.could_not_reserve_unique_durable_publication_journal",
                "Could not reserve unique durable publication journal"))
        }

        /**
         * Reject unknown and contradictory lines. A final torn line is ignored
         * by ExclusiveFsyncJournal; older complete records are never upgraded
         * into success without an independent physical provider readback.
         */
        fun parse(operationId: String, lines: List<String>?): Evidence? {
            if (!ID.matches(operationId) || lines.isNullOrEmpty()) return null
            val first = lines.first().split('\t')
            if (first.size != 7 || first[0] != VERSION || first[1] != "INTENT" ||
                first[2] != operationId || !OwnedMediaStoreDocumentPublication.validPublication(
                    first[3], first[4], publishedName = true)) return null
            val size = first[5].toLongOrNull()?.takeIf { validPayload(it, first[6]) } ?: return null
            var phase = Phase.INTENT
            var rowUri: String? = null
            for (line in lines.drop(1)) {
                val parts = line.split('\t')
                if (parts.size < 2 || parts[0] != VERSION) return null
                when {
                    phase == Phase.INTENT && parts.size == 3 && parts[1] == "ROW" -> {
                        val uri = try { Uri.parse(parts[2]) } catch (_: Exception) { return null }
                        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        val id = try { ContentUris.parseId(uri) } catch (_: Exception) { return null }
                        if (id <= 0 || uri != ContentUris.withAppendedId(root, id))
                            return null
                        rowUri = uri.toString()
                        phase = Phase.ROW_RECEIVED
                    }
                    phase == Phase.ROW_RECEIVED && parts.size == 2 && parts[1] == "SYNCED" ->
                        phase = Phase.BYTES_SYNCED
                    phase == Phase.BYTES_SYNCED && parts.size == 2 && parts[1] == "PUBLISH" ->
                        phase = Phase.PUBLISH_REQUESTED
                    phase == Phase.PUBLISH_REQUESTED && parts.size == 2 && parts[1] == "VERIFIED" ->
                        phase = Phase.VERIFIED_PUBLISHED
                    else -> return null
                }
            }
            return Evidence(operationId, phase, first[3], first[4], size, first[6], rowUri)
        }

        fun readEvidence(context: Context, operationId: String): Evidence? {
            if (!ID.matches(operationId)) return null
            val path = journalRoot(context).resolve("$operationId.log")
            val lines = try { ExclusiveFsyncJournal.readCompleteLines(path) }
                catch (_: Exception) { return null }
            return parse(operationId, lines)
        }

        /**
         * Safe after process death. No insert/update/write/delete, no provider
         * enumeration by filename, no attempt to complete a pending operation.
         * It may report published only for exact row identity and fresh bytes,
         * and only when the durable journal had requested publication.
         */
        fun assess(context: Context, operationId: String, cancelled: () -> Boolean = { false }): Assessment =
            assess(context, operationId, cancelled) { true }

        /** Check a retrieval receipt against the verified source before opening the published row. */
        fun assessExpected(
            context: Context, operationId: String, size: Long, digest: String, cancelled: () -> Boolean
        ): Assessment = assess(context, operationId, cancelled) {
            it.expectedSize == size && it.expectedSha256 == digest
        }

        private fun assess(
            context: Context, operationId: String, cancelled: () -> Boolean, matches: (Evidence) -> Boolean
        ): Assessment {
            val fail = Assessment(Verdict.NEEDS_ATTENTION, null, operationId)
            if (cancelled() || !ID.matches(operationId)) return fail
            val e = readEvidence(context, operationId) ?: return fail
            val unsure = Assessment(Verdict.NEEDS_ATTENTION, e.phase, operationId)
            if (!matches(e) || cancelled()) return unsure
            val rawUri = e.rowUri ?: return unsure
            val uri = Uri.parse(rawUri)
            val resolver = context.contentResolver
            return try {
                val cols = arrayOf(
                    MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                    MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING)
                // Platform MediaStore filters pending rows from some
                // ordinary operations. Include them explicitly for a
                // read-only recovery view; never broaden mutation authority.
                val observed = if (Build.VERSION.SDK_INT == 29) {
                    resolver.query(MediaStore.setIncludePending(uri),
                        cols, null, null, null)
                } else {
                    val args = Bundle().apply {
                        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    }
                    resolver.query(uri, cols, args, null)
                }
                val pending = observed?.use { c ->
                    if (!c.moveToFirst()) return@use null
                    val state = c.getInt(5)
                    val matchesRow = c.getLong(0) == ContentUris.parseId(uri) &&
                        c.getString(1) == context.packageName &&
                        c.getString(2) == e.requestedName &&
                        c.getString(3)?.trimEnd('/') ==
                            Environment.DIRECTORY_DOWNLOADS + "/" + OwnedMediaStoreDocumentPublication.EXPORT_FOLDER &&
                        c.getString(4) == e.mime && state in 0..1
                    if (!matchesRow || c.moveToNext()) null else state
                }
                // Close the provider cursor before streaming. Only a phase that could
                // yield a verified verdict needs the independent byte proof.
                val verdict = when {
                    pending == 0 && e.phase >= Phase.PUBLISH_REQUESTED -> Verdict.VERIFIED_PUBLISHED
                    pending == 1 && e.phase == Phase.BYTES_SYNCED -> Verdict.VERIFIED_PENDING
                    else -> return unsure
                }
                OwnedMediaStoreDocumentPublication.readIndependent(resolver, uri, e.expectedSize, e.expectedSha256, cancelled)
                Assessment(verdict, e.phase, operationId, e.takeIf { verdict == Verdict.VERIFIED_PUBLISHED })
            } catch (_: Exception) { unsure }
        }
    }

    /** Exact returned row only. Its contents remain untrusted until readback. */
    fun rowReceived(uri: Uri) {
        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val id = try { ContentUris.parseId(uri) } catch (_: Exception) {
            throw IOException(tr("storage.owned_media_store_publication_journal.refusing_journal_of_nonnumeric_uri",
                "Refusing journal of nonnumeric URI"))
        }
        if (id <= 0 || uri != ContentUris.withAppendedId(root, id))
            throw IOException(tr("storage.owned_media_store_publication_journal.refusing_journal_of_non_platform_downloads_uri",
                "Refusing journal of non-platform Downloads URI"))
        journal.append("$VERSION\tROW\t$uri")
    }
    fun bytesSynced() = journal.append("$VERSION\tSYNCED")
    fun publicationRequested() = journal.append("$VERSION\tPUBLISH")
    fun publicationVerified() = journal.append("$VERSION\tVERIFIED")
    override fun close() = journal.close()
}

/** A previous exact intent exists. Resolve it by readback before any new request. */
internal class PublicationAlreadyRecorded : IOException(tr("storage.owned_media_store_publication_journal.an_exact_owned_publication_already_needs_readback",
    "An exact owned publication already needs readback"))
