package io.github.gamesbyian.chunks.model

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One ZIP cut into volumes: name.z01, name.z02 … name.zip as ZIP tools write it, or name.zip.001, name.zip.002 …
 * as 7-Zip does. [Join] gives the bytes of the ordinary ZIP that the volumes are together, with its directory
 * rewritten for one file, so that every check for an ordinary ZIP applies to it unchanged.
 */
internal object SplitZip {
    const val MAX_VOLUMES = 256
    private const val MAX_DIRECTORY_BYTES = 16L * 1024 * 1024
    private const val U32 = 0xffffffffL
    private val numbered = Regex("""(.+)\.zip\.([0-9]{3})""", RegexOption.IGNORE_CASE)
    private val zoned = Regex("""(.+)\.z([0-9]{2,3})""", RegexOption.IGNORE_CASE)
    private val last = Regex("""(.+)\.zip""", RegexOption.IGNORE_CASE)

    /** Whether [path] is named as a volume that is never a whole ZIP. The last name.zip looks like any other ZIP. */
    fun isVolume(path: String) = path.substringAfterLast('/').let { numbered.matches(it) || zoned.matches(it) }

    /** The volumes of each set in [paths] in order. A set with a number missing, repeated or in another case is left out. */
    fun sets(paths: List<String>): List<List<String>> {
        fun grouped(form: Regex) = paths.mapNotNull { path ->
            form.matchEntire(path.substringAfterLast('/'))?.let { match ->
                Triple(path.substringBeforeLast('/', "") + "/" + match.groupValues[1], match.groupValues[2].toInt(), path)
            }
        }.groupBy { it.first.lowercase(Locale.ROOT) }.values.map { rows -> rows.sortedBy { it.second } }.filter { rows ->
            rows.size < MAX_VOLUMES && rows.map { it.first }.toSet().size == 1 && rows.indices.all { rows[it].second == it + 1 }
        }
        val tails = paths.filter { last.matches(it.substringAfterLast('/')) }.groupBy { it.dropLast(4).lowercase(Locale.ROOT) }
        return grouped(zoned).mapNotNull { rows ->
            val stem = rows.first().first.removePrefix("/")
            tails[stem.lowercase(Locale.ROOT)]?.singleOrNull()?.takeIf { it.dropLast(4) == stem }?.let { rows.map { row -> row.third } + it }
        } + grouped(numbered).filter { it.size > 1 }.map { rows -> rows.map { it.third } }
    }

    class Invalid(message: String) : IOException(message)

    /** The joined ZIP: exactly [size] bytes from [open]. */
    class Join internal constructor(private val volumes: List<File>, private val skip: Long, private val data: Long, private val tail: ByteArray) {
        val size get() = data + tail.size
        fun open(): InputStream {
            var left = data
            var first = true
            val parts = volumes.asSequence().map { file ->
                FileInputStream(file).let { input ->
                    try { if (first) { first = false; input.channel.position(skip) } } catch (e: IOException) { input.close(); throw e }
                    Part(input, left) { left -= it }
                }
            } + sequenceOf(tail.inputStream())
            return SequenceInputStream(object : java.util.Enumeration<InputStream> {
                private val each = parts.iterator()
                override fun hasMoreElements() = each.hasNext()
                override fun nextElement() = each.next()
            })
        }
    }

