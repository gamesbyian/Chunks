package io.github.gamesbyian.chunks.media.inspection

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Bounded random-access reads of an already-authorized local or mapped file. The caller still
 * owns file authorization and the source still owns verification of the bytes it returns.
 */
interface MediaByteSource {
    val size: Long
    /** Up to [length] bytes at [offset]; fewer at end of file. */
    fun read(offset: Long, length: Int): ByteArray

    /** Reads into a caller-owned working buffer. The caller discards it if verification fails. */
    fun readInto(offset: Long, target: ByteArray, start: Int, length: Int): Int {
        require(start >= 0 && length >= 0 && length <= target.size - start)
        val bytes = read(offset, length)
        if (bytes.size > length) throw IOException(tr("inspection.media_byte_source.media_source_exceeded_requested_range",
            "Media source exceeded requested range"))
        bytes.copyInto(target, start)
        return bytes.size
    }
}

/** A review fence also covers callers that lend a buffer to the underlying source. */
internal fun MediaByteSource.withReadFence(checkCurrent: () -> Unit): MediaByteSource {
    val source = this
    return object : MediaByteSource {
        override val size = source.size

        override fun read(offset: Long, length: Int): ByteArray {
            checkCurrent()
            return source.read(offset, length)
        }

        override fun readInto(offset: Long, target: ByteArray, start: Int, length: Int): Int {
            checkCurrent()
            return source.readInto(offset, target, start, length)
        }
    }
}

class FileMediaByteSource(private val file: File) : MediaByteSource {
    override val size: Long get() = file.length()
    override fun read(offset: Long, length: Int): ByteArray = RandomAccessFile(file, "r").use { f ->
        val count = f.readableCount(offset, length)
        ByteArray(count).also { if (count > 0) f.readAt(offset, it, 0, count) }
    }

    override fun readInto(offset: Long, target: ByteArray, start: Int, length: Int): Int {
        require(start >= 0 && length >= 0 && length <= target.size - start)
        return RandomAccessFile(file, "r").use { file ->
            file.readableCount(offset, length).also { count ->
                if (count > 0) file.readAt(offset, target, start, count)
            }
        }
    }

    private fun RandomAccessFile.readableCount(offset: Long, length: Int): Int {
        require(length >= 0)
        val size = this.length()
        return if (offset in 0 until size) minOf(length.toLong(), size - offset).toInt() else 0
    }

    private fun RandomAccessFile.readAt(offset: Long, target: ByteArray, start: Int, count: Int) {
        seek(offset)
        readFully(target, start, count)
    }
}

class ByteArrayMediaByteSource(private val bytes: ByteArray) : MediaByteSource {
    override val size: Long get() = bytes.size.toLong()
    override fun read(offset: Long, length: Int): ByteArray {
        if (offset < 0 || offset >= bytes.size) return ByteArray(0)
        return bytes.copyOfRange(offset.toInt(), minOf(bytes.size.toLong(), offset + length).toInt())
    }

    override fun readInto(offset: Long, target: ByteArray, start: Int, length: Int): Int {
        require(start >= 0 && length >= 0 && length <= target.size - start)
        if (offset !in 0 until size) return 0
        val from = offset.toInt()
        val count = minOf(length, bytes.size - from)
        bytes.copyInto(target, start, from, from + count)
        return count
    }
}

/**
 * One parser invocation's outer read boundary, including format detection,
 * box/element headers, payloads and unsuccessful reads. Never trust a
 * provider's returned length or a mutable source length. A budget breach
 * refuses the observation; it does not allocate a partial attacker request.
 */
internal class BudgetedMediaByteSource(
    private val delegate: MediaByteSource,
    maximum: Long
) : MediaByteSource {
    override val size = delegate.size.also { require(it >= 0) }
    private var remaining = maximum.also { require(it >= 0) }

    override fun read(offset: Long, length: Int): ByteArray {
        val count = admittedCount(offset, length)
        if (count == 0) return ByteArray(0)
        val bytes = delegate.read(offset, count)
        if (bytes.size > count) throw IOException(tr("inspection.media_byte_source.media_source_exceeded_requested_range",
            "Media source exceeded requested range"))
        return bytes
    }

    override fun readInto(offset: Long, target: ByteArray, start: Int, length: Int): Int {
        require(start >= 0 && length >= 0 && length <= target.size - start)
        val count = admittedCount(offset, length)
        if (count == 0) return 0
        return delegate.readInto(offset, target, start, count).also {
            if (it !in 0..count) throw IOException(tr("inspection.media_byte_source.media_source_exceeded_requested_range",
                "Media source exceeded requested range"))
        }
    }

    private fun admittedCount(offset: Long, length: Int): Int {
        if (offset < 0 || length < 0) throw IOException(tr("inspection.media_byte_source.invalid_media_read_range",
            "Invalid media read range"))
        if (offset >= size || length == 0) return 0
        val count = minOf(length.toLong(), size - offset).toInt()
        if (count > remaining) throw IOException(tr("inspection.media_byte_source.media_read_budget_exceeded", "Media read budget exceeded"))
        remaining -= count
        return count
    }
}

/** A single sequential cursor over an exact file size, with bounded reads and inexpensive resume skips. */
internal class MediaByteStream(private val source: MediaByteSource, private val size: Long,
                               private val progress: (Long) -> Unit = {}) : InputStream() {
    init { if (size < 0 || source.size != size) throw IOException(tr("inspection.media_byte_source.the_remote_file_size_changed",
        "The remote file size changed.")) }

    private var position = 0L

    override fun skip(count: Long): Long = count.coerceIn(0, size - position).also { position += it }

    private val singleByte by lazy(LazyThreadSafetyMode.NONE) { ByteArray(1) }

    override fun read(): Int = if (read(singleByte, 0, 1) == -1) -1 else singleByte[0].toInt() and 255

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || length > target.size - offset) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (position == size) {
            if (source.size != size) throw IOException(tr("inspection.media_byte_source.the_remote_file_size_changed",
                "The remote file size changed."))
            return -1
        }
        val count = minOf(size - position, length.toLong(), BLOCK.toLong()).toInt()
        val read = source.readInto(position, target, offset, count)
        if (read !in 1..count) throw IOException(tr("inspection.media_byte_source.the_remote_file_did_not_supply_the",
            "The remote file did not supply the requested bytes."))
        position += read
        progress(position)
        return read
    }

    fun sha256Remaining(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(minOf((size - position).coerceAtLeast(1L), BLOCK.toLong()).toInt())
        while (true) {
            val count = read(buffer)
            if (count < 0) return digest.digest().toHexString()
            digest.update(buffer, 0, count)
        }
    }

    private companion object { const val BLOCK = 1024 * 1024 }
}
