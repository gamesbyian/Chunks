package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.CRC32

/** Distinguishes a format candidate from a checked header and from a decoded archive. */
internal object SevenZipVolumeReview {
    const val MAX_GROUPS = 32
    const val MAX_VOLUMES = 8
    const val MAX_BYTES = 8L * 1024 * 1024
    /** Contents review and Save: verified in place (or copied when small) and decoded by the isolated worker. */
    const val MAX_LARGE_VOLUMES = 256
    const val MAX_LARGE_BYTES = 64L * 1024 * 1024 * 1024
    private const val START_BYTES = 32
    private const val MAX_HEADER_BYTES = 256 * 1024
    private val name = Regex("""(.+\.7z)(?:\.([0-9]{3}))?""", RegexOption.IGNORE_CASE)
    private val signature = byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c)

    data class Group(val path: String, val files: List<LocalTransferFile>, val consecutive: Boolean) {
        /** The in-memory header check: up to eight volumes and 8 MiB. */
        val canInspect: Boolean get() = consecutive && files.size <= MAX_VOLUMES && files.all {
            it.wanted && it.sizeBytes in 1..MAX_BYTES && it.doneBytes == it.sizeBytes
        } && files.sumOf { it.sizeBytes } <= MAX_BYTES
        /** Contents review and Save of a complete set, without the in-memory header check. */
        val canExtract: Boolean get() = consecutive && files.all {
            it.wanted && it.priority > 0 && it.sizeBytes > 0 && it.doneBytes == it.sizeBytes
        } && files.checkedByteTotal { it.sizeBytes }?.let { it <= MAX_LARGE_BYTES } == true
    }
    private data class Volume(val stem: String, val number: Int?, val file: LocalTransferFile)
    enum class Header { CHECKED, INCOMPLETE, INVALID, UNAVAILABLE }

    fun groups(files: List<LocalTransferFile>): List<Group>? {
        val volumes = LinkedHashMap<String, MutableList<Volume>>()
        for (file in files) {
            val basename = file.path.substringAfterLast('/')
            val match = name.matchEntire(basename) ?: continue
            val path = file.path.removeSuffix(basename) + match.groupValues[1]
            val group = volumes.getOrPut(path.lowercase(Locale.ROOT)) {
                if (volumes.size == MAX_GROUPS) return null
                ArrayList()
            }
            group.add(Volume(path, match.groups[2]?.value?.toInt(), file))
        }
        return volumes.values.map { picked ->
            val sorted = picked.sortedBy { it.number }
            val stem = sorted.first().stem
            val exactStem = sorted.all { it.stem == stem }
            val consecutive = exactStem && (sorted.singleOrNull()?.number == null && sorted.size == 1 ||
                sorted.size in 2..MAX_LARGE_VOLUMES && sorted.indices.all { sorted[it].number == it + 1 })
            Group(stem, sorted.map(Volume::file), consecutive)
        }
    }

    fun inspect(volumes: List<MediaByteSource>): Header {
        if (volumes.size !in 1..MAX_VOLUMES) return Header.UNAVAILABLE
        val total = volumes.checkedByteTotal { it.size.takeIf { size -> size in 1..MAX_BYTES } }
            ?.takeIf { it <= MAX_BYTES } ?: return Header.UNAVAILABLE
        if (total < START_BYTES) return Header.INCOMPLETE
        val first = bytesAt(volumes, 0, START_BYTES) ?: return Header.UNAVAILABLE
        if (!first.copyOfRange(0, signature.size).contentEquals(signature)) return Header.INVALID
        // The current 7z major format is zero. A different version needs a decoder-specific proof.
        if (first[6] != 0.toByte()) return Header.UNAVAILABLE
        val littleEndian = ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN)
        if (crc(first.copyOfRange(12, START_BYTES)) != littleEndian.getInt(8)) return Header.INVALID
        val offset = littleEndian.getLong(12)
        val length = littleEndian.getLong(20)
        if (offset < 0 || length <= 0 || length > MAX_HEADER_BYTES) return Header.UNAVAILABLE
        // Subtraction checks avoid overflow when a malformed header supplies a huge offset.
        if (offset > total - START_BYTES || length > total - START_BYTES - offset) return Header.INCOMPLETE
        val end = START_BYTES + offset + length
        if (end != total) return Header.UNAVAILABLE
        val next = bytesAt(volumes, START_BYTES + offset, length.toInt()) ?: return Header.UNAVAILABLE
        return if (crc(next) == littleEndian.getInt(28)) Header.CHECKED else Header.INVALID
    }

    private fun bytesAt(volumes: List<MediaByteSource>, offset: Long, length: Int): ByteArray? {
        val result = ByteArray(length)
        var position = offset
        var copied = 0
        for (volume in volumes) {
            if (position >= volume.size) {
                position -= volume.size
                continue
            }
            val count = minOf((length - copied).toLong(), volume.size - position).toInt()
            val data = volume.read(position, count)
            if (data.size != count) return null
            data.copyInto(result, copied)
            copied += count
            if (copied == length) return result
            position = 0
        }
        return null
    }

    private fun crc(bytes: ByteArray): Int = CRC32().apply { update(bytes) }.value.toInt()
}
