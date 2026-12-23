package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Sends a large file under a private name its caller alone uses, in ranges where the server accepts them, so an
 * interrupted one can continue after its bytes there are compared. A server that ignores a range could replace the
 * file with whatever it is sent, so the first range is small and the resulting size is checked after every one.
 */
internal class WebDavRangedUpload(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val current: () -> Boolean
) {
    /** False once this server refused, failed or ignored a first range. */
    private var supported = true

    fun suits(size: Long) = supported && size >= FROM

    /** Compares the [held] bytes at [path] with the start of [input], which is left just after them. */
    fun matches(path: List<String>, input: InputStream, held: Long): Boolean =
        server.digest(place, path, held, current) == digest(input, held)

    /**
     * Continues at [held], already compared by [matches], or creates the file when that is null. [proven] says that
     * an earlier range of this file worked, and [onProven] is called when the first one does. False when the file
     * has to be sent whole instead.
     */
    fun send(path: List<String>, input: InputStream, size: Long, held: Long?, proven: Boolean,
             onProven: () -> Unit, progress: (Long) -> Unit): Boolean {
        var works = proven
        if (held == null && !server.put(place, path, input, FIRST, progress, current))
            throw IOException("The server did not accept the upload.")
        var at = held ?: FIRST
        while (at < size) {
            active()
            val length = minOf(size - at, if (works) RANGE else PROBE)
            val start = at
            val accepted = try {
                server.append(place, path, input, at, length, size, { progress(start + it) }, current)
            } catch (error: IOException) {
                // Some servers fail or hang up on a range. Before one has worked, send the whole file instead.
                if (works || error is WebDavDelivery.SignInRefused) throw error
                active()
                false
            }
            // After one has worked, an error is not a reason to give up the bytes already there.
            if (!accepted && works) throw IOException("The server did not accept the upload.")
            if (!accepted || server.size(place, path, current) != at + length) {
                supported = false
                return false
            }
            at += length
            if (!works) { works = true; onProven() }
        }
        return true
    }

    private fun digest(input: InputStream, length: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            active()
            val count = input.read(block, 0, minOf(left, block.size.toLong()).toInt())
            if (count <= 0) throw IOException("The file on this device changed")
            digest.update(block, 0, count)
            left -= count
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun active() { if (!current()) throw IOException("Upload paused") }

    companion object {
        /** Sent whole, because a server can drop everything of an interrupted new file. */
        const val FIRST = 1L shl 20
        const val PROBE = 64L * 1024
        const val RANGE = 64L shl 20
        const val FROM = 4L shl 20
    }
}
