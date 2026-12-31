package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.readTorrentDefinition
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * External Android .torrent entry point, separate from magnet URL handling.
 * A single temporarily granted content:// Uri with a torrent or generic-binary
 * MIME type can enter Add review. Providers often use opaque document IDs,
 * so a filename-shaped URI is not required. The bytes, not MIME/filename,
 * must pass the bounded strict metainfo parser before any Add/Start. No engine
 * mutation or network request is performed by intent admission.
 */
internal object SharedTorrentDocument {
    private val acceptedTypes = setOf(
        "application/x-bittorrent", "application/x-torrent", "application/vnd.bittorrent"
    )

    fun fromIntent(intent: Intent?): Uri? {
        return try {
            when (intent?.action) {
                Intent.ACTION_VIEW -> {
                    val viewed = intent.data ?: return null
                    val clip = intent.clipData
                    if (clip != null && clip.itemCount != 1) return null
                    val grantUri = clip?.getItemAt(0)?.uri
                    viewed.takeIf { (grantUri == null || grantUri == it) && accepts(it, intent) }
                }
                Intent.ACTION_SEND -> (SharedAndroidItem.read(intent) as? SharedAndroidItem.One)?.uri
                    ?.takeIf { accepts(it, intent) }
                else -> null
            }
        } catch (_: RuntimeException) { null }
    }

    fun accepts(uri: Uri, intent: Intent): Boolean {
        // No file:// or HTTP(S) source, even when a caller lies about its type.
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        val mime = intent.type?.trim()?.lowercase(java.util.Locale.ROOT)
        // A provider's content URI may end in an opaque row ID. The Android
        // chooser cannot inspect DISPLAY_NAME, and synchronous provider queries
        // here could block Activity startup. Generic-binary MIME therefore
        // only provisionally admits a source. The review's strict 10 MiB parser
        // still rejects arbitrary files before any authorized Add/Start.
        // Android can resolve VIEW against the sending provider's MIME type
        // without filling in Intent.type. Admit that handoff provisionally,
        // as for generic binary, and require the same bounded metainfo read.
        val androidResolvedViewType = mime == null && intent.action == Intent.ACTION_VIEW
        return androidResolvedViewType || mime in acceptedTypes || mime == "application/octet-stream"
    }

    interface ComparisonInput {
        val preview: io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
        val bytes: ByteArray
    }

    data class Reviewed(override val preview: TorrentMetainfoPreview, override val bytes: ByteArray) : ComparisonInput

    /** Keep the wider parser confined to offline comparison, with no access to Add. */
    suspend fun readComparison(resolver: ContentResolver, uri: Uri): ComparisonInput {
        val content = readPickedCandidate(resolver, uri)
        return withContext(Dispatchers.Default) { comparison(content) }
    }

    internal fun comparisonStream(input: java.io.InputStream): ComparisonInput =
        comparison(boundedBytes(input))

    private fun comparison(content: ByteArray): ComparisonInput {
        return object : ComparisonInput {
            override val preview = TorrentMetainfoReader.reviewLocalFile(content)
            override val bytes = content
        }
    }

    /** Remote clients keep their qualified v1 contract; a verified hybrid is refused before any request. */
    val REMOTE_HYBRID_REFUSED: String get() = tr("shared_torrent_document.this_client_cannot_add_a_bittorrent_v2",
        "This client cannot add a BitTorrent v2 or hybrid document. Choose This device or a supported qBittorrent client. Nothing was " +
        "sent.")

    /** Legacy remote Add keeps the same strict v1 parser used by the stream fixtures. */
    suspend fun read(resolver: ContentResolver, uri: Uri): Reviewed {
        val bytes = readPickedCandidate(resolver, uri)
        return withContext(Dispatchers.Default) { reviewAdd(bytes) }
    }

    /** The selected document and the owning screen share the bounded provider read lifetime. */
    suspend fun readPickedLocal(
        resolver: ContentResolver, uri: Uri, current: () -> Boolean = { true }
    ): PendingLocalAdd = preparePickedLocal(resolver, uri, current) { preview, bytes ->
        PendingLocalAdd(preview, bytes, originalDocument = uri)
    }

    suspend fun preparePickedLocal(
        resolver: ContentResolver, uri: Uri, current: () -> Boolean,
        prepare: (LocalMetainfoPreview, ByteArray) -> PendingLocalAdd
    ): PendingLocalAdd {
        val bytes = readPickedCandidate(resolver, uri, current)
        return withContext(Dispatchers.Default) {
            if (!current()) throw IOException(tr("shared_torrent_document.document_review_expired", "Document review expired"))
            prepare(TorrentMetainfoReader.reviewLocalFile(bytes), bytes)
        }
    }

    /** For callers with an exact existing-definition check of their own. */
    suspend fun readPickedCandidate(
        resolver: ContentResolver, uri: Uri, current: () -> Boolean = { true }
    ): ByteArray {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { tr("common.only_android_content_documents_are_accepted",
            "Only Android content documents are accepted") }
        if (!current()) throw IOException(tr("shared_torrent_document.document_review_expired", "Document review expired"))
        val bytes = ProviderDocumentRead.read<ByteArray?>(
            resolver, uri, unavailable = { null }, busy = { null }
        ) { input, read -> input.readTorrentDefinition(checkActive = read.checkActive) }
            ?: throw IOException(tr("shared_torrent_document.the_selected_document_is_unavailable", "The selected document is unavailable"))
        if (!current()) throw IOException(tr("shared_torrent_document.document_review_expired", "Document review expired"))
        return bytes
    }

    /** Shared bounded parser for Android VIEW, SEND and the remote file picker. */
    internal fun readStream(input: java.io.InputStream): Reviewed = reviewAdd(boundedBytes(input))

    private fun reviewAdd(bytes: ByteArray): Reviewed =
        Reviewed(TorrentMetainfoReader.reviewForAdd(bytes), bytes)

    private fun boundedBytes(input: java.io.InputStream): ByteArray = input.use { it.readTorrentDefinition() }
}
