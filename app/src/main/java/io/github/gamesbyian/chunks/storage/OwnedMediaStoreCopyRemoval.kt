package io.github.gamesbyian.chunks.storage

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O104: reviewed removal of one independent Downloads copy that Chunks itself
 * published (a receipt in [OwnedMediaStorePublicationJournal]). Never a transfer's
 * own files, never a row found by name, never automatic.
 *
 * Removal needs, immediately before the provider request: a fresh verified
 * receipt (exact row, owner, folder, name and SHA-256 bytes), the reviewed size,
 * modification time and row still equal, exactly one link to the file, and a
 * complete Local transfer inventory with no save folder that contains or lies
 * inside the file's folder. The request itself is bound to the reviewed row
 * values. A durable attempt record precedes it; after the request, removal is
 * reported only from a fresh read showing the row absent. An unanswered request
 * stays uncertain and is never repeated automatically.
 */
internal object OwnedMediaStoreCopyRemoval {
    private const val VERSION = "CHUNKS_RM1"
    private const val DIRECTORY = "owned-mediastore-removals"
    const val MAX_ATTEMPTS = 4
    private val ID = Regex("[0-9a-f]{32}")

    data class Reviewed(
        val operationId: String,
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
        val sha256: String,
        val dateModified: Long,
        /** Blocks Android reported for the file at review; an observation, not a promise. */
        val allocatedBytes: Long?,
        val attempt: Int
    )

    sealed interface Review {
        data class Ready(val target: Reviewed) : Review
        data class Blocked(val reason: String) : Review
    }

    enum class Outcome { REMOVED, NOT_REMOVED, UNCERTAIN, BLOCKED }
    data class Result(val outcome: Outcome, val message: String)

    enum class AttemptState { PREPARED, REQUESTED, ANSWERED }
    data class Attempt(
        val index: Int, val operationId: String, val uri: String, val sizeBytes: Long,
        val dateModified: Long, val state: AttemptState, val answeredCount: Int?
    )

    /** Deterministic, distinct per receipt and attempt, so attempts never share a record. */
    fun attemptId(operationId: String, index: Int): String {
        require(ID.matches(operationId) && index in 0 until MAX_ATTEMPTS)
        return sha256("chunks-removal:$operationId:$index".toByteArray(Charsets.UTF_8)).take(32)
    }

    /** Unknown, reordered or contradictory lines fail closed (null). */
    fun parseAttempt(operationId: String, index: Int, lines: List<String>?): Attempt? {
        if (!ID.matches(operationId) || lines.isNullOrEmpty()) return null
        val first = lines[0].split('\t')
        if (first.size != 6 || first[0] != VERSION || first[1] != "INTENT" || first[2] != operationId)
            return null
        val size = first[4].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val modified = first[5].toLongOrNull() ?: return null
        if (!first[3].startsWith("content://")) return null
        var state = AttemptState.PREPARED
        var count: Int? = null
        for (line in lines.drop(1)) {
            val parts = line.split('\t')
            when {
                state == AttemptState.PREPARED && parts == listOf(VERSION, "REQUESTED") ->
                    state = AttemptState.REQUESTED
                state == AttemptState.REQUESTED && parts.size == 3 && parts[0] == VERSION &&
                    parts[1] == "ANSWERED" -> {
                    count = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                    state = AttemptState.ANSWERED
                }
                else -> return null
            }
        }
        return Attempt(index, operationId, first[3], size, modified, state, count)
    }

    private fun root(context: Context): Path = context.filesDir.toPath().resolve(DIRECTORY)

    /** Every recorded attempt in order; null when any record is unreadable. */
    fun attempts(context: Context, operationId: String): List<Attempt>? = attempts(root(context), operationId)

    internal fun attempts(dir: Path, operationId: String): List<Attempt>? {
        if (!ID.matches(operationId)) return null
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null
        val found = ArrayList<Attempt>()
        for (index in 0 until MAX_ATTEMPTS) {
            val path = dir.resolve(attemptId(operationId, index) + ".log")
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue
            // A missing earlier record cannot erase evidence of a later request.
            if (index != found.size) return null
            found += parseAttempt(operationId, index,
                ExclusiveFsyncJournal.readCompleteLines(path)) ?: return null
        }
        return found
    }

