package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.model.ZipPayloadStatus
import io.github.gamesbyian.chunks.model.ZipPayloadVerifier
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.Settlement
import java.io.IOException
import java.util.zip.ZipFile
import io.github.gamesbyian.chunks.l10n.tr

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
            return Result(State.BLOCKED, tr("local_multi_zip_media_store_export.no_zip_publication_was_started",
                "No ZIP publication was started."))
        val staged = LocalZipDocumentInspector.stage(context, source, cancelled = cancelled)
        return staged.use { owned ->
            val file = owned.file ?: return@use Result(State.BLOCKED,
                owned.failure ?: tr("local_multi_zip_media_store_export.the_zip_cannot_be_reopened_safely",
                    "The ZIP cannot be reopened safely."))
            val observation = ZipPayloadVerifier.observe(file, maxExpandedBytes = MAX_TOTAL_BYTES,
                cancelled = cancelled, captureMemberDigests = true)
            val inventory = observation.inventory
            val verified = observation.payload
            if (inventory.status == ZipPreflightStatus.BLOCKED ||
                inventory.fileCount !in 2..MAX_FILES ||
                verified.status != ZipPayloadStatus.VERIFIED_READ_ONLY ||
                verified.verifiedFiles != inventory.fileCount ||
                (verified.actualOutputBytes ?: -1L) !in 0L..MAX_TOTAL_BYTES)
                return@use Result(State.BLOCKED,
                    tr("local_multi_zip_media_store_export.only_2_to_verified_files_up_to",
                        "Only 2 to {maxFILES} verified files up to 1 GiB in total are supported. No destination was created.",
                        MAX_FILES))
            LocalDownloadsCopyNames.shortage(context, verified.actualOutputBytes ?: 0L)?.let { return@use Result(State.BLOCKED, it) }
            val zip = try { ZipFile(file) } catch (_: Exception) {
                return@use Result(State.BLOCKED, tr("local_multi_zip_media_store_export.the_zip_changed_no_destination_was_created",
                    "The ZIP changed. No destination was created."))
            }
            zip.use { extractChecked(context, it, observation, cancelled) }
        }
    }

    private fun extractChecked(
        context: Context, zip: ZipFile, observation: ZipPayloadVerifier.Observation, cancelled: () -> Boolean
    ): Result {
        val inventory = observation.inventory
        val verified = observation.payload
        // Admit the whole set of verified members before creating the first row.
        val members: List<Member> = try {
            val files = LocalSingleZipMediaStoreExport.files(zip)
            val names = names(files.map { it.first })
            if (names == null || files.size != inventory.fileCount || files.any { it.first !in inventory.names } ||
                files.sumOf { it.second.size } != verified.actualOutputBytes) throw IOException(tr("local_multi_zip_media_store_export.zip_inventory_changed",
                    "ZIP inventory changed"))
            files.map { (path, entry) ->
                Member(path, entry, names.getValue(path),
                    observation.memberDigests[entry.name] ?: throw IOException(tr("common.unverified_zip_member", "Unverified ZIP member")))
            }
        } catch (_: Exception) {
            return Result(State.BLOCKED,
                tr("local_multi_zip_media_store_export.the_zip_changed_was_cancelled_or_failed",
                    "The ZIP changed, was cancelled or failed verification. No destination was created."))
        }
        if (cancelled()) return Result(State.BLOCKED,
            tr("local_multi_zip_media_store_export.cancelled_before_any_downloads_creation", "Cancelled before any Downloads creation."))
        // No destination row may be created without a durably recorded
        // complete batch intent. This private journal is informational
        // only, and can NEVER authorize provider cleanup or retries.
        val batch = try {
            OwnedMediaStoreZipBatchJournal.begin(context, members.map { it.name })
        } catch (_: Exception) {
            return Result(State.BLOCKED,
                tr("local_multi_zip_media_store_export.the_batch_intent_could_not_be_saved",
                    "The batch intent could not be saved durably. Nothing was published."))
        }
        val publication = batch.publishReviewed(stop = cancelled) { index ->
            val member = members[index]
            val mime = checkNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(member.name))
            LocalSingleZipMediaStoreExport.checkedStream(zip, member.entry, MAX_TOTAL_BYTES, cancelled).use { input ->
                OwnedMediaStoreDocumentPublication.publishVerified(context, member.name, mime, input, member.entry.size,
                    member.sha256, cancelled = cancelled, maxBytes = MAX_TOTAL_BYTES)
            }
        }
        val receipts = publication.receipts.mapIndexed { index, row ->
            Published(members[index].path, row.publishedName, row.uri)
        }
        val remaining = members.size - receipts.size
        return when (publication.settlement) {
            Settlement.STOPPED, Settlement.STOP_UNCONFIRMED -> Result(
                if (publication.settlement == Settlement.STOPPED) State.PARTIAL else State.NEEDS_ATTENTION,
                tr("local_multi_zip_media_store_export.stopped_after_verified_new_file_s_earlier",
                    "Stopped after {receiptsCount} verified new file(s). Earlier files were preserved.",
                    receipts.size), receipts, remaining)
            Settlement.ROW_UNCERTAIN -> Result(State.NEEDS_ATTENTION,
                tr("local_multi_zip_media_store_export.earlier_copies_were_preserved_the_current_row",
                    "Earlier copies were preserved. The current row or batch journal may be incomplete; review exact operation " +
                    "records. No automatic retry or cleanup."),
                receipts, remaining)
            Settlement.FINISHED -> Result(State.EXPORTED,
                tr("local_multi_zip_media_store_export.created_distinct_verified_downloads_files_original_zip",
                    "Created {receiptsCount} distinct verified Downloads files. Original ZIP preserved.",
                    receipts.size), receipts)
            Settlement.FINISH_UNCONFIRMED -> Result(State.NEEDS_ATTENTION,
                tr("local_multi_zip_media_store_export.every_file_has_an_exact_verified_receipt",
                    "Every file has an exact verified receipt, but batch completion was not saved durably. Review the batch operation " +
                    "record."),
                receipts)
        }
    }
}
