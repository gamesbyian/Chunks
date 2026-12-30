package io.github.gamesbyian.chunks.media.inspection

import io.github.gamesbyian.chunks.model.compareNaturalPathRuns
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
    private val issueNumber = Regex("^\\d{1,5}")
    private val infoFields = listOf("Series", "Number", "Volume", "Year", "Writer", "Title", "Publisher")
        .associateWith { field -> Regex("<$field>([^<]{1,300})</$field>") }

    internal data class Entry(val name: String, val method: Int, val flags: Int, val compressed: Long, val size: Long, val localOffset: Long)

    fun read(source: MediaByteSource): EmbeddedMediaTags? = mediaObservation {
        val bounded = BudgetedMediaByteSource(source, READ_BUDGET)
        val entries = directory(bounded) ?: return@mediaObservation null
        val info = entries.firstOrNull { it.name.substringAfterLast('/').equals("ComicInfo.xml", ignoreCase = true) }
            ?.let { data(bounded, it, MAX_INFO_BYTES) }?.toString(Charsets.UTF_8)
        val cover = firstCover(entries)
        val picture = cover?.let { data(bounded, it, MAX_COVER_BYTES) }
        val mime = cover?.name?.substringAfterLast('.')?.lowercase()?.let { if (it == "jpg") "image/jpeg" else "image/$it" }
        val fields = info?.let(::comicInfo) ?: emptyMap()
        if (fields.isEmpty() && picture == null) return@mediaObservation null
        EmbeddedMediaTags(EmbeddedTagFormat.COMIC_INFO, title = fields["Title"], artist = fields["Writer"]?.substringBefore(',')?.trim(),
            album = fields["Series"], year = fields["Year"]?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2200 },
            track = fields["Number"]?.let { issueNumber.find(it.trim())?.value?.toIntOrNull() },
            picture = picture, pictureMime = mime.takeIf { picture != null })
    }

    private fun visible(name: String) = name.splitToSequence('/').none { it.startsWith(".") || it == "__MACOSX" }

    private fun firstCover(entries: List<Entry>): Entry? {
        var cover: Entry? = null
        var bestName = ""
        for (entry in entries) {
            val name = entry.name
            if (name.substringAfterLast('.', "").lowercase() !in imageExtensions || !visible(name)) continue
            val normalized = name.lowercase()
            if (cover == null || compareNaturalPathRuns(normalized, bestName) < 0) {
                cover = entry
                bestName = normalized
            }
        }
        return cover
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
        for ((field, pattern) in infoFields) {
            val value = pattern.find(xml)?.groupValues?.get(1)?.let(::decodeArchiveXmlText)?.trim()
            if (!value.isNullOrEmpty()) put(field, value)
        }
    }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, i: Int) = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)
}

/** Decode predefined XML entities only. The parsed value remains inert display text. */
internal fun decodeArchiveXmlText(value: String): String = value
    .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
    .replace("&apos;", "'").replace("&amp;", "&")