    /**
     * True when a save folder could hold files in [folder]: it is that folder, an
     * ancestor of it or inside it. Paths are compared after canonicalization.
     */
    fun sharesTransferFolder(folder: File, savePaths: List<String>): Boolean {
        val exact = runCatching { folder.canonicalPath }.getOrNull() ?: return true
        return savePaths.any { raw ->
            val save = runCatching { File(raw).canonicalPath }.getOrNull() ?: return@any true
            save == exact || exact.startsWith(save.trimEnd('/') + "/") ||
                save.startsWith(exact.trimEnd('/') + "/")
        }
    }

    /** Fresh provider read; true absent, false present, null unreadable. */
    private fun rowAbsent(context: Context, uri: Uri): Boolean? = try {
        val resolver = context.contentResolver
        val cursor = if (Build.VERSION.SDK_INT < 30) {
            resolver.query(MediaStore.setIncludePending(uri),
                arrayOf(MediaStore.MediaColumns._ID), null, null, null)
        } else {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            }, null)
        }
        cursor?.use { it.count == 0 }
    } catch (_: Exception) { null }

    /** Current state of the latest dispatched attempt, from a fresh read; null if none was sent. */
    fun status(context: Context, operationId: String): Result? {
        val recorded = attempts(context, operationId)
            ?: return Result(Outcome.UNCERTAIN, tr("storage.owned_media_store_copy_removal.the_removal_record_for_this_copy_couldnt",
                "The removal record for this copy couldn't be read."))
        return status(context, operationId, recorded)
    }

    private fun status(context: Context, operationId: String, recorded: List<Attempt>): Result? {
        val sent = recorded.lastOrNull { it.state != AttemptState.PREPARED } ?: return null
        val evidence = OwnedMediaStorePublicationJournal.readEvidence(context, operationId)
        if (!matchesReceipt(recorded, evidence))
            return Result(Outcome.UNCERTAIN, tr("storage.owned_media_store_copy_removal.the_removal_history_could_not_be_matched",
                "The removal history could not be matched to this Downloads copy."))
        val uri = Uri.parse(sent.uri)
        return when (rowAbsent(context, uri)) {
            true -> Result(Outcome.REMOVED, tr("storage.owned_media_store_copy_removal.removed_checked_now_this_copy_is_no",
                "Removed. Checked now: this copy is no longer in Downloads."))
            false -> stillPresent(sent.answeredCount)
            null -> Result(Outcome.UNCERTAIN,
                tr("storage.owned_media_store_copy_removal.removal_was_requested_but_android_couldnt_confirm",
                    "Removal was requested, but Android couldn't confirm the result. Chunks won't try again by itself."))
        }
    }

    internal fun stillPresent(answeredCount: Int?): Result =
        if (answeredCount == 0) Result(Outcome.NOT_REMOVED, tr("storage.owned_media_store_copy_removal.not_removed_android_still_lists_this_copy",
            "Not removed. Android still lists this copy in Downloads."))
        else Result(Outcome.UNCERTAIN,
            tr("storage.owned_media_store_copy_removal.android_still_lists_the_row_but_the",
                "Android still lists the row, but the removal request could not be reconciled. Check Downloads."))

    internal fun matchesReceipt(history: List<Attempt>, evidence: OwnedMediaStorePublicationJournal.Evidence?) =
        evidence != null && history.isNotEmpty() && history.all {
            it.operationId == evidence.operationId && it.uri == evidence.rowUri && it.sizeBytes == evidence.expectedSize
        }

    private data class Observed(val dateModified: Long, val allocated: Long?, val file: File)

    /** Exact row facts the request will be bound to, from the file descriptor and the row. */
    private fun observe(context: Context, uri: Uri, size: Long): Observed? = try {
        val resolver = context.contentResolver
        val modified = resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED), null, null, null)?.use { c ->
            if (c.count != 1 || !c.moveToFirst() || c.getLong(0) != size) null else c.getLong(1)
        }
        if (modified == null) null else resolver.openFileDescriptor(uri, "r")?.use { d ->
            val stat = Os.fstat(d.fileDescriptor)
            val path = Os.readlink("/proc/self/fd/${d.fd}")
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_size != size ||
                !path.startsWith("/")) null
            else Observed(modified, stat.reportedAllocatedBytes(), File(path))
        }
    } catch (_: Exception) { null }

    /**
     * Read-only review. [transferSavePaths] is the complete Local transfer save
     * folder inventory, or null when it could not be read completely.
     */
    fun review(context: Context, operationId: String, transferSavePaths: List<String>?,
               cancelled: () -> Boolean = { false }): Review {
        if (Build.VERSION.SDK_INT < 29) return Review.Blocked(tr("storage.owned_media_store_copy_removal.removing_copies_needs_android_10_or_later",
            "Removing copies needs Android 10 or later."))
        val recorded = attempts(context, operationId)
            ?: return Review.Blocked(tr("storage.owned_media_store_copy_removal.the_removal_record_for_this_copy_couldnt",
                "The removal record for this copy couldn't be read."))
        if (recorded.any { it.state != AttemptState.PREPARED }) {
            when (status(context, operationId, recorded)?.outcome) {
                Outcome.REMOVED -> return Review.Blocked(tr("storage.owned_media_store_copy_removal.this_copy_was_already_removed",
                    "This copy was already removed."))
                Outcome.UNCERTAIN, null ->
                    return Review.Blocked(tr("storage.owned_media_store_copy_removal.an_earlier_removal_isnt_confirmed_yet_check",
                        "An earlier removal isn't confirmed yet. Check this copy again first."))
                else -> {}
            }
        }
        if (recorded.size >= MAX_ATTEMPTS)
            return Review.Blocked(tr("storage.owned_media_store_copy_removal.chunks_has_already_tried_to_remove_this",
                "Chunks has already tried to remove this copy {maxATTEMPTS} times.",
                MAX_ATTEMPTS))
        val evidence = OwnedMediaStorePublicationJournal.assess(context, operationId, cancelled).publishedEvidence
        if (evidence?.rowUri == null)
            return Review.Blocked(tr("storage.owned_media_store_copy_removal.chunks_couldnt_confirm_this_exact_copy_and",
                "Chunks couldn't confirm this exact copy and its bytes, so it can't be removed here."))
        val uri = Uri.parse(evidence.rowUri)
        val observed = observe(context, uri, evidence.expectedSize)
            ?: return Review.Blocked(tr("storage.owned_media_store_copy_removal.this_copy_has_other_links_or_couldnt",
                "This copy has other links or couldn't be read exactly, so removing it might not free space."))
        if (transferSavePaths == null)
            return Review.Blocked(tr("storage.owned_media_store_copy_removal.chunks_couldnt_read_every_transfer_on_this",
                "Chunks couldn't read every transfer on this device, so it can't rule out that one uses this file."))
        // The verified row is in Downloads/Chunks Exports on the primary volume. Check that public
        // folder and the descriptor's own folder, which can be a lower-level path on Android 10.
        @Suppress("DEPRECATION")
        val folders = listOfNotNull(File(android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS), OwnedMediaStoreDocumentPublication.EXPORT_FOLDER),
            observed.file.parentFile)
        if (observed.file.parentFile == null ||
            folders.any { sharesTransferFolder(it, transferSavePaths) })
            return Review.Blocked(tr("storage.owned_media_store_copy_removal.a_transfer_on_this_device_saves_into",
                "A transfer on this device saves into this folder, so Chunks won't remove files there."))
        return Review.Ready(Reviewed(operationId, uri, evidence.requestedName, evidence.expectedSize,
            evidence.expectedSha256, observed.dateModified, observed.allocated, recorded.size))
    }

    /** Explicit, already-confirmed removal of the reviewed copy only. */
    @Synchronized fun remove(context: Context, target: Reviewed, transferSavePaths: List<String>?,
               current: () -> Boolean = { true }, beforeRequest: () -> Unit = {}): Result {
        val stopped = Result(Outcome.BLOCKED, tr("storage.owned_media_store_copy_removal.the_removal_review_ended_nothing_was_removed",
            "The removal review ended. Nothing was removed."))
        if (!current()) return stopped
        val fresh = review(context, target.operationId, transferSavePaths) { !current() }
        if (!current()) return stopped
        if (fresh !is Review.Ready) return Result(Outcome.BLOCKED, (fresh as Review.Blocked).reason)
        val now = fresh.target
        if (now.uri != target.uri || now.name != target.name || now.sizeBytes != target.sizeBytes ||
            now.sha256 != target.sha256 || now.dateModified != target.dateModified || now.attempt != target.attempt)
            return Result(Outcome.BLOCKED, tr("storage.owned_media_store_copy_removal.this_copy_changed_after_you_reviewed_it",
                "This copy changed after you reviewed it. Nothing was removed."))
        val dir = root(context)
        val journal = try {
            try { Files.createDirectory(dir) } catch (_: FileAlreadyExistsException) {}
            check(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
            FileChannel.open(context.filesDir.toPath(), StandardOpenOption.READ).use { it.force(true) }
            ExclusiveFsyncJournal.create(dir, attemptId(target.operationId, target.attempt))
        } catch (_: Exception) {
            return Result(Outcome.BLOCKED, tr("storage.owned_media_store_copy_removal.chunks_couldnt_record_this_removal_first_so",
                "Chunks couldn't record this removal first, so nothing was removed."))
        }
        journal.use { record ->
            try {
                record.append("$VERSION\tINTENT\t${target.operationId}\t${target.uri}\t" +
                    "${target.sizeBytes}\t${target.dateModified}")
                beforeRequest()
                if (!current()) return stopped
                record.append("$VERSION\tREQUESTED")
            } catch (_: Exception) {
                return Result(Outcome.BLOCKED, tr("storage.owned_media_store_copy_removal.chunks_couldnt_record_this_removal_first_so",
                    "Chunks couldn't record this removal first, so nothing was removed."))
            }
            if (!current()) {
                runCatching { record.append("$VERSION\tANSWERED\t0") }
                return stopped
            }
            val count = try {
                val id = ContentUris.parseId(target.uri)
                context.contentResolver.delete(target.uri,
                    "${MediaStore.MediaColumns._ID}=? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND " +
                        "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.SIZE}=? AND " +
                        "${MediaStore.MediaColumns.DATE_MODIFIED}=?",
                    arrayOf(id.toString(), context.packageName, target.name, target.sizeBytes.toString(),
                        target.dateModified.toString()))
            } catch (_: Exception) {
                null
            }
            if (count != null) runCatching { record.append("$VERSION\tANSWERED\t$count") }
            return when (rowAbsent(context, target.uri)) {
                true -> Result(Outcome.REMOVED, tr("storage.owned_media_store_copy_removal.removed",
                    "Removed {targetName}. {allocatedBytes}",
                    target.name, (target.allocatedBytes?.let {
                    tr("storage.owned_media_store_copy_removal.before_removal_android_reported_bytes_of_storage",
                        "Before removal, Android reported {value} bytes of storage allocated to it; the space actually freed can " +
                        "differ.",
                        it)
                } ?: tr("storage.owned_media_store_copy_removal.android_didnt_report_how_much_storage_it",
                    "Android didn't report how much storage it used."))))
                false -> stillPresent(count)
                null -> Result(Outcome.UNCERTAIN,
                    tr("storage.owned_media_store_copy_removal.removal_was_requested_but_android_couldnt_confirm",
                        "Removal was requested, but Android couldn't confirm the result. Chunks won't try again by itself."))
            }
        }
    }
}
