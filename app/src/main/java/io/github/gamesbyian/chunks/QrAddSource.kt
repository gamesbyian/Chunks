package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.ReaderException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import io.github.gamesbyian.chunks.rpc.readAtMost
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

internal sealed interface QrAddSource {
    data class Link(val value: String) : QrAddSource {
        override fun toString() = "QrAddSource.Link(private)"
    }

    class BrowserDefinition(val draft: PendingLocalAdd) : QrAddSource

    data object UnreadableImage : QrAddSource
    data object NoCode : QrAddSource
    data object MultipleCodes : QrAddSource
    data object UnsupportedLink : QrAddSource
}

/** The decoder reads pixels and validates link syntax without opening the decoded address. */
internal object QrAddDecoder {
    private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
    private const val MAX_IMAGE_PIXELS = 64L * 1024 * 1024
    private const val MAX_DECODED_EDGE = 1600

    suspend fun read(resolver: ContentResolver, uri: Uri, localDraft: Boolean = false): QrAddSource {
        val image = ProviderDocumentRead.read<ByteArray?>(resolver, uri, { null }, { null }) { input, read ->
            input.readAtMost(MAX_IMAGE_BYTES + 1, read.checkActive)
        } ?: return QrAddSource.UnreadableImage
        if (image.isEmpty() || image.size > MAX_IMAGE_BYTES) return QrAddSource.UnreadableImage
        return withContext(Dispatchers.Default) { decodeImage(image, localDraft) }
    }

    private fun decodeImage(image: ByteArray, localDraft: Boolean): QrAddSource {
        return try {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(image))) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                require(width > 0 && height > 0 && width.toLong() * height <= MAX_IMAGE_PIXELS)
                if (maxOf(width, height) > MAX_DECODED_EDGE) {
                    val scale = MAX_DECODED_EDGE.toDouble() / maxOf(width, height)
                    decoder.setTargetSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            try {
                read(bitmap, localDraft)
            } finally {
                bitmap.recycle()
            }
        } catch (_: IOException) {
            QrAddSource.UnreadableImage
        } catch (_: IllegalArgumentException) {
            QrAddSource.UnreadableImage
        } catch (_: SecurityException) {
            QrAddSource.UnreadableImage
        }
    }

    fun read(bitmap: Bitmap, localDraft: Boolean = false): QrAddSource {
        val width = bitmap.width
        val height = bitmap.height
        if (width !in 1..MAX_DECODED_EDGE || height !in 1..MAX_DECODED_EDGE) return QrAddSource.UnreadableImage
        val software = if (bitmap.config == Bitmap.Config.HARDWARE)
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return QrAddSource.UnreadableImage else bitmap
        return try {
            val pixels = IntArray(width * height)
            software.getPixels(pixels, 0, width, 0, 0, width, height)
            read(pixels, width, height, localDraft)
        } finally {
            if (software !== bitmap) software.recycle()
        }
    }

    internal fun read(pixels: IntArray, width: Int, height: Int, localDraft: Boolean = false): QrAddSource {
        if (width !in 1..MAX_DECODED_EDGE || height !in 1..MAX_DECODED_EDGE ||
            pixels.size != width * height) return QrAddSource.UnreadableImage
        val source = RGBLuminanceSource(width, height, pixels)
        val codes = try {
            QRCodeMultiReader().decodeMultiple(BinaryBitmap(HybridBinarizer(source)),
                mapOf(DecodeHintType.TRY_HARDER to true))
        } catch (_: ReaderException) {
            return QrAddSource.NoCode
        }
        if (codes.isEmpty()) return QrAddSource.NoCode
        if (codes.size != 1) return QrAddSource.MultipleCodes

        val text = codes.single().text.trim()
        if (text.startsWith("chunks-peer-v1:") || text.substringAfter('#', "").startsWith("chunks-peer-v1:")) {
            if (!localDraft) return QrAddSource.UnsupportedLink
            val draft = browserPeerDraft(text) ?: return QrAddSource.UnsupportedLink
            return QrAddSource.BrowserDefinition(draft)
        }
        val magnet = MagnetDraftCheck.inspect(text)
        if (magnet is MagnetDraftCheck.Valid) return QrAddSource.Link(magnet.normalized)
        // Only the interactive Local form can carry a v2 selection into file review.
        if (localDraft && text.startsWith("magnet:?", ignoreCase = true) &&
            (LocalTorrentLink.forDraft(text) is TorrentLinkCheck.Fetchable ||
                io.github.gamesbyian.chunks.engine.LocalPeerDefinition.forLocalDraft(text)?.let { it.requiredV1 == null } == true)) return QrAddSource.Link(text)
        // The signed exact source alone would lose the required digest. Hand the complete
        // magnet to Add and leave any network access to its explicit Local fetch review.
        if (text.startsWith("magnet:?", ignoreCase = true) &&
            (LocalTorrentLink.inspect(text) is TorrentLinkCheck.Fetchable ||
                io.github.gamesbyian.chunks.engine.LocalPeerDefinition.parse(text) != null)) return QrAddSource.Link(text)
        val link = TorrentLinkCheck.inspect(text)
        return if (link is TorrentLinkCheck.Fetchable) QrAddSource.Link(link.uri.toString())
        else QrAddSource.UnsupportedLink
    }
}

internal enum class PublicQr(private val labelMessage: Message) {
    ATOM(message("qr_add_source.atom_feed", "Atom feed")), RELEASE(message("qr_add_source.release", "release"));
    val label: String get() = labelMessage.text

    fun preview(source: QrAddSource): QrAddSource = when (source) {
        is QrAddSource.Link -> {
            val allowed = when (this) {
                ATOM -> io.github.gamesbyian.chunks.create.publicAtomAddress(source.value) != null
                RELEASE -> io.github.gamesbyian.chunks.create.PublicReleaseListing.releaseTarget(source.value) != null
            }
            if (allowed) source else QrAddSource.UnsupportedLink
        }
        is QrAddSource.BrowserDefinition -> QrAddSource.UnsupportedLink
        else -> source
    }
}
