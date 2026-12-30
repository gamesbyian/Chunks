package io.github.gamesbyian.chunks

import java.io.InputStream

/** A verified, concatenated output. Member views borrow the underlying stream in manifest order. */
internal class LocalArchiveMemberStream(private val bytes: InputStream) {
    private val discardBuffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(64 * 1024) }

    fun discard(size: Long, cancelled: () -> Boolean): Boolean {
        var left = size
        while (left > 0) {
            if (cancelled()) return false
            val buffer = discardBuffer
            val count = bytes.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (count <= 0 || count > left) return false
            left -= count
        }
        return true
    }

    fun member(size: Long): Member = Member(size)

    /** Closing a member leaves the stage open for its siblings. */
    inner class Member(private var left: Long) : InputStream() {
        override fun read(): Int {
            if (left == 0L) return -1
            return bytes.read().also { if (it >= 0) left-- }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (left == 0L) return -1
            return bytes.read(buffer, offset, minOf(left, length.toLong()).toInt()).also {
                if (it > 0) left -= it
            }
        }

        fun finish(cancelled: () -> Boolean): Boolean = discard(left, cancelled).also { if (it) left = 0L }
    }
}
