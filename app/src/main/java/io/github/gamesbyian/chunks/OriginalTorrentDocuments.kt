package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.storage.IndependentReadbackWitness
import io.github.gamesbyian.chunks.storage.openableDocumentName
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Process-memory only: a lost request after process death simply keeps the original. */
internal class OriginalDeletionRequest(
    val document: Uri,
    val displayName: String,
    val reviewedSize: Long,
    val reviewedSha256: String,
    val transferName: String,
    /** Archive-as-move: a verified private copy already exists, so this only removes the original. */
    val archived: Boolean = false
)

internal enum class OriginalDeletionOutcome { DELETED, CHANGED, REFUSED, UNCONFIRMED }

internal fun originalDeletionMessage(outcome: OriginalDeletionOutcome, archived: Boolean = false): String = when (outcome) {
    OriginalDeletionOutcome.DELETED -> if (archived)
        tr("original_torrent_documents.the_original_torrent_file_was_moved_into",
            "The original .torrent file was moved into Chunks: its archived copy stays and the original was removed.")
        else tr("original_torrent_documents.the_original_torrent_file_was_deleted_the",
            "The original .torrent file was deleted. The transfer and its downloaded files are unchanged.")
    OriginalDeletionOutcome.CHANGED -> tr("original_torrent_documents.the_original_torrent_changed_or_couldnt_be",
        "The original .torrent changed or couldn't be read, so Chunks kept it.")
    OriginalDeletionOutcome.REFUSED -> tr("original_torrent_documents.android_didnt_allow_chunks_to_delete_the",
        "Android didn't allow Chunks to delete the original .torrent. It was kept.")
    OriginalDeletionOutcome.UNCONFIRMED -> tr("original_torrent_documents.chunks_couldnt_confirm_deletion_check_your_files",
        "Chunks couldn't confirm deletion. Check your Files app; Chunks won't retry automatically.")
}

internal object OriginalTorrentDocuments {
    /**
     * The document's own provider advertises deletion (DocumentsContract
     * FLAG_SUPPORTS_DELETE). Most shared-content URIs are not documents or carry only a
     * read grant, so Delete is not offered for them. Read-only; call off the UI thread.
     */
    fun supportsDelete(context: Context, document: Uri): Boolean = try {
        DocumentsContract.isDocumentUri(context, document) &&
            context.contentResolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null, null, null)?.use {
                val flags = it.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                flags >= 0 && it.moveToFirst() &&
                    (it.getInt(flags) and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0
            } == true
    } catch (_: Exception) { false }

    /** Display name only, for the confirmation; never logged or persisted. */
    fun displayName(resolver: ContentResolver, document: Uri): String = try {
        resolver.openableDocumentName(document)
    } catch (_: Exception) { null }?.takeIf { it.isNotBlank() }?.take(160) ?: tr("original_torrent_documents.this_torrent_file",
        "this .torrent file")

    /**
     * Deletes exactly the reviewed document, only after its bytes still match the
     * reviewed SHA-256 and only through the document provider's own delete. Absence
     * on a fresh read is required before DELETED is reported. Never retried.
     */
    suspend fun deleteReviewed(
        resolver: ContentResolver,
        request: OriginalDeletionRequest,
        current: () -> Boolean = { true },
        delete: (Uri) -> Boolean = { DocumentsContract.deleteDocument(resolver, it) }
    ): OriginalDeletionOutcome {
        if (!current() || request.reviewedSize !in 1L..TorrentMetainfoReader.MAX_BYTES.toLong())
            return OriginalDeletionOutcome.CHANGED
        val digest = ProviderDocumentRead.read<String?>(resolver, request.document, { null }, { null }) { input, read ->
            IndependentReadbackWitness.sha256OfExactStream(input, request.reviewedSize) { !read.active || !current() }
        }
        if (digest != request.reviewedSha256) return OriginalDeletionOutcome.CHANGED
        return withContext(Dispatchers.IO) {
            if (!current()) return@withContext OriginalDeletionOutcome.CHANGED
            ensureActive()
            val accepted = try {
                delete(request.document)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IOException) {
                false
            } catch (_: RuntimeException) {
                false
            }
            if (!accepted) return@withContext OriginalDeletionOutcome.REFUSED
            try {
                resolver.openInputStream(request.document)?.close()
                OriginalDeletionOutcome.UNCONFIRMED
            } catch (_: FileNotFoundException) {
                OriginalDeletionOutcome.DELETED
            } catch (_: IOException) {
                OriginalDeletionOutcome.UNCONFIRMED
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                // A revoked grant or other failed read after deletion cannot prove absence.
                OriginalDeletionOutcome.UNCONFIRMED
            }
        }
    }
}
