package io.github.gamesbyian.chunks.engine

/** Random access to one file image, in memory or behind a pinned descriptor, so large files need not be held whole. */
internal abstract class PieceBytes(val size: Int) {
    /** Fills all of [length] or throws. */
    abstract fun read(offset: Int, into: ByteArray, at: Int, length: Int)

    /** [block] is reused between calls. */
    fun chunks(from: Int, to: Int, block: ByteArray, use: (offset: Int, length: Int) -> Unit) {
        var offset = from
        while (offset < to) {
            val length = minOf(block.size, to - offset)
            read(offset, block, 0, length)
            use(offset, length)
            offset += length
        }
    }

    fun update(digest: java.security.MessageDigest, from: Int, to: Int, block: ByteArray) =
        chunks(from, to, block) { _, length -> digest.update(block, 0, length) }

    fun sha256(cancelled: () -> Boolean): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val block = ByteArray(BLOCK)
        chunks(0, size, block) { _, length ->
            check(!cancelled())
            digest.update(block, 0, length)
        }
        return digest.digest().toHexString()
    }

    class Memory(private val bytes: ByteArray) : PieceBytes(bytes.size) {
        override fun read(offset: Int, into: ByteArray, at: Int, length: Int) {
            bytes.copyInto(into, at, offset, offset + length)
        }
    }

    companion object {
        const val BLOCK = 64 * 1024
        val EMPTY: PieceBytes = Memory(ByteArray(0))
    }
}
