package io.github.gamesbyian.chunks

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O111: one picture file shown from bytes that were already checked. Drawn by Android's own decoder on this device,
 * reduced to [MAX_EDGE], first frame only. Nothing is cached or copied. Undecodable bytes give null.
 */
internal object PicturePreview {
    const val MAX_BYTES = 24 * 1024 * 1024
    private const val MAX_PIXELS = 64L * 1024 * 1024
    /** A JPEG is reduced while it is decoded, so a very large photo needs little more memory than its preview. */
    private const val MAX_JPEG_PIXELS = 256L * 1024 * 1024
    const val MAX_EDGE = 1280
    private val NAMES = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")

    fun eligible(path: String, size: Long) =
        size in 1L..MAX_BYTES.toLong() && path.substringAfterLast('.', "").lowercase(Locale.ROOT) in NAMES

    fun decode(bytes: ByteArray): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val (width, height) = target(info.size.width, info.size.height, info.mimeType == "image/jpeg")
            decoder.setTargetSize(width, height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }

    /** Refuses a picture whose declared size alone would need too much memory. */
    fun target(width: Int, height: Int, jpeg: Boolean = false): Pair<Int, Int> {
        require(width > 0 && height > 0 && width.toLong() * height <= if (jpeg) MAX_JPEG_PIXELS else MAX_PIXELS)
        val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height))
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }
}

@Composable
internal fun PicturePreviewImage(picture: Bitmap?, name: String) {
    if (picture == null) {
        Text(tr("picture_preview.this_file_could_not_be_shown_as", "This file could not be shown as a picture."), style = MaterialTheme.typography.bodySmall)
        return
    }
    Image(picture.asImageBitmap(), contentDescription = tr("picture_preview.preview_of", "Preview of {name}", name), contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).testTag("picture-preview"))
}
