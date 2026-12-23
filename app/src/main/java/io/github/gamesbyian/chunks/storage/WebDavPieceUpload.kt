package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.io.InputStream

/**
 * Sends a large file to Nextcloud or ownCloud in pieces, so an interrupted one can continue. The server keeps the
 * pieces apart from the account's files and joins them into the caller's private file. It never returns a piece, so
 * only the size of an earlier one can be checked here, and a continued file has to be compared after it is joined.
 */
internal class WebDavPieceUpload(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val current: () -> Boolean
) {
    private val area = place.uploadArea()
    /** False once this server refused or failed a first piece. */
    private var supported = area != null

    enum class Sent {
        /** The file is there, and every byte was sent just now. */
        WHOLE,
        /** The file is there, and an earlier run sent some of it. */
        CONTINUED,
        /** The file has to be sent another way. */
        NO
    }

    fun suits(size: Long) = supported && size >= WebDavRangedUpload.FROM

    /**
     * Creates the file at [path], whose name is private to the caller. [proven] says that an earlier run already sent
     * a piece of it, and [onProven] is called when the first one has arrived.
     */
    fun send(path: List<String>, input: InputStream, size: Long, proven: Boolean, onProven: () -> Unit,
             progress: (Long) -> Unit): Sent {
        val area = requireNotNull(area)
        val folder = folder(path)
        // Joined after all, although the answer never arrived. Otherwise its pieces are still there or have expired.
        if (proven && server.size(place, path, current) == size) {
            drop(path)
            return Sent.CONTINUED
        }
        val opened = proven && server.entry(area, listOf(folder), current) == WebDavDelivery.Entry.FOLDER
        if (!opened && !unless(proven) { server.openPieces(area, folder, place, path, current) }) return Sent.NO
        val held = if (!opened) emptyMap() else server.list(area, listOf(folder), MAX_PIECES + 10, current).let { found ->
            if (found.truncated) throw IOException("The unfinished upload could not be read.")
            found.rows.associate { it.name to it.size }
        }
        val each = pieceSize(size)
        var continued = false
        var works = proven
        var at = 0L
        while (at < size) {
            active()
            val length = minOf(size - at, each)
            val name = "%05d".format(java.util.Locale.ROOT, at / each + 1)
            if (held[name] == length) {
                skip(input, length)
                continued = true
            } else {
                // An interrupted piece is sent again from its start.
                if (name in held && !server.delete(area, listOf(folder, name), current))
                    throw IOException("An unfinished piece could not be removed.")
                val start = at
                if (!unless(works) { server.putPiece(area, folder, name, place, path, input, length, size,
                        { progress(start + it) }, current) }) return Sent.NO
                if (!works) { works = true; onProven() }
            }
            at += length
            progress(at)
        }
        active()
        when (val status = server.joinPieces(area, folder, place, path, size, current)) {
            201, 204 -> Unit
            // The pieces do not add up or cannot be joined here, which sending them again would not change.
            400, 405, 501 -> { supported = false; return Sent.NO }
            else -> throw IOException("The server did not join the upload ($status).")
        }
        return if (continued) Sent.CONTINUED else Sent.WHOLE
    }

    /** Removes the pieces kept for the private file at [path], which only this upload can have made. */
    fun drop(path: List<String>) {
        val area = area ?: return
        val folder = listOf(folder(path))
        if (server.entry(area, folder, current) == WebDavDelivery.Entry.FOLDER && !server.delete(area, folder, current))
            throw IOException("An unfinished upload could not be removed.")
    }

    /** Before a piece has worked, any failure only means that this server takes files another way. */
    private fun unless(works: Boolean, step: () -> Boolean): Boolean {
        val done = try { step() } catch (error: Exception) {
            if (works || error is WebDavDelivery.SignInRefused || error !is IOException && error !is SftpFolderDelivery.Conflict) throw error
            active()
            false
        }
        if (!done && works) throw IOException("The server did not accept the upload.")
        if (!done) supported = false
        return done
    }

    private fun skip(input: InputStream, length: Long) {
        val block = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            active()
            val count = input.read(block, 0, minOf(left, block.size.toLong()).toInt())
            if (count <= 0) throw IOException("The file on this device changed")
            left -= count
        }
    }

    private fun folder(path: List<String>) = path.last().trimStart('.').substringBeforeLast('.')

    private fun active() { if (!current()) throw IOException("Upload paused") }

    companion object {
        const val PIECE = 10L shl 20
        private const val MAX_PIECES = 2_000

        /** The same for every run of one file, and few enough pieces to list in one answer. */
        fun pieceSize(size: Long): Long {
            val mebibyte = 1L shl 20
            return maxOf(PIECE, (size + MAX_PIECES * mebibyte - 1) / (MAX_PIECES * mebibyte) * mebibyte)
        }
    }
}
