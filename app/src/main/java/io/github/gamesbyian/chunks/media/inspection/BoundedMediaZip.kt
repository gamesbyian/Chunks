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

    /** Directory bytes and record positions validated before a caller can select a member. */
    class Directory internal constructor(private val bytes: ByteArray, private val offsets: IntArray) {
        fun visit(accept: (Entry) -> Unit) {
            for (offset in offsets) accept(entry(offset, name(offset)))
        }

        /** Preserve ZIP order and prefer an exact spelling to the first case-insensitive match. */
        fun find(path: String): Entry? {
            if (path.all { it.code <= 0x7f }) {
                for (offset in offsets) {
                    if (u16(bytes, offset + 28) == path.length &&
                        path.indices.all { bytes[offset + 46 + it].toInt() == path[it].code })
                        return entry(offset, path)
                }
            }
            var fallback: Entry? = null
            for (offset in offsets) {
                val name = name(offset)
                if (name == path) return entry(offset, name)
                if (fallback == null && name.equals(path, ignoreCase = true)) fallback = entry(offset, name)
            }
            return fallback
        }

        private fun name(offset: Int): String = String(bytes, offset + 46, u16(bytes, offset + 28),
            if (u16(bytes, offset + 8) and 0x800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1)

        private fun entry(offset: Int, name: String) = Entry(name, u16(bytes, offset + 10),
            u16(bytes, offset + 8), u32(bytes, offset + 16), u32(bytes, offset + 20),
            u32(bytes, offset + 24), u32(bytes, offset + 42))
    }

    fun directory(): Directory? {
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
        if (dir.size.toLong() != dirSize) return null
        val offsets = IntArray(count)
        var position = 0
        for (index in offsets.indices) {
            if (position + 46 > dir.size || u32(dir, position) != 0x02014b50L) return null
            offsets[index] = position
            position += 46 + u16(dir, position + 28) + u16(dir, position + 30) + u16(dir, position + 32)
            if (position > dir.size) return null
        }
        return Directory(dir, offsets)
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

    private companion object {
        fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
        fun u32(b: ByteArray, i: Int) = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)

        const val MAX_DIRECTORY_BYTES = 4 * 1024 * 1024
        const val MAX_ENTRIES = 20_000
    }
}

/** Decode predefined XML entities only. The parsed value remains inert display text. */
internal fun decodeArchiveXmlText(value: String): String = value
    .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
    .replace("&apos;", "'").replace("&amp;", "&")
