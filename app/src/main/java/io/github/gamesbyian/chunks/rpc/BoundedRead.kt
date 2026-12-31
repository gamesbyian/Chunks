package io.github.gamesbyian.chunks.rpc

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Reads at most [limit] bytes, stopping early at end of stream: the same contract as
 * `InputStream.readNBytes(int)`, which Android provides only from API 33. Chunks
 * supports API 29 without core-library desugaring, where that call throws
 * NoSuchMethodError (an Error that ordinary `catch (Exception)` handlers miss).
 * Callers pass `max + 1` and reject an over-long result, exactly as before.
 */
internal fun InputStream.readAtMost(limit: Int, checkActive: () -> Unit = {}): ByteArray {
    require(limit >= 0) { tr("rpc.bounded_read.negative_read_limit", "Negative read limit") }
    val out = ByteArrayOutputStream(minOf(limit, 8192))
    val buffer = ByteArray(minOf(limit, 8192).coerceAtLeast(1))
    var remaining = limit
    while (remaining > 0) {
        checkActive()
        val read = read(buffer, 0, minOf(buffer.size, remaining))
        if (read < 0) break
        if (read == 0) throw IOException(tr("rpc.bounded_read.input_stream_made_no_progress", "Input stream made no progress"))
        out.write(buffer, 0, read)
        remaining -= read
    }
    checkActive()
    return out.toByteArray()
}


internal class TorrentDefinitionTooLarge : IOException(tr("rpc.bounded_read.torrent_metadata_exceeds_the_byte_limit",
    "Torrent metadata exceeds the byte limit"))

/** Retain the exact bytes for metainfo review. Reject overflow without accepting a prefix as a complete file. */
internal fun InputStream.readTorrentDefinition(
    maxBytes: Int = TorrentMetainfoReader.MAX_BYTES, checkActive: () -> Unit = {}
): ByteArray {
    val output = ByteArrayOutputStream(minOf(maxBytes, 4096))
    val buffer = ByteArray(minOf(maxBytes, 16_383) + 1)
    var emptyReads = 0
    while (true) {
        checkActive()
        val remaining = maxBytes - output.size()
        val count = read(buffer, 0, minOf(remaining, buffer.size - 1) + 1)
        if (count == -1) {
            checkActive()
            return output.toByteArray()
        }
        if (count == 0) {
            if (++emptyReads > 16) throw IOException(tr("rpc.bounded_read.the_source_returned_no_torrent_bytes",
                "The source returned no torrent bytes"))
            continue
        }
        if (count > remaining) throw TorrentDefinitionTooLarge()
        emptyReads = 0
        output.write(buffer, 0, count)
    }
}
