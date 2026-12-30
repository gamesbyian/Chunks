package io.github.gamesbyian.chunks.media.inspection

import java.util.zip.Inflater

/**
 * Reads a completed local comic book archive (.cbz, a ZIP) without extracting it: the
 * ComicInfo.xml facts (series, issue number, year, writer) and the first page image as the
 * embedded cover. Bounded reads only; ZIP64, encryption and unknown compression are refused.
 * Never writes or changes the archive.
 */
object ComicArchiveReader {
    const val READ_BUDGET = 16L * 1024 * 1024
    private const val MAX_DIRECTORY_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRIES = 20_000
    private const val MAX_INFO_BYTES = 256 * 1024
    private const val MAX_COVER_BYTES = 6 * 1024 * 1024
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp")

    internal data class Entry(val name: String, val method: Int, val flags: Int, val compressed: Long, val size: Long, val localOffset: Long)

    fun read(source: MediaByteSource): EmbeddedMediaTags? = mediaObservation {
        val bounded = BudgetedMediaByteSource(source, READ_BUDGET)
        val entries = directory(bounded) ?: return@mediaObservation null
        val info = entries.firstOrNull { it.name.substringAfterLast('/').equals("ComicInfo.xml", ignoreCase = true) }
            ?.let { data(bounded, it, MAX_INFO_BYTES) }?.toString(Charsets.UTF_8)
        val cover = entries.filter { e -> visible(e.name) && e.name.substringAfterLast('.', "").lowercase() in imageExtensions }
            .minWithOrNull(compareBy(naturalOrder) { it.name.lowercase() })
        val picture = cover?.let { data(bounded, it, MAX_COVER_BYTES) }
        val mime = cover?.name?.substringAfterLast('.')?.lowercase()?.let { if (it == "jpg") "image/jpeg" else "image/$it" }
        val fields = info?.let(::comicInfo) ?: emptyMap()
        if (fields.isEmpty() && picture == null) return@mediaObservation null
        EmbeddedMediaTags(EmbeddedTagFormat.COMIC_INFO, title = fields["Title"], artist = fields["Writer"]?.substringBefore(',')?.trim(),
            album = fields["Series"], year = fields["Year"]?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2200 },
            track = fields["Number"]?.let { Regex("^\\d{1,5}").find(it.trim())?.value?.toIntOrNull() },
            picture = picture, pictureMime = mime.takeIf { picture != null })
    }

    private fun visible(name: String) = name.split('/').none { it.startsWith(".") || it == "__MACOSX" }

    /** Natural order so "page2" sorts before "page10". */
    private val naturalOrder = Comparator<String> { a, b ->
        val ra = Regex("\\d+|\\D+").findAll(a).map { it.value }.toList()
        val rb = Regex("\\d+|\\D+").findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(ra.size, rb.size)) {
            val x = ra[i]; val y = rb[i]
            val c = if (x[0].isDigit() && y[0].isDigit()) compareValues(x.trimStart('0').length, y.trimStart('0').length)
                .takeIf { it != 0 } ?: x.trimStart('0').compareTo(y.trimStart('0')) else x.compareTo(y)
            if (c != 0) return@Comparator c
        }
        ra.size - rb.size
    }

    internal fun directory(src: MediaByteSource): List<Entry>? {
        val size = src.size
        if (size < 22) return null
        val tailLength = minOf(size, 22L + 65_535).toInt()
        val tail = src.read(size - tailLength, tailLength)
        var eocd = -1
        for (i in tail.size - 22 downTo 0) if (u32(tail, i) == 0x06054b50L) { eocd = i; break }
        if (eocd < 0) return null
        val count = u16(tail, eocd + 10)
        val dirSize = u32(tail, eocd + 12)
        val dirOffset = u32(tail, eocd + 16)
        if (count == 0xFFFF || dirSize == 0xFFFFFFFFL || dirOffset == 0xFFFFFFFFL) return null // ZIP64
        if (count > MAX_ENTRIES || dirSize > MAX_DIRECTORY_BYTES || dirOffset + dirSize > size) return null
        val dir = src.read(dirOffset, dirSize.toInt())
        val out = ArrayList<Entry>(count)
        var p = 0
        repeat(count) {
            if (p + 46 > dir.size || u32(dir, p) != 0x02014b50L) return null
            val nameLength = u16(dir, p + 28); val extra = u16(dir, p + 30); val comment = u16(dir, p + 32)
            if (p + 46 + nameLength > dir.size) return null
            val name = String(dir, p + 46, nameLength, if (u16(dir, p + 8) and 0x800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1)
            out += Entry(name, u16(dir, p + 10), u16(dir, p + 8), u32(dir, p + 20), u32(dir, p + 24), u32(dir, p + 42))
            p += 46 + nameLength + extra + comment
        }
        return out
    }

    /** One entry's bytes, refusing encryption, unknown methods and anything over [limit]. */
    internal fun data(src: MediaByteSource, e: Entry, limit: Int): ByteArray? {
        if (e.flags and 1 != 0 || e.size > limit || e.compressed > limit || e.name.endsWith("/")) return null
        val header = src.read(e.localOffset, 30)
        if (header.size < 30 || u32(header, 0) != 0x04034b50L) return null
        val start = e.localOffset + 30 + u16(header, 26) + u16(header, 28)
        val raw = src.read(start, e.compressed.toInt())
        if (raw.size.toLong() != e.compressed) return null
        return when (e.method) {
            0 -> raw.takeIf { it.size.toLong() == e.size }
            8 -> {
                val inflater = Inflater(true)
                try {
                    inflater.setInput(raw)
                    val out = ByteArray(e.size.toInt())
                    var n = 0
                    while (n < out.size && !inflater.finished()) {
                        val r = inflater.inflate(out, n, out.size - n)
                        if (r == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                        n += r
                    }
                    out.takeIf { n == out.size }
                } finally { inflater.end() }
            }
            else -> null
        }
    }

    /** Simple ComicInfo field extraction; values are entity-decoded and length-bounded. */
    internal fun comicInfo(xml: String): Map<String, String> = buildMap {
        for (field in listOf("Series", "Number", "Volume", "Year", "Writer", "Title", "Publisher")) {
            Regex("<$field>([^<]{1,300})</$field>").find(xml)?.groupValues?.get(1)?.let { v ->
                val clean = v.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&amp;", "&").trim()
                if (clean.isNotEmpty()) put(field, clean)
            }
        }
    }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, i: Int) = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)
}
