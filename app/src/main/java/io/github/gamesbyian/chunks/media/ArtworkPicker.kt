package io.github.gamesbyian.chunks.media

import android.graphics.Bitmap
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** One image the picker can apply. [wide] images go to the top of Details, the others to the transfer list. */
data class ArtworkPickerImage(
    val candidate: ArtworkCandidate, val thumbnail: Bitmap, val wide: Boolean, val sourceName: String,
    /** The record it belongs to, when the transfer itself is not identified. */
    val workTitle: String? = null
) {
    val id: String get() = candidate.url
}

data class ArtworkPickerSource(val id: String, val name: String, val loading: Boolean = true, val problem: String? = null)

/** What "Use this image" would do. Nothing changes before it is pressed. */
sealed class ArtworkPickerChoice {
    data class Image(val id: String) : ArtworkPickerChoice()
    data class BuiltIn(val kind: MediaKind) : ArtworkPickerChoice()
    /** Drop the person's own images and return to what the match provides. */
    object Automatic : ArtworkPickerChoice()
}

data class ArtworkPickerState(
    val images: List<ArtworkPickerImage> = emptyList(),
    val sources: List<ArtworkPickerSource> = emptyList(),
    val choice: ArtworkPickerChoice? = null,
    /** Why no provider was asked, e.g. online lookup is off. Saved images still show. */
    val limit: String? = null,
    val adding: Boolean = false,
    val applying: Boolean = false,
    val message: String? = null
) {
    val loading: Boolean get() = sources.any { it.loading }
    /** False when the chosen image is no longer in the grid. */
    val usable: Boolean get() = !applying && when (val c = choice) {
        null -> false
        is ArtworkPickerChoice.Image -> images.any { it.id == c.id }
        else -> true
    }
}

/**
 * One open artwork picker. The controller owns it, so results, the selection and any image added from the
 * device stay while another app is in front, and the reads go on. Closing it ends them and changes nothing.
 */
class ArtworkPicker internal constructor(
    val key: MediaTransferKey,
    /** The record whose images are offered; null when the transfer is not identified. */
    val work: MediaCandidate?
) {
    internal val mutable = MutableStateFlow(ArtworkPickerState())
    val state: StateFlow<ArtworkPickerState> get() = mutable
    internal val jobs = java.util.concurrent.CopyOnWriteArrayList<Job>()
    /** Images imported here that are not in use anywhere yet. */
    internal val imported = java.util.concurrent.CopyOnWriteArrayList<ArtworkCandidate>()
    @Volatile internal var closed = false
    private val seen = HashSet<String>()
    private val looks = ArrayList<Pair<Long, Float>>()

    internal fun say(message: String) = mutable.update { it.copy(message = message) }

    fun choose(choice: ArtworkPickerChoice) = mutable.update { it.copy(choice = choice, message = null) }

    /** Claims [url] so two sources never load the same image twice. */
    internal fun claim(url: String): Boolean = synchronized(seen) { seen.size < MAX_IMAGES && seen.add(url) }

    /** Adds [image] unless the same picture is already shown under another address. */
    internal fun add(image: ArtworkPickerImage, choose: Boolean = false) {
        if (closed) return
        val look = if (choose) null else lookOf(image.thumbnail) to image.thumbnail.width.toFloat() / image.thumbnail.height
        val known = look != null && synchronized(looks) {
            looks.any { (bits, ratio) -> java.lang.Long.bitCount(bits xor look.first) <= 2 && kotlin.math.abs(ratio - look.second) < 0.03f }
                .also { if (!it) looks.add(look) }
        }
        if (known || closed) return
        mutable.update { s ->
            val images = if (s.images.any { it.id == image.id }) s.images else if (choose) listOf(image) + s.images else s.images + image
            s.copy(images = images, choice = if (choose) ArtworkPickerChoice.Image(image.id) else s.choice)
        }
    }

    internal fun source(id: String, problem: String? = null) = mutable.update { s ->
        s.copy(sources = s.sources.map { if (it.id == id) it.copy(loading = false, problem = problem) else it })
    }

    internal companion object {
        const val MAX_IMAGES = 80
        const val THUMBNAIL_EDGE = 360

        /** A tiny brightness-gradient signature: the same picture at another size or quality gives nearly the same bits. */
        fun lookOf(bitmap: Bitmap): Long {
            val small = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
            fun light(x: Int, y: Int): Int = small.getPixel(x, y).let { (it shr 16 and 0xff) * 3 + (it shr 8 and 0xff) * 6 + (it and 0xff) }
            return try {
                var bits = 0L
                for (y in 0 until 8) {
                    var previous = light(0, y)
                    for (x in 1..8) {
                        val next = light(x, y)
                        bits = (bits shl 1) or (if (previous > next) 1L else 0L)
                        previous = next
                    }
                }
                bits
            } finally {
                if (small !== bitmap) small.recycle()
            }
        }
    }
}
