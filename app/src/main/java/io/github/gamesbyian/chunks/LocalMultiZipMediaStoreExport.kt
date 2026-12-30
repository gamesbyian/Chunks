package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.model.ZipArchiveInventory
import io.github.gamesbyian.chunks.model.ZipPayloadStatus
import io.github.gamesbyian.chunks.model.ZipPayloadVerifier
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Bounded #809 second adapter: several ZIP members to fresh independent
 * platform-owned Downloads rows. A batch is NOT atomic. Failures never
 * delete previously published rows, an uncertain row or the original ZIP.
 * All files share one Downloads folder, so each gets a name of its own there.
 * Generic SAF and Replace remain unavailable.
 */
internal object LocalMultiZipMediaStoreExport {
    const val MAX_FILES = OwnedMediaStoreZipBatchJournal.MAX_FILES
    const val MAX_TOTAL_BYTES = LocalSingleZipMediaStoreExport.MAX_STREAMED_BYTES
    enum class State { EXPORTED, PARTIAL, BLOCKED, NEEDS_ATTENTION }
    data class Published(val originalName: String, val publishedName: String, val uri: Uri)
    data class Result(
        val state: State,
        val message: String,
        val published: List<Published> = emptyList(),
        val remaining: Int = 0
    )
    private data class Member(val path: String, val entry: java.util.zip.ZipEntry, val name: String, val sha256: String)

    /** The preview is informative only. Actual bytes are restaged and checked. */
    fun eligible(review: LocalZipReview): Boolean {
        val inventory = review.inventory ?: return false
        val checked = review.verification ?: return false
        return inventory.status != ZipPreflightStatus.BLOCKED &&
            checked.status == ZipPayloadStatus.VERIFIED_READ_ONLY &&
            inventory.fileCount in 2..MAX_FILES &&
            checked.verifiedFiles == inventory.fileCount &&
            (checked.actualOutputBytes ?: -1L) in 0L..MAX_TOTAL_BYTES
    }

    /** Null when two files would still get the same name. */
    fun names(paths: List<String>): Map<String, String>? =
        LocalDownloadsCopyNames.planPaths(paths).takeIf { it.size == paths.size }

    fun extractNew(
        context: Context,
        source: Uri,
        cancelled: () -> Boolean = { false }
    ): Result {
        if (source.scheme != "content" || cancelled())
            return Result(State.BLOCKED, "No ZIP publication was started.")
        val staged = LocalZipDocumentInspector.stage(context, source, cancelled = cancelled)
        return staged.use { owned ->
            val file = owned.file ?: return@use Result(State.BLOCKED,
                owned.failure ?: "The ZIP cannot be reopened safely.")
            val inventory = ZipArchiveInventory.inspect(file)
            val verified = ZipPayloadVerifier.verify(file, maxExpandedBytes = MAX_TOTAL_BYTES)
            if (inventory.status == ZipPreflightStatus.BLOCKED ||
                inventory.fileCount !in 2..MAX_FILES ||
                verified.status != ZipPayloadStatus.VERIFIED_READ_ONLY ||
                verified.verifiedFiles != inventory.fileCount ||
                (verified.actualOutputBytes ?: -1L) !in 0L..MAX_TOTAL_BYTES)
                return@use Result(State.BLOCKED,
                    "Only 2 to $MAX_FILES verified files up to 1 GiB in total are supported. No destination was created.")
            LocalDownloadsCopyNames.shortage(context, verified.actualOutputBytes ?: 0L)?.let { return@use Result(State.BLOCKED, it) }
            val zip = try { ZipFile(file) } catch (_: Exception) {
                return@use Result(State.BLOCKED, "The ZIP changed. No destination was created.")
            }
            zip.use { extractChecked(context, it, inventory, verified, cancelled) }
        }
    }

    private fun extractChecked(context: Context, zip: ZipFile, inventory: io.github.gamesbyian.chunks.model.ZipPreflightResult,
                               verified: io.github.gamesbyian.chunks.model.ZipPayloadVerification, cancelled: () -> Boolean): Result {
        // Check EVERY decompressed member before inserting ANY provider row.
        // A bad ZIP never generates a misleading partial publication.
        val members: List<Member> = try {
            val files = LocalSingleZipMediaStoreExport.files(zip)
            val names = names(files.map { it.first })
            if (names == null || files.size != inventory.fileCount || files.any { it.first !in inventory.names } ||
                files.sumOf { it.second.size } != verified.actualOutputBytes) throw IOException("ZIP inventory changed")
            files.map { (path, entry) ->
                Member(path, entry, names.getValue(path),
                    LocalSingleZipMediaStoreExport.sha256Checked(zip, entry, MAX_TOTAL_BYTES, cancelled))
            }
        } catch (_: Exception) {
            return Result(State.BLOCKED,
                "The ZIP changed, was cancelled or failed verification. No destination was created.")
        }
        if (cancelled()) return Result(State.BLOCKED,
            "Cancelled before any Downloads creation.")
        // No destination row may be created without a durably recorded
        // complete batch intent. This private journal is informational
        // only, and can NEVER authorize provider cleanup or retries.
        val batch = try {
            OwnedMediaStoreZipBatchJournal.begin(context, members.map { it.name })
        } catch (_: Exception) {
            return Result(State.BLOCKED,
                "The batch intent could not be saved durably. Nothing was published.")
        }
        return batch.use batchUse@ { journal ->
            val receipts = ArrayList<Published>(members.size)
            for ((index, member) in members.withIndex()) {
                if (cancelled()) {
                    val durableStop = runCatching { journal.stopped(index) }.isSuccess
                    return@batchUse Result(
                        if (durableStop) State.PARTIAL else State.NEEDS_ATTENTION,
                        "Stopped after " + receipts.size +
                            " verified new file(s). Earlier files were preserved.",
                        receipts.toList(), members.size - index)
                }
                try {
                    val mime = checkNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(member.name))
                    val row = LocalSingleZipMediaStoreExport.checkedStream(zip, member.entry, MAX_TOTAL_BYTES, cancelled).use { input ->
                        OwnedMediaStoreDocumentPublication.publishVerified(context, member.name, mime, input, member.entry.size,
                            member.sha256, cancelled = cancelled, maxBytes = MAX_TOTAL_BYTES)
                    }
                    // This exact provider row is independently published.
                    // If the following fsync fails, it remains a verified
                    // per-file receipt, but the batch record is uncertain.
                    receipts += Published(member.path, row.publishedName, row.uri)
                    journal.rowPublished(index, row)
                } catch (_: Exception) {
                    runCatching { journal.uncertain(index) }
                    // The current row may already be pending or published.
                    // Preserving it and its exact per-file journal is vital.
                    return@batchUse Result(State.NEEDS_ATTENTION,
                        "Earlier copies were preserved. The current row or batch journal may be incomplete; review exact operation records. No automatic retry or cleanup.",
                        receipts.toList(), members.size - receipts.size)
                }
            }
            try {
                journal.finished()
                Result(State.EXPORTED, "Created " + receipts.size +
                    " distinct verified Downloads files. Original ZIP preserved.",
                    receipts.toList(), 0)
            } catch (_: Exception) {
                Result(State.NEEDS_ATTENTION,
                    "Every file has an exact verified receipt, but batch completion was not saved durably. Review the batch operation record.",
                    receipts.toList(), 0)
            }
        }
    }
}