    /** At most [limit] bytes of one volume. */
    private class Part(private val input: FileInputStream, private var limit: Long, private val read: (Long) -> Unit) : InputStream(), Closeable by input {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (limit <= 0) return -1
            val count = input.read(bytes, off, minOf(len.toLong(), limit).toInt())
            if (count > 0) { limit -= count; read(count.toLong()) }
            return count
        }
        override fun close() = input.close()
    }

    /** Reads only the end records and the directory. Throws [Invalid] unless [volumes] are one whole ZIP, in order. */
    fun join(volumes: List<File>, maxEntries: Int): Join {
        if (volumes.size !in 2..MAX_VOLUMES) throw Invalid(tr("model.split_zip.this_is_not_a_split_zip", "This is not a split ZIP."))
        val opened = mutableListOf<RandomAccessFile>()
        try {
            volumes.forEach { opened += RandomAccessFile(it, "r") }
            val starts = LongArray(volumes.size + 1)
            opened.forEachIndexed { at, file -> starts[at + 1] = starts[at] + file.length() }
            fun read(from: Long, count: Int): ByteArray {
                if (from < 0 || from + count > starts.last()) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
                    "The split ZIP's directory is invalid."))
                val bytes = ByteArray(count)
                var done = 0
                while (done < count) {
                    val at = from + done
                    val volume = (volumes.indices).last { starts[it] <= at && starts[it + 1] > at }
                    val here = minOf((count - done).toLong(), starts[volume + 1] - at).toInt()
                    opened[volume].seek(at - starts[volume])
                    opened[volume].readFully(bytes, done, here)
                    done += here
                }
                return bytes
            }
            return plan(volumes, starts, maxEntries, ::read)
        } finally { opened.forEach { runCatching { it.close() } } }
    }

    private fun plan(volumes: List<File>, starts: LongArray, maxEntries: Int, read: (Long, Int) -> ByteArray): Join {
        val total = starts.last()
        val ending = read(total - minOf(total, 22L + 65535), minOf(total, 22L + 65535).toInt())
        val at = (ending.size - 22 downTo 0).firstOrNull { u32(ending, it) == 0x06054b50L && it + 22 + u16(ending, it + 20) == ending.size }
            ?: throw Invalid(tr("model.split_zip.the_last_volume_of_this_zip_is", "The last volume of this ZIP is missing or damaged."))
        var records = total - ending.size + at
        val disk = u16(ending, at + 4)
        var directoryDisk = u16(ending, at + 6).toLong()
        var count = u16(ending, at + 10).toLong()
        var size = u32(ending, at + 12)
        var offset = u32(ending, at + 16)
        // Volumes cut by a ZIP tool count from the volume they are in; a plain cut keeps one file's own numbers.
        val cut = volumes.size - 1
        if (disk != cut && disk != 0 && disk != 0xffff) throw Invalid(tr("model.split_zip.a_volume_of_this_zip_is_missing",
            "A volume of this ZIP is missing or out of order."))
        fun position(volume: Long, within: Long): Long {
            if (volume != 0L && volume !in 1L..cut || within < 0) throw Invalid(tr("model.split_zip.the_split_zips_directory_names_a_volume",
                "The split ZIP's directory names a volume that is not here."))
            return starts[volume.toInt()] + within
        }
        if (disk == 0xffff || directoryDisk == 0xffffL || count == 0xffffL || size == U32 || offset == U32) {
            val locator = read(records - 20, 20)
            if (u32(locator, 0) != 0x07064b50L) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
                "The split ZIP's directory is invalid."))
            val start = position(u32(locator, 4), u64(locator, 8))
            val large = read(start, 56)
            if (u32(large, 0) != 0x06064b50L || start > records - 76) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
                "The split ZIP's directory is invalid."))
            directoryDisk = u32(large, 20)
            count = u64(large, 32)
            size = u64(large, 40)
            offset = u64(large, 48)
            records = start
        }
        if (count !in 0..maxEntries.toLong()) throw Invalid(tr("model.split_zip.the_split_zip_holds_too_many_files",
            "The split ZIP holds too many files to review."))
        val directory = position(directoryDisk, offset)
        if (size !in 0..MAX_DIRECTORY_BYTES || directory + size > records) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
            "The split ZIP's directory is invalid."))
        // A marker before the first file only says that the ZIP was, or could have been, split.
        val head = read(0, 8)
        val skip = if (u32(head, 0) in setOf(0x08074b50L, 0x30304b50L) && u32(head, 4) == 0x04034b50L) 4L else 0L
        val old = read(directory, size.toInt())
        val written = java.io.ByteArrayOutputStream(old.size + 98)
        var cursor = 0
        repeat(count.toInt()) {
            if (cursor + 46 > old.size || u32(old, cursor) != 0x02014b50L) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
                "The split ZIP's directory is invalid."))
            val name = u16(old, cursor + 28)
            val extra = u16(old, cursor + 30)
            val comment = u16(old, cursor + 32)
            if (cursor + 46 + name + extra + comment > old.size) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
                "The split ZIP's directory is invalid."))
            written.write(entry(old, cursor, name, extra, comment) { volume, within -> position(volume, within) - skip })
            cursor += 46 + name + extra + comment
        }
        if (cursor != old.size) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
            "The split ZIP's directory is invalid."))
        val rows = written.size().toLong()
        val from = directory - skip
        if (from < 0) throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid", "The split ZIP's directory is invalid."))
        val far = from >= U32
        if (far) {
            put(written, 0x06064b50, 4); put(written, 44, 8); put(written, 45, 2); put(written, 45, 2); put(written, 0, 4); put(written, 0, 4)
            put(written, count, 8); put(written, count, 8); put(written, rows, 8); put(written, from, 8)
            put(written, 0x07064b50, 4); put(written, 0, 4); put(written, from + rows, 8); put(written, 1, 4)
        }
        put(written, 0x06054b50, 4); put(written, 0, 2); put(written, 0, 2); put(written, count, 2); put(written, count, 2)
        put(written, rows, 4); put(written, if (far) U32 else from, 4); put(written, 0, 2)
        return Join(volumes, skip, from, written.toByteArray())
    }

    /** One directory entry for a single file, with its large values where they no longer fit. */
    private fun entry(old: ByteArray, at: Int, name: Int, extra: Int, comment: Int, position: (Long, Long) -> Long): ByteArray {
        fun bad(): Nothing = throw Invalid(tr("model.split_zip.the_split_zips_directory_is_invalid",
            "The split ZIP's directory is invalid."))
        var large: Int? = null
        var largeSize = 0
        val kept = java.io.ByteArrayOutputStream(extra)
        var cursor = at + 46 + name
        val end = cursor + extra
        while (cursor + 4 <= end) {
            val length = u16(old, cursor + 2)
            if (cursor + 4 + length > end) bad()
            if (u16(old, cursor) == 1 && large == null) { large = cursor + 4; largeSize = length }
            else kept.write(old, cursor, 4 + length)
            cursor += 4 + length
        }
        var used = 0
        fun next(bytes: Int): Int { if (used + bytes > largeSize) bad(); return (large ?: bad()) + used.also { used += bytes } }
        fun value(field: Int) = u32(old, at + field).let { if (it == U32) u64(old, next(8)) else it }
        val unpacked = value(24)
        val packed = value(20)
        val within = value(42)
        val volume = u16(old, at + 34).let { if (it == 0xffff) u32(old, next(4)) else it.toLong() }
        val offset = position(volume, within)
        if (unpacked < 0 || packed < 0 || offset < 0) bad()
        val values = listOf(unpacked, packed, offset).filter { it >= U32 }
        val added = java.io.ByteArrayOutputStream()
        if (values.isNotEmpty()) { put(added, 1, 2); put(added, values.size * 8L, 2); values.forEach { put(added, it, 8) } }
        val extras = added.toByteArray() + kept.toByteArray()
        if (extras.size > 0xffff) bad()
        val out = java.io.ByteArrayOutputStream(46 + name + extras.size + comment)
        out.write(old, at, 20)
        put(out, minOf(packed, U32), 4); put(out, minOf(unpacked, U32), 4)
        put(out, name.toLong(), 2); put(out, extras.size.toLong(), 2); put(out, comment.toLong(), 2)
        put(out, 0, 2); out.write(old, at + 36, 6); put(out, minOf(offset, U32), 4)
        out.write(old, at + 46, name)
        out.write(extras)
        out.write(old, at + 46 + name + extra, comment)
        return out.toByteArray()
    }

    private fun put(out: java.io.ByteArrayOutputStream, value: Long, bytes: Int) = repeat(bytes) { out.write((value ushr (8 * it)).toInt() and 255) }
    private fun u16(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
    private fun u32(bytes: ByteArray, at: Int) = u16(bytes, at).toLong() or (u16(bytes, at + 2).toLong() shl 16)
    private fun u64(bytes: ByteArray, at: Int) = u32(bytes, at) or (u32(bytes, at + 4) shl 32)
}
