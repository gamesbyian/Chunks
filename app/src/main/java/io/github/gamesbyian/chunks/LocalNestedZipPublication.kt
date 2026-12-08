package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import kotlinx.coroutines.CancellationException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import org.json.JSONArray

internal object LocalNestedZipPublication {
    private val sha256 = Regex("[0-9a-f]{64}")

    fun defaultOutputName(sourceName: String): String? {
        val extension = LocalSingleZipMediaStoreExport.supportedExtension(sourceName) ?: return null
        return if (LocalSingleZipMediaStoreExport.supports(sourceName)) sourceName else "nested-file.$extension"
    }

    fun validOutputName(sourceName: String, requestedName: String): Boolean =
        LocalSingleZipMediaStoreExport.supports(requestedName) &&
            LocalSingleZipMediaStoreExport.supportedExtension(sourceName) == requestedName.substringAfterLast('.')

    fun save(
        context: Context, source: Uri, reviewedSha256: String, selected: LocalNestedZipReview.FileChoice,
        requestedName: String, cancelled: () -> Boolean
    ): String {
        if (cancelled() || !sha256.matches(reviewedSha256) || selected.archives.isEmpty() ||
            !validOutputName(selected.name, requestedName)) return "Review the exact nested file and output name again before saving."
        val mime = checkNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(requestedName))
        val identity = JSONArray().put("nested-zip-member-v1").put(reviewedSha256)
            .put(JSONArray(selected.archives)).put(selected.name).toString()
        val operation = digest(identity.toByteArray(Charsets.UTF_8)).take(32)
        val journal = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$operation.log")
        if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return previousOutcome(context, operation)

        val payload = LocalZipDocumentInspector.stage(context, source, LocalNestedZipReview.MAX_ROOT_BYTES).use { stage ->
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

    private fun previousOutcome(context: Context, operation: String): String {
        val previous = OwnedMediaStorePublicationJournal.assess(context, operation)
        return if (previous.phase == OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED ||
            previous.verdict == OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED) {
            "This exact nested file was already saved to Downloads/Chunks Exports."
        } else {
            "The save could not be confirmed. Check Downloads exports for the saved operation before taking further action."
        }
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
