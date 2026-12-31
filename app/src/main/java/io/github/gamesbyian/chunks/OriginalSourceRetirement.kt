package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The one engine-neutral application of the global original-`.torrent`
 * Keep/Archive/Delete policy after an Add across all five clients.
 *
 * Only a verified NEW exact job ([verifiedNewHash] non-null) may archive a
 * private copy or request deletion; an uncertain, exact-session or
 * Start-unverified result always keeps the original. Delete is never
 * performed here: it becomes a separate request the person must confirm.
 */
internal object OriginalSourceRetirement {
    class Result(val note: String?, val deletion: OriginalDeletionRequest?,
        /** The person chose something for the file that did not happen. */
        val problem: Boolean = false)

    suspend fun afterAdd(
        context: Context,
        frozen: RemoteAddSession.FrozenOriginalHandling,
        exactEnvironmentId: String,
        verifiedNewHash: String?,
        /** Both digests read back for this registration. Local reports a legacy locator, a client the full v2 digest. */
        verifiedIdentity: io.github.gamesbyian.chunks.model.TorrentIdentity? = null
    ): Result {
        if (frozen.handling == OriginalTorrentHandling.KEEP) return Result(null, null)
        val verifiedNew = verifiedNewHash
            ?: return Result(tr("original_source_retirement.the_original_torrent_file_was_kept_because",
                "The original .torrent file was kept because this Add did not verify a new transfer."), null, true)
        val reported = verifiedIdentity?.let {
            if (exactEnvironmentId == EnvironmentSnapshots.LOCAL.value) it.legacyLocator() else it.v2 ?: it.v1
        }
        if (reported != null && verifiedNew != reported)
            return Result(tr("original_source_retirement.the_original_torrent_file_was_kept_because_2",
                "The original .torrent file was kept because the reported identity changed."), null, true)
        if (frozen.bytes.size !in 1..TorrentMetainfoReader.MAX_BYTES)
            return Result(tr("original_source_retirement.the_original_torrent_file_was_kept_because_3",
                "The original .torrent file was kept because its size could not be verified."), null, true)
        return try {
            withContext(Dispatchers.IO) {
                val result = SourceTorrentArchive(context.filesDir).apply(frozen.handling,
                    OriginalTorrentOrigin.ANDROID_DOCUMENT, frozen.bytes,
                    SourceAddVerification(exactEnvironmentId,
                        if (verifiedIdentity == null) verifiedNew else verifiedIdentity.v1,
                        verifiedNew = true, verifiedV2 = verifiedIdentity?.v2))
                val archived = result.outcome is SourceArchiveOutcome.ArchivedCopy
                val mayReviewDeletion = result.outcome == SourceArchiveOutcome.OriginalDeletionRequiresApproval ||
                    archived && frozen.deletable
                val deletion = result.reviewed?.takeIf { mayReviewDeletion }?.let { reviewed ->
                    OriginalDeletionRequest(frozen.document,
                        OriginalTorrentDocuments.displayName(context.contentResolver, frozen.document),
                        reviewed.size, reviewed.sha256, reviewed.name, archived = archived)
                }
                Result(archiveOutcomeMessage(result.outcome, frozen.handling), deletion,
                    !archived && result.outcome != SourceArchiveOutcome.OriginalKept && deletion == null)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result(archiveOutcomeMessage(SourceArchiveOutcome.IoFailure, frozen.handling), null, true)
        }
    }
}

/** A separately approved original-document action remains bound to its exact reviewed request. */
internal class OriginalAddDocumentState {
    var deletion by mutableStateOf<OriginalDeletionRequest?>(null)
    var note by mutableStateOf<String?>(null)
    /** [note] says something the person should read before Add is left for them. */
    var problem by mutableStateOf(false)
    var deleting by mutableStateOf(false)
        private set

    fun keep(request: OriginalDeletionRequest) {
        if (deleting || deletion !== request) return
        deletion = null
        note = if (request.archived)
            tr("original_source_retirement.the_original_torrent_file_was_kept_chunks",
                "The original .torrent file was kept; Chunks also keeps its archived copy.")
        else tr("original_source_retirement.the_original_torrent_file_was_kept", "The original .torrent file was kept.")
    }

    fun delete(resolver: ContentResolver, scope: CoroutineScope, request: OriginalDeletionRequest) {
        if (deleting || deletion !== request) return
        deleting = true
        scope.launch {
            try {
                val result = OriginalTorrentDocuments.deleteReviewed(resolver, request, current = { deletion === request })
                if (deletion === request) {
                    note = originalDeletionMessage(result, request.archived)
                    problem = result != OriginalDeletionOutcome.DELETED
                }
            } finally {
                if (deletion === request) deletion = null
                deleting = false
            }
        }
    }
}

@Composable
internal fun OriginalAddDocumentStatus(state: OriginalAddDocumentState, scope: CoroutineScope) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    state.deletion?.let { request ->
        OriginalDeletionPrompt(request, busy = state.deleting,
            onDelete = { state.delete(resolver, scope, request) },
            onKeep = { state.keep(request) })
    }
    state.note?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
