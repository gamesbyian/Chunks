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

    private class Element(val id: Long, val start: Long, val end: Long, val unknownSize: Boolean)
    private class Attached(val name: String, val mime: String?, val start: Long, val size: Long)

    fun read(source: MediaByteSource): EmbeddedMediaTags? = runCatching {
        val src = BudgetedMediaByteSource(source, READ_BUDGET)
        val reader = Reader(src)
        val header = reader.element(0, src.size)?.takeIf { it.id == EBML } ?: return@runCatching null
        val segment = reader.element(header.end, src.size)?.takeIf { it.id == SEGMENT } ?: return@runCatching null
        var title: String? = null
        var attachments: Element? = null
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
        val files = mutableListOf<Attached>()
        attachments?.let { a ->
            reader.children(a) { f -> if (f.id == ATTACHED_FILE) reader.attached(f)?.let(files::add) }
        }
        val cover = coverOf(files)
        val picture = cover?.takeIf { it.size in 4..MAX_COVER_BYTES.toLong() }
            ?.let { src.read(it.start, it.size.toInt()) }?.takeIf { it.size.toLong() == cover.size }
        val mime = picture?.let(::imageMime)
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }?.take(200)
        if (mime == null && cleanTitle == null) return@runCatching null
        EmbeddedMediaTags(EmbeddedTagFormat.MATROSKA, title = cleanTitle, video = true,
            picture = picture.takeIf { mime != null }, pictureMime = mime)
    }.getOrNull()

    /** The Matroska convention: `cover.*` first, then the landscape `cover_land.*`; never small or other images. */
    private fun coverOf(files: List<Attached>): Attached? {
        fun image(f: Attached) = f.mime?.lowercase() in setOf("image/jpeg", "image/jpg", "image/png") ||
            f.name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png")
        val named = files.filter(::image)
        return named.firstOrNull { it.name.substringBeforeLast('.').equals("cover", ignoreCase = true) }
            ?: named.firstOrNull { it.name.substringBeforeLast('.').equals("cover_land", ignoreCase = true) }
    }

    private fun imageMime(b: ByteArray): String? = when {
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "image/png"
        else -> null
    }

    private class Reader(private val src: MediaByteSource) {
        private var elements = 0

        /** The element at [o], bounded by [parentEnd]; null when malformed or past the limits. */
        fun element(o: Long, parentEnd: Long): Element? {
            if (o < 0 || o >= parentEnd || ++elements > MAX_ELEMENTS) return null
            val b = src.read(o, 12)
            if (b.isEmpty()) return null
            val idLen = Integer.numberOfLeadingZeros(b[0].toInt() and 0xFF) - 23
            if (idLen !in 1..4 || b.size < idLen + 1) return null
            var id = 0L
            for (i in 0 until idLen) id = (id shl 8) or (b[i].toLong() and 0xFF)
            val first = b[idLen].toInt() and 0xFF
            val sizeLen = Integer.numberOfLeadingZeros(first) - 23
            if (sizeLen !in 1..8 || b.size < idLen + sizeLen) return null
            var size = (first and (0xFF shr sizeLen)).toLong()
            var allOnes = size == (0xFF shr sizeLen).toLong()
            for (i in 1 until sizeLen) {
                val v = b[idLen + i].toInt() and 0xFF
                allOnes = allOnes && v == 0xFF
                size = (size shl 8) or v.toLong()
            }
            val start = o + idLen + sizeLen
            if (allOnes) return Element(id, start, parentEnd, true)
            val end = start + size
            if (size < 0 || end > parentEnd || end < start) return null
            return Element(id, start, end, false)
        }

        fun children(parent: Element, each: (Element) -> Unit) {
            var o = parent.start
            while (o < parent.end) {
                val c = element(o, parent.end) ?: return
                each(c)
                if (c.unknownSize) return
                o = c.end
            }
        }

        fun uint(e: Element): Long? {
            val n = e.end - e.start
            if (n !in 1..8) return null
            val b = src.read(e.start, n.toInt())
            if (b.size.toLong() != n) return null
            return b.fold(0L) { v, x -> (v shl 8) or (x.toLong() and 0xFF) }
        }

        fun text(e: Element): String? {
            val n = e.end - e.start
            if (n !in 1..1024) return null
            return String(src.read(e.start, n.toInt()), Charsets.UTF_8).trimEnd('\u0000')
        }

        /** Segment-relative position of the first SeekHead entry for [target]. */
        fun seekTo(head: Element, target: Long): Long? {
            var found: Long? = null
            children(head) { seek ->
                if (found != null || seek.id != SEEK) return@children
                var id: Long? = null; var pos: Long? = null
                children(seek) { c -> when (c.id) { SEEK_ID -> id = uint(c); SEEK_POSITION -> pos = uint(c) } }
                if (id == target && pos != null && pos!! >= 0) found = pos
            }
            return found
        }

        fun attached(file: Element): Attached? {
            var name: String? = null; var mime: String? = null; var data: Element? = null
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
