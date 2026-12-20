package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.IOException
import java.security.MessageDigest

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
        object : MediaByteSource {
            override val size = requireNotNull(node.size)
            private val cache = LinkedHashMap<Int, ByteArray>(4, 0.75f, true)
            private var remaining = RemotePathMapper.MAX_SAMPLE_BYTES

            private fun checkAccess() {
                if (!current() || Thread.currentThread().isInterrupted) {
                    cache.clear()
                    throw IOException("Media review expired")
                }
            }

            private fun block(index: Int): ByteArray {
                checkAccess()
                cache[index]?.let { return it }
                val start = index.toLong() * blockSize
                val count = minOf(blockSize.toLong(), size - start).toInt()
                if (count > remaining) throw IOException("Media review read limit reached")
                remaining -= count
                val bytes = ByteArray(count)
                tree.open(node, start, count.toLong()).use { input ->
                    var at = 0
                    while (at < count) {
                        checkAccess()
                        val n = input.read(bytes, at, count - at)
                        if (n !in 1..(count - at)) throw IOException("Short media block")
                        at += n
                    }
                }
                if (!MessageDigest.getInstance("SHA-256").digest(bytes).contentEquals(hashes.getOrNull(index)))
                    throw IOException("Mapped media changed")
                checkAccess()
                if (cache.size >= 4) cache.remove(cache.keys.first())
                cache[index] = bytes
                return bytes
            }

            @Synchronized
            override fun read(offset: Long, length: Int): ByteArray {
                if (offset < 0 || length < 0) throw IOException("Invalid media range")
                if (offset >= size || length == 0) return ByteArray(0)
                val count = minOf(length.toLong(), size - offset).toInt()
                if (count > RemotePathMapper.SNAPSHOT_BYTES) throw IOException("Media range too large")
                try {
                    val result = ByteArray(count)
                    var copied = 0
                    while (copied < count) {
                        val position = offset + copied
                        val source = block((position / blockSize).toInt())
                        val start = (position % blockSize).toInt()
                        val take = minOf(count - copied, source.size - start)
                        source.copyInto(result, copied, start, start + take)
                        copied += take
                    }
                    checkAccess()
                    return result
                } catch (denied: SecurityException) {
                    throw IOException("Mapped media unavailable", denied)
                }
            }
        }
}
