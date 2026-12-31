package io.github.gamesbyian.chunks.media.inspection

import java.util.zip.CRC32
import java.util.zip.Inflater

/** Bounded, read-only ZIP observations for embedded media. No filesystem extraction. */
internal class BoundedMediaZip(source: MediaByteSource) {
    private val src = BudgetedMediaByteSource(source, 16L * 1024 * 1024)

    class Entry(
        val name: String, val method: Int, val flags: Int, val crc: Long,
        val compressed: Long, val size: Long, val localOffset: Long
    )

    /** A visitor may keep selected members. Use them only after the whole directory was accepted. */
    fun visit(accept: (Entry) -> Unit): Boolean {
        val size = src.size
        if (size < 22) return false
        val tailLength = minOf(size, 22L + 65_535).toInt()
        val tail = src.read(size - tailLength, tailLength)
        var eocd = -1
        for (i in tail.size - 22 downTo 0) if (u32(tail, i) == 0x06054b50L) { eocd = i; break }
        if (eocd < 0) return false
        val count = u16(tail, eocd + 10)
        val dirSize = u32(tail, eocd + 12)
        val dirOffset = u32(tail, eocd + 16)
        if (count == 0xFFFF || dirSize == 0xFFFFFFFFL || dirOffset == 0xFFFFFFFFL) return false // ZIP64
        if (count > MAX_ENTRIES || dirSize > MAX_DIRECTORY_BYTES || dirOffset + dirSize > size) return false
        val dir = src.read(dirOffset, dirSize.toInt())
        var p = 0
        repeat(count) {
            if (p + 46 > dir.size || u32(dir, p) != 0x02014b50L) return false
            val nameLength = u16(dir, p + 28); val extra = u16(dir, p + 30); val comment = u16(dir, p + 32)
            if (p + 46 + nameLength > dir.size) return false
            val name = String(dir, p + 46, nameLength, if (u16(dir, p + 8) and 0x800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1)
            accept(Entry(name, u16(dir, p + 10), u16(dir, p + 8), u32(dir, p + 16),
                u32(dir, p + 20), u32(dir, p + 24), u32(dir, p + 42)))
            p += 46 + nameLength + extra + comment
        }
        return true
    }

    /** One entry's bytes, refusing encryption, unknown methods and anything over [limit]. */
    fun read(e: Entry, limit: Int): ByteArray? {
        if (e.flags and 1 != 0 || e.size > limit || e.compressed > limit || e.name.endsWith("/")) return null
        val header = src.read(e.localOffset, 30)
        if (header.size < 30 || u32(header, 0) != 0x04034b50L) return null
        val start = e.localOffset + 30 + u16(header, 26) + u16(header, 28)
        val raw = src.read(start, e.compressed.toInt())
        if (raw.size.toLong() != e.compressed) return null
        val bytes = when (e.method) {
            0 -> raw.takeIf { it.size.toLong() == e.size }
            8 -> inflateExact(raw, e.size.toInt())
            else -> null
        } ?: return null
        return bytes.takeIf { CRC32().apply { update(it) }.value == e.crc }
    }

    private fun inflateExact(raw: ByteArray, size: Int): ByteArray? {
        val inflater = Inflater(true)
        try {
            inflater.setInput(raw)
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = inflater.inflate(bytes, offset, size - offset)
                if (count <= 0) return null
                offset += count
            }
            if (!inflater.finished() && inflater.inflate(ByteArray(1)) != 0) return null
            return bytes.takeIf { inflater.finished() && inflater.remaining == 0 }
        } finally { inflater.end() }
    }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, i: Int) = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)

    private companion object {
        const val MAX_DIRECTORY_BYTES = 4 * 1024 * 1024
        const val MAX_ENTRIES = 20_000
    }
}

/** Decode predefined XML entities only. The parsed value remains inert display text. */
internal fun decodeArchiveXmlText(value: String): String = value
    .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
    .replace("&apos;", "'").replace("&amp;", "&")
