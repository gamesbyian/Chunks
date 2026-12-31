package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.IOException
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** In-memory witnesses recorded during the covering-piece check, never from a sampled mapping. */
internal class MappedMediaRanges {
    private val hashes = ArrayList<ByteArray>()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var filled = 0
    private val blockSize = 256 * 1024

    fun append(bytes: ByteArray, count: Int, last: Boolean) {
        var offset = 0
        while (offset < count) {
            val take = minOf(blockSize - filled, count - offset)
            digest.update(bytes, offset, take)
            offset += take
            filled += take
            if (filled == blockSize || last && offset == count) {
                hashes += digest.digest()
                filled = 0
            }
        }
    }

    fun open(tree: MappedTree, node: MappedTree.Node, current: () -> Boolean): MediaByteSource =
        VerifiedMediaReader(requireNotNull(node.size), 0, requireNotNull(node.size), blockSize, current) {
            index, start, count, check ->
            val bytes = ByteArray(count)
            tree.open(node, start, count.toLong()).use { input ->
                var at = 0
                while (at < count) {
                    check()
                    val n = input.read(bytes, at, count - at)
                    if (n !in 1..(count - at)) throw IOException(tr("mapped_media_ranges.short_media_block", "Short media block"))
                    at += n
                }
            }
            if (!MessageDigest.getInstance("SHA-256").digest(bytes).contentEquals(hashes.getOrNull(index)))
                throw IOException(tr("mapped_media_ranges.mapped_media_changed", "Mapped media changed"))
            bytes
        }
}

/** File-relative reads backed by whole authenticated blocks. Never return a sibling's bytes. */
internal class VerifiedMediaReader(
    override val size: Long,
    private val origin: Long,
    private val total: Long,
    private val blockSize: Int,
    private val current: () -> Boolean,
    /** A review reads a bounded amount. A receiving app reads as much of its one granted file as it asks for. */
    private var remaining: Long = RemotePathMapper.MAX_SAMPLE_BYTES,
    private val load: (index: Int, start: Long, count: Int, check: () -> Unit) -> ByteArray
) : MediaByteSource {
    private val cache = LinkedHashMap<Int, ByteArray>(4, 0.75f, true)
    private val capacity = (RemotePathMapper.SNAPSHOT_BYTES / blockSize).coerceIn(1, 4)

    private fun checkAccess() {
        if (!current() || Thread.currentThread().isInterrupted) {
            cache.clear()
            throw IOException(tr("common.media_review_expired", "Media review expired"))
        }
    }

    private fun block(index: Int): ByteArray {
        checkAccess()
        cache[index]?.let { return it }
        val start = index.toLong() * blockSize
        val count = minOf(blockSize.toLong(), total - start).toInt()
        if (count > remaining) throw IOException(tr("mapped_media_ranges.media_review_read_limit_reached",
            "Media review read limit reached"))
        remaining -= count
        // Make room first, so a large block is never held twice.
        if (cache.size >= capacity) cache.remove(cache.keys.first())
        val bytes = load(index, start, count, ::checkAccess)
        if (bytes.size != count) throw IOException(tr("mapped_media_ranges.incomplete_media_block", "Incomplete media block"))
        checkAccess()
        cache[index] = bytes
        return bytes
    }

    @Synchronized
    override fun read(offset: Long, length: Int): ByteArray {
        val count = readableCount(offset, length)
        return ByteArray(count).also { if (count > 0) readVerified(offset, it, 0, count) }
    }

    @Synchronized
    override fun readInto(offset: Long, target: ByteArray, start: Int, length: Int): Int {
        require(start >= 0 && length >= 0 && length <= target.size - start)
        val count = readableCount(offset, length)
        if (count > 0) readVerified(offset, target, start, count)
        return count
    }

    private fun readableCount(offset: Long, length: Int): Int {
        if (offset < 0 || length < 0) throw IOException(tr("mapped_media_ranges.invalid_media_range", "Invalid media range"))
        if (offset >= size || length == 0) return 0
        val count = minOf(length.toLong(), size - offset).toInt()
        if (count > RemotePathMapper.SNAPSHOT_BYTES) throw IOException(tr("mapped_media_ranges.media_range_too_large",
            "Media range too large"))
        return count
    }

    private fun readVerified(offset: Long, target: ByteArray, destination: Int, count: Int) {
        try {
            var copied = 0
            while (copied < count) {
                val position = origin + offset + copied
                val source = block((position / blockSize).toInt())
                val start = (position % blockSize).toInt()
                val take = minOf(count - copied, source.size - start)
                source.copyInto(target, destination + copied, start, start + take)
                copied += take
            }
            checkAccess()
        } catch (denied: SecurityException) {
            throw IOException(tr("mapped_media_ranges.mapped_media_unavailable", "Mapped media unavailable"), denied)
        }
    }
}
