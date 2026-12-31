package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.io.InputStream
import io.github.gamesbyian.chunks.l10n.tr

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
        /** The file has to be started again, in pieces if [suits] still says so. */
        NO
    }

    fun suits(size: Long) = supported && size >= WebDavRangedUpload.FROM

    /** Whether the server still keeps pieces of the private file at [path]. */
    fun holds(path: List<String>): Boolean = area?.let { server.holdsPieces(it, folder(path), current) } == true

    /**
     * Creates the file at [path], whose name is private to the caller. [begun] says that an earlier run asked for
     * its folder of pieces. [onOpen] is called with true before this one asks and with false when the server refuses,
     * and [onJoin] the same way around asking it to join them.
     */
    fun send(path: List<String>, input: InputStream, size: Long, begun: Boolean, onOpen: (Boolean) -> Unit, onJoin: (Boolean) -> Unit,
             progress: (Long) -> Unit): Sent {
        val area = requireNotNull(area)
        val folder = folder(path)
        // Joined after all, although the answer never arrived. Otherwise its pieces are still there or have expired.
        if (begun && server.size(place, path, current) == size) {
            drop(path)
            return Sent.CONTINUED
        }
        val kept = begun && holds(path)
        if (!kept) {
            onOpen(true)
            val status = server.openPieces(area, folder, place, path, current)
            // The account's files just answered, so an upload area with an error of its own is not merely busy.
            if (WebDavDelivery.refused(status) || status in 300..399 || status == 500) {
                supported = false
                onOpen(false)
                return Sent.NO
            }
            // It may have been opened all the same. The next run looks.
            if (status != 201) throw IOException(tr("storage.web_dav_piece_upload.the_server_did_not_open_the_upload",
                "The server did not open the upload ({status}).",
                status))
        }
        val held = if (!kept) emptyMap() else try {
            held(area, folder)
        } catch (error: WebDavDelivery.Unlisted) {
            // The folder is there but its pieces may be lost to the server. Asking for ever would not bring them back.
            if (error.status != 500) throw error
            active()
            try { held(area, folder) } catch (again: WebDavDelivery.Unlisted) {
                if (again.status != 500) throw again
                return Sent.NO
            }
        }
        val each = pieceSize(size)
        val prefixBuffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(64 * 1024) }
        var continued = false
        var sent = false
        var at = 0L
        while (at < size) {
            active()
            val length = minOf(size - at, each)
            val number = at / each + 1
            val name = number.toString().padStart(5, '0')
            val old = held[number]
            if (old != null && old.size == length) {
                readPrefix(input, length, prefixBuffer)
                continued = true
            } else {
                // An interrupted piece is sent again from its start.
                if (old != null && old.name == name && !server.delete(area, listOf(folder, name), current))
                    throw IOException(tr("storage.web_dav_piece_upload.an_unfinished_piece_could_not_be_removed",
                        "An unfinished piece could not be removed."))
                val start = at
                val status = server.putPiece(area, folder, name, place, path, input, length, size, { progress(start + it) }, current)
                if (status != 201 && status != 204) {
                    // The server may have forgotten a kept upload, or take no pieces at all. Once it has taken one
                    // just now, starting again could go on without end.
                    val none = held.isEmpty() && (status in 300..399 || status == 500)
                    if (sent || !none && !WebDavDelivery.refused(status) ||
                        // This very piece can have arrived since the folder was listed.
                        kept && status == 412 && held(area, folder).keys.any { it !in held })
                        throw IOException(tr("common.the_server_did_not_accept_the_upload",
                            "The server did not accept the upload ({status}).",
                            status))
                    if (held.isEmpty()) supported = false
                    return Sent.NO
                }
                sent = true
            }
            at += length
            progress(at)
        }
        active()
        onJoin(true)
        val status = server.joinPieces(area, folder, place, path, size, current)
        if (status != 201 && status != 204) {
            // Joining needs room for a second copy, and can fail each time where a whole upload would not.
            val fails = status == 500 || status == 507
            if (fails) onJoin(false)
            if (!WebDavDelivery.refused(status) && (sent || !fails)) throw IOException(tr("storage.web_dav_piece_upload.the_server_did_not_join_the_upload",
                "The server did not join the upload ({status}).",
                status))
            // An earlier request, whose answer was lost, may have joined them in the meantime.
            if (server.size(place, path, current) == size) {
                drop(path)
                return Sent.CONTINUED
            }
            onJoin(false)
            if (!continued || fails) supported = false
            return Sent.NO
        }
        return if (continued) Sent.CONTINUED else Sent.WHOLE
    }

    /** By number: some servers list a piece without the zeros it was sent with. */
    private fun held(area: WebDavPlace, folder: String): Map<Long, WebDavDelivery.Listed> {
        val found = server.list(area, listOf(folder), MAX_PIECES + 10, current)
        if (found.truncated) throw IOException(tr("storage.web_dav_piece_upload.the_unfinished_upload_could_not_be_read",
            "The unfinished upload could not be read."))
        return found.rows.mapNotNull { row -> row.name.toLongOrNull()?.let { it to row } }.toMap()
    }

    /** Removes the pieces kept for the private file at [path], which only this upload can have made. True if any were. */
    fun drop(path: List<String>): Boolean {
        if (!holds(path)) return false
        if (!server.delete(requireNotNull(area), listOf(folder(path)), current))
            throw IOException(tr("common.an_unfinished_upload_could_not_be_removed", "An unfinished upload could not be removed."))
        return true
    }

    /** Consume retained piece bytes through the source digest stream. */
    private fun readPrefix(input: InputStream, length: Long, block: ByteArray) {
        var left = length
        while (left > 0) {
            active()
            val count = input.read(block, 0, minOf(left, block.size.toLong()).toInt())
            if (count <= 0) throw IOException(tr("common.the_file_on_this_device_changed", "The file on this device changed"))
            left -= count
        }
    }

    private fun folder(path: List<String>) = path.last().trimStart('.').substringBeforeLast('.')

    private fun active() { if (!current()) throw IOException(tr("common.upload_paused", "Upload paused")) }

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
