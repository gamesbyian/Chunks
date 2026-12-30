package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.Settlement
import kotlinx.coroutines.CancellationException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONArray

internal object LocalNestedZipPublication {
    private val sha256 = Regex("[0-9a-f]{64}")

    data class SelectedOutput(val source: LocalNestedZipReview.FileChoice, val name: String)
    data class BatchResult(val message: String, val receipts: List<OwnedMediaStoreDocumentPublication.Receipt> = emptyList())

    fun defaultOutputName(sourceName: String): String? {
        val extension = LocalSingleZipMediaStoreExport.supportedExtension(sourceName) ?: return null
        return if (LocalSingleZipMediaStoreExport.supports(sourceName)) sourceName else "nested-file.$extension"
    }

    fun validOutputName(sourceName: String, requestedName: String): Boolean =
        LocalSingleZipMediaStoreExport.supports(requestedName) &&
            LocalSingleZipMediaStoreExport.supportedExtension(sourceName) == requestedName.substringAfterLast('.')

    fun validSelection(selection: List<SelectedOutput>, budget: Long): Boolean =
        selection.size in 2..LocalNestedZipReview.MAX_SELECTED &&
            selection.all { output ->
                output.source.archives.isNotEmpty() &&
                    output.source.bytes in 0L..LocalSingleZipMediaStoreExport.MAX_MEMBER_BYTES.toLong() &&
                    validOutputName(output.source.name, output.name)
            } &&
            selection.sumOf { it.source.bytes } <= minOf(budget, LocalNestedZipReview.MAX_SELECTED_BYTES.toLong()) &&
            selection.map { it.source.archives to it.source.name }.toSet().size == selection.size &&
            selection.map { it.name.lowercase(Locale.ROOT) }.toSet().size == selection.size

    fun save(
        context: Context, source: Uri, reviewedSha256: String, selected: LocalNestedZipReview.FileChoice,
        requestedName: String, cancelled: () -> Boolean
    ): String {
        if (cancelled() || !sha256.matches(reviewedSha256) || selected.archives.isEmpty() ||
            !validOutputName(selected.name, requestedName)) return "Review the exact nested file and output name again before saving."
        val mime = checkNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(requestedName))
        val operation = operationId(reviewedSha256, selected)
        val journal = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$operation.log")
        if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return previousOutcome(context, operation)

        val payload = LocalZipDocumentInspector.stage(context, source, LocalNestedZipReview.MAX_ROOT_BYTES, cancelled, captureDigest = true).use { stage ->
            val file = stage.file ?: return@use null
            if (stage.sha256 != reviewedSha256 || cancelled()) return@use null
            LocalNestedZipReview.readSelected(file, context.cacheDir, selected, cancelled)
        } ?: return "The reviewed ZIP or nested file could not be confirmed. Review the source again."
        if (cancelled()) return "Save cancelled before creating a Downloads file."
        return try {
            val receipt = payload.inputStream().use {
                OwnedMediaStoreDocumentPublication.publishVerified(context, requestedName,
                    mime, it, payload.size.toLong(),
                    digest(payload), exactOperationId = operation, cancelled = cancelled)
            }
            "Saved and verified: ${receipt.publishedName}"
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            previousOutcome(context, operation)
        }
    }

    fun saveSelection(
        context: Context, source: Uri, reviewedSha256: String, selection: List<SelectedOutput>, cancelled: () -> Boolean
    ): BatchResult {
        val stoppedBeforeSave = "Save stopped before creating any Downloads files."
        if (cancelled()) return BatchResult(stoppedBeforeSave)
        if (!sha256.matches(reviewedSha256) ||
            !validSelection(selection, LocalNestedZipReview.MAX_SELECTED_BYTES.toLong())) {
            return BatchResult("Review two to eight exact nested files and their distinct Downloads names.")
        }
        val operations = selection.map { operationId(reviewedSha256, it.source) }
        val root = OwnedMediaStorePublicationJournal.journalRoot(context)
        if (operations.any { !Files.notExists(root.resolve("$it.log"), LinkOption.NOFOLLOW_LINKS) }) {
            return BatchResult("A selected file has an earlier Downloads operation. Review its receipt before choosing a new set.")
        }
        val payloads = LocalZipDocumentInspector.stage(context, source, LocalNestedZipReview.MAX_ROOT_BYTES, cancelled, captureDigest = true).use { stage ->
            val file = stage.file ?: return@use null
            if (stage.sha256 != reviewedSha256 || cancelled()) return@use null
            LocalNestedZipReview.readSelection(file, context.cacheDir, selection.map { it.source }, cancelled)
        }
        if (cancelled()) return BatchResult(stoppedBeforeSave)
        if (payloads == null) return BatchResult("The reviewed ZIP or selected files could not be confirmed. Review the source again.")

        val batch = try {
            OwnedMediaStoreZipBatchJournal.begin(context, selection.map { it.name })
        } catch (_: Exception) {
            return BatchResult("The Downloads operation could not be recorded. No files were saved.")
        }
        val publication = batch.publishReviewed(
            stop = cancelled,
            onUncertain = { if (it is CancellationException) throw it }
        ) { index ->
            val output = selection[index]
            val payload = payloads[index]
            val mime = checkNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(output.name))
            payload.inputStream().use {
                OwnedMediaStoreDocumentPublication.publishVerified(context, output.name, mime, it,
                    payload.size.toLong(), digest(payload), exactOperationId = operations[index], cancelled = cancelled)
            }
        }
        val count = publication.receipts.size
        val message = when (publication.settlement) {
            Settlement.STOPPED -> "Stopped after $count verified Downloads ${if (count == 1) "file" else "files"}."
            Settlement.STOP_UNCONFIRMED -> "The save stopped. Check Downloads exports for the operation records."
            Settlement.ROW_UNCERTAIN -> "The save needs review. Verified files were kept. Check Downloads exports for the operation records."
            Settlement.FINISHED -> "Saved and verified $count nested files. Original ZIP kept."
            Settlement.FINISH_UNCONFIRMED -> "The files were verified. Check Downloads exports for the batch completion record."
        }
        return BatchResult(message, publication.receipts)
    }

    private fun operationId(reviewedSha256: String, selected: LocalNestedZipReview.FileChoice): String {
        val identity = JSONArray().put("nested-zip-member-v1").put(reviewedSha256)
            .put(JSONArray(selected.archives)).put(selected.name).toString()
        return digest(identity.toByteArray(Charsets.UTF_8)).take(32)
    }

    private fun previousOutcome(context: Context, operation: String): String {
        val previous = OwnedMediaStorePublicationJournal.assess(context, operation)
        return if (previous.verdict == OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED) {
            "This exact nested file was already saved to Downloads/Chunks Exports."
        } else {
            "The save could not be confirmed. Check Downloads exports for the saved operation before taking further action."
        }
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).toHexString()
}
