package io.github.gamesbyian.chunks.media.inspection

/**
 * Bounded, read-only reader for a Matroska/WebM file's attached cover image (the Matroska
 * attachment convention: `cover.jpg`/`cover.png`, then `cover_land.*`) and its segment title.
 * Untrusted input: element counts, sizes and total bytes read are capped; attachments are found
 * directly or through the SeekHead (they are often stored after the media clusters). Fonts,
 * subtitles and arbitrary images are never taken as a cover.
 */
object MatroskaAttachmentReader {
    const val READ_BUDGET = 8L * 1024 * 1024
    private const val MAX_COVER_BYTES = 6 * 1024 * 1024
    private const val MAX_ELEMENTS = 4_000

    private const val EBML = 0x1A45DFA3L
    private const val SEGMENT = 0x18538067L
    private const val SEEK_HEAD = 0x114D9B74L
    private const val SEEK = 0x4DBBL
    private const val SEEK_ID = 0x53ABL
    private const val SEEK_POSITION = 0x53ACL
    private const val INFO = 0x1549A966L
    private const val TITLE = 0x7BA9L
    private const val ATTACHMENTS = 0x1941A469L
    private const val ATTACHED_FILE = 0x61A7L
    private const val FILE_NAME = 0x466EL
    private const val FILE_MEDIA_TYPE = 0x4660L
    private const val FILE_DATA = 0x465CL
    private const val CLUSTER = 0x1F43B675L

    private val imageMimeTypes = setOf("image/jpeg", "image/jpg", "image/png")
    private val imageExtensions = setOf("jpg", "jpeg", "png")

    private class Attached(val name: String, val mime: String?, val start: Long, val size: Long)

    fun read(source: MediaByteSource): EmbeddedMediaTags? = mediaObservation {
        val src = BudgetedMediaByteSource(source, READ_BUDGET)
        val reader = Reader(src)
        val header = reader.element(0, src.size)?.takeIf { it.id == EBML } ?: return@mediaObservation null
        val segment = reader.element(header.end, src.size)?.takeIf { it.id == SEGMENT } ?: return@mediaObservation null
        var title: String? = null
        var attachments: EbmlElement? = null
        var seekPosition: Long? = null
        var o = segment.start
        while (o < segment.end) {
            val e = reader.element(o, segment.end) ?: break
            when (e.id) {
                SEEK_HEAD -> if (seekPosition == null) seekPosition = reader.seekTo(e, ATTACHMENTS)
                INFO -> reader.children(e) { c -> if (c.id == TITLE) title = reader.text(c) }
                ATTACHMENTS -> attachments = e
            }
            if (e.id == CLUSTER || e.unknownSize || attachments != null) break
            o = e.end
        }
        if (attachments == null) attachments = seekPosition?.let { segment.start + it }
            ?.takeIf { it in segment.start until segment.end }
            ?.let { reader.element(it, segment.end) }?.takeIf { it.id == ATTACHMENTS }
        val cover = attachments?.let(reader::cover)
        val picture = cover?.takeIf { it.size in 4..MAX_COVER_BYTES.toLong() }
            ?.let { src.read(it.start, it.size.toInt()) }?.takeIf { it.size.toLong() == cover.size }
        val mime = picture?.let(::imageMime)
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }?.take(200)
        if (mime == null && cleanTitle == null) return@mediaObservation null
        EmbeddedMediaTags(EmbeddedTagFormat.MATROSKA, title = cleanTitle, video = true,
            picture = picture.takeIf { mime != null }, pictureMime = mime)
    }

    private fun imageMime(b: ByteArray): String? = when {
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "image/png"
        else -> null
    }

    private class Reader(private val src: MediaByteSource) {
        private var elements = 0

        /** The element at [o], bounded by [parentEnd]; null when malformed or past the limits. */
        fun element(o: Long, parentEnd: Long): EbmlElement? {
            if (o < 0 || o >= parentEnd || ++elements > MAX_ELEMENTS) return null
            val header = src.read(o, minOf(12L, parentEnd - o).toInt())
            return readEbmlElement(o, parentEnd) { position ->
                header.getOrNull((position - o).toInt())?.toInt()?.and(0xFF) ?: -1
            }
        }

        fun children(parent: EbmlElement, each: (EbmlElement) -> Unit) =
            whileChildren(parent) {
                each(it)
                true
            }

        private fun whileChildren(parent: EbmlElement, next: (EbmlElement) -> Boolean) {
            var offset = parent.start
            while (offset < parent.end) {
                val child = element(offset, parent.end) ?: return
                if (!next(child) || child.unknownSize) return
                offset = child.end
            }
        }

        /** The first conventional cover wins. Keep at most one landscape fallback. */
        fun cover(parent: EbmlElement): Attached? {
            var preferred: Attached? = null
            var landscape: Attached? = null
            whileChildren(parent) { child ->
                if (child.id == ATTACHED_FILE) {
                    val file = attached(child)
                    if (file != null && (file.mime?.lowercase() in imageMimeTypes ||
                            file.name.substringAfterLast('.', "").lowercase() in imageExtensions)) {
                        val stem = file.name.substringBeforeLast('.')
                        if (stem.equals("cover", ignoreCase = true)) preferred = file
                        else if (landscape == null && stem.equals("cover_land", ignoreCase = true)) landscape = file
                    }
                }
                preferred == null
            }
            return preferred ?: landscape
        }

        fun uint(e: EbmlElement): Long? {
            val n = e.end - e.start
            if (n !in 1..8) return null
            val b = src.read(e.start, n.toInt())
            if (b.size.toLong() != n) return null
            return b.fold(0L) { v, x -> (v shl 8) or (x.toLong() and 0xFF) }
        }

        fun text(e: EbmlElement): String? {
            val n = e.end - e.start
            if (n !in 1..1024) return null
            return String(src.read(e.start, n.toInt()), Charsets.UTF_8).trimEnd('\u0000')
        }

        /** Segment-relative position of the first SeekHead entry for [target]. */
        fun seekTo(head: EbmlElement, target: Long): Long? {
            var found: Long? = null
            whileChildren(head) { seek ->
                if (seek.id != SEEK) return@whileChildren true
                var id: Long? = null; var pos: Long? = null
                children(seek) { c -> when (c.id) { SEEK_ID -> id = uint(c); SEEK_POSITION -> pos = uint(c) } }
                if (id == target) found = pos?.takeIf { it >= 0 }
                found == null
            }
            return found
        }

        fun attached(file: EbmlElement): Attached? {
            var name: String? = null; var mime: String? = null; var data: EbmlElement? = null
            children(file) { c ->
                when (c.id) {
                    FILE_NAME -> name = text(c)
                    FILE_MEDIA_TYPE -> mime = text(c)
                    FILE_DATA -> if (!c.unknownSize) data = c
                }
            }
            val d = data ?: return null
            return Attached(name ?: return null, mime, d.start, d.end - d.start)
        }
    }
}
