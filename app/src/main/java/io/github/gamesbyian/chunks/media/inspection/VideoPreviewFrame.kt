package io.github.gamesbyian.chunks.media.inspection

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/** One decoded preview frame: ephemeral derived data with its time and the bytes read to make it. */
data class VideoPreview(val frame: Bitmap, val atMs: Long, val bytesRead: Long)

/**
 * "Generate preview" for one local video (MEDIA-INSPECTION): decodes at most [ATTEMPTS] frames on this
 * device, reading at most [MAX_READ_BYTES] of the file, downsampled to [MAX_EDGE]. Prefers a frame that is
 * neither near-black nor blank. Nothing is cached, published or copied; failure returns null.
 */
object VideoPreviewFrame {
    const val MAX_READ_BYTES = 96L shl 20
    const val MAX_EDGE = 640
    private const val ATTEMPTS = 3

    /** Decodes the frame nearest [atUs] from [data]; the platform retriever by default. */
    fun interface FrameGrabber {
        fun grab(data: MediaDataSource, atUs: Long): Bitmap?
        /** Platform frames belong to this preview. An injected grabber retains its own frames by default. */
        fun discard(frame: Bitmap) {}
    }

    /** One platform reader and data source for the whole preview, including later frame attempts. */
    private class PlatformFrameGrabber : FrameGrabber, AutoCloseable {
        private var retriever: MediaMetadataRetriever? = null
        private var attached = false

        override fun grab(data: MediaDataSource, atUs: Long): Bitmap? = try {
            val decoder = retriever ?: MediaMetadataRetriever().also { retriever = it }
            if (!attached) {
                decoder.setDataSource(data)
                attached = true
            }
            decoder.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_EDGE, MAX_EDGE)
        } catch (_: RuntimeException) { null }

        override fun discard(frame: Bitmap) = frame.recycle()
        override fun close() { runCatching { retriever?.release() } }
    }

    /** Candidate times: 10%, 25% and 50% of a known duration, else fixed early offsets. */
    internal fun times(durationMs: Long?): List<Long> =
        if (durationMs != null && durationMs > 0) listOf(durationMs / 10, durationMs / 4, durationMs / 2)
        else listOf(5_000L, 30_000L, 60_000L)

    fun generate(source: MediaByteSource, durationMs: Long?, allowed: () -> Boolean,
                 grabber: FrameGrabber? = null, requestedMs: Long? = null): VideoPreview? {
        val candidates = if (requestedMs == null) times(durationMs).take(ATTEMPTS) else {
            if (durationMs == null || requestedMs !in 0 until durationMs || requestedMs > Long.MAX_VALUE / 1000) return null
            listOf(requestedMs)
        }
        return if (grabber != null) generateAt(source, candidates, allowed, grabber)
        else PlatformFrameGrabber().use { generateAt(source, candidates, allowed, it) }
    }

    private fun generateAt(source: MediaByteSource, candidates: List<Long>, allowed: () -> Boolean,
                           grab: FrameGrabber): VideoPreview? {
        val budget = BudgetedMediaByteSource(source, MAX_READ_BYTES)
        var read = 0L
        val data = object : MediaDataSource() {
            override fun getSize() = source.size
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (!allowed()) throw IOException(tr("inspection.video_preview_frame.preview_no_longer_allowed",
                    "Preview no longer allowed"))
                if (position >= source.size || size <= 0) return -1
                val count = budget.readInto(position, buffer, offset, size)
                if (count == 0) return -1
                read += count
                return count
            }
            override fun close() = Unit
        }
        var fallback: VideoPreview? = null
        try {
            for (atMs in candidates) {
                if (atMs > Long.MAX_VALUE / 1000) continue
                if (!allowed()) return null
                val frame = try { grab.grab(data, atMs * 1000) } catch (_: IOException) { null } ?: continue
                var keep = false
                try {
                    if (!allowed()) return null
                    val preview = VideoPreview(frame, atMs, read)
                    if (informative(frame)) {
                        if (fallback?.frame === frame) fallback = null
                        keep = true
                        return preview
                    }
                    if (fallback == null) {
                        fallback = preview
                        keep = true
                    }
                } finally {
                    if (!keep && fallback?.frame !== frame) grab.discard(frame)
                }
            }
            val retained = fallback?.takeIf { allowed() }?.copy(bytesRead = read)
            if (retained != null) fallback = null
            return retained
        } finally {
            fallback?.let { grab.discard(it.frame) }
        }
    }

    /** A frame is informative when it is not near-black and not a single flat colour (16×16 luminance sample). */
    internal fun informative(frame: Bitmap): Boolean {
        if (frame.width <= 0 || frame.height <= 0) return false
        val samples = DoubleArray(16 * 16) { index ->
            val x = index % 16
            val y = index / 16
            val p = frame.getPixel(x * (frame.width - 1) / 15, y * (frame.height - 1) / 15)
            0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
        }
        val mean = samples.average()
        val spread = kotlin.math.sqrt(samples.sumOf { (it - mean) * (it - mean) } / samples.size)
        return mean >= 24 && spread >= 6
    }
}
