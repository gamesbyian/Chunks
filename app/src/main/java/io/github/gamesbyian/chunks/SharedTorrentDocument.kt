package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.ByteArrayOutputStream
import java.io.IOException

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
    fun readComparison(resolver: ContentResolver, uri: Uri): ComparisonInput {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        return comparisonStream(resolver.openInputStream(uri) ?: throw IOException("Document unavailable"))
    }

    internal fun comparisonStream(input: java.io.InputStream): ComparisonInput {
        val content = boundedBytes(input)
        return object : ComparisonInput {
            override val preview = TorrentMetainfoReader.reviewLocalFile(content)
            override val bytes = content
        }
    }

    /** Remote clients keep their qualified v1 contract; a verified hybrid is refused before any request. */
    const val REMOTE_HYBRID_REFUSED = "This client cannot add a BitTorrent v2 or hybrid document. " +
        "Choose This device or a supported qBittorrent client. Nothing was sent."

    /** Bounded document read, with a defensive no-progress limit for providers. */
    fun read(resolver: ContentResolver, uri: Uri): Reviewed {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Only Android content documents are accepted" }
        val input = resolver.openInputStream(uri)
            ?: throw IOException("The source app did not grant access to the torrent document")
        return readStream(input)
    }

    /** An explicit Local document selection. No remote upload or handoff authority. */
    fun readLocal(resolver: ContentResolver, uri: Uri): PendingLocalAdd = readForFullReview(resolver, uri)

    /** Review only. Each target validates the frozen bytes again before admission. */
    fun readForFullReview(resolver: ContentResolver, uri: Uri): PendingLocalAdd {
        val bytes = readCandidate(resolver, uri)
        return PendingLocalAdd(TorrentMetainfoReader.reviewLocalFile(bytes), bytes, uri)
    }

    /** Untrusted bounded bytes. A full metainfo review is mandatory before any draft. */
    internal fun readCandidate(resolver: ContentResolver, uri: Uri): ByteArray {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Only Android content documents are accepted" }
        return boundedBytes(resolver.openInputStream(uri)
            ?: throw IOException("The source app did not grant access to the torrent document"))
    }

    /** The strict v1 read for consumers whose contract has not been widened. */
    fun readV1(resolver: ContentResolver, uri: Uri): Reviewed = read(resolver, uri).also {
        require(it.preview.v2InfoHash == null) { "Only v1 metainfo is compared" }
    }

    /** Shared bounded parser for Android VIEW, SEND and the remote file picker. */
    internal fun readStream(input: java.io.InputStream): Reviewed {
        val bytes = boundedBytes(input)
        return Reviewed(TorrentMetainfoReader.reviewForAdd(bytes), bytes)
    }

    private fun boundedBytes(input: java.io.InputStream): ByteArray =
        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16_384)
            var emptyReads = 0
            while (true) {
                val count = stream.read(buffer)
                if (count == -1) break
                if (count == 0) {
                    if (++emptyReads > 16) throw IOException("Document provider returned no torrent bytes")
                    continue
                }
                emptyReads = 0
                if (output.size() + count > TorrentMetainfoReader.MAX_BYTES) {
                    throw IOException("Torrent metadata exceeds the 10 MiB limit")
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
}
