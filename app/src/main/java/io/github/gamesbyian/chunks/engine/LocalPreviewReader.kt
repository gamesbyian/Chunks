package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import java.security.MessageDigest

/**
 * F09.02: one exact transfer's piece layout for a seek-driven preview of one wanted file. Each piece hash comes
 * from the metainfo, so bytes are served only after this reader hashes the whole piece itself.
 */
internal class LocalPreviewSource(
    val token: String,
    val file: LocalTransferFile,
    val total: Long,
    val pieceLength: Int,
    val pieceCount: Int,
    val spans: List<LocalArchivePiecePlan.Span>,
    val sha1: (Int) -> String?,
    val place: String = "",
    val definition: TorrentV2Definition? = null
) {
    private val span = spans.single { it.file.index == file.index }

    private val payloadIndex = spans.filter { it.file.index >= 0 }.indexOf(span)

    fun matches(piece: Int, bytes: ByteArray): Boolean {
        val full = definition ?: return sha1HexMatches(piece, bytes)
        val offset = pieceStartInFile(piece)
        if (offset < 0 || offset % pieceLength != 0L) return false
        val proof = full.piece(payloadIndex, offset / pieceLength) ?: return false
        // Virtual trailing padding participates only in the hybrid v1 digest.
        // TorrentV2Piece reconstructs it from the original definition.
        if (proof.offsetInFile != offset || proof.length > bytes.size) return false
        return proof.matchesBlocks { start, block, count -> bytes.copyInto(block, 0, start, start + count) }
    }

    private fun sha1HexMatches(piece: Int, bytes: ByteArray) = LocalPreviewReader.sha1Hex(bytes) == sha1(piece)

    /** The pieces holding bytes [offset, offset + length) of [file]; null for an invalid range. */
    fun pieces(offset: Long, length: Long): IntRange? {
        if (offset < 0 || length <= 0 || offset >= file.sizeBytes || length > file.sizeBytes - offset) return null
        val start = span.offset + offset
        return (start / pieceLength).toInt()..((start + length - 1) / pieceLength).toInt()
    }

    /** Every piece of [file]. */
    val filePieces: IntRange? get() = if (file.sizeBytes <= 0) null else pieces(0, file.sizeBytes)

    /**
     * True when part of [piece] lies in a skipped file. libtorrent keeps a skipped file's bytes in its own part file,
     * whose slot table is written only on a flush, so such a piece cannot be rebuilt and checked here.
     */
    fun sharesSkippedFile(piece: Int): Boolean {
        if (piece !in 0 until pieceCount) return false
        val start = piece.toLong() * pieceLength
        val end = minOf(start + pieceLength, total)
        return spans.any { s -> !s.file.wanted && maxOf(start, s.offset) < minOf(end, s.offset + s.file.sizeBytes) }
    }

    /** The file slices making up one whole piece, or null when part of it lies in a skipped file. */
    fun slices(piece: Int): List<LocalArchivePiecePlan.Slice>? {
        if (piece !in 0 until pieceCount) return null
        val start = piece.toLong() * pieceLength
        val end = minOf(start + pieceLength, total)
        val out = ArrayList<LocalArchivePiecePlan.Slice>()
        var covered = 0L
        for (s in spans) {
            val from = maxOf(start, s.offset)
            val until = minOf(end, s.offset + s.file.sizeBytes)
            if (until <= from) continue
            if (!s.file.wanted) return null
            out += LocalArchivePiecePlan.Slice(s.file, from - s.offset, (until - from).toInt())
            covered += until - from
        }
        return out.takeIf { covered == end - start }
    }

    fun pieceStartInFile(piece: Int): Long = piece.toLong() * pieceLength - span.offset

    companion object {
        /** A layout is usable only when its spans tile the whole transfer exactly. */
        fun valid(total: Long, pieceLength: Int, pieceCount: Int, spans: List<LocalArchivePiecePlan.Span>): Boolean {
            if (total <= 0 || pieceLength <= 0 || pieceLength > MAX_PIECE_BYTES || pieceCount <= 0 ||
                (total - 1) / pieceLength + 1 != pieceCount.toLong()) return false
            var cursor = 0L
            for (s in spans) {
                if (s.offset != cursor || s.file.sizeBytes < 0) return false
                cursor += s.file.sizeBytes
            }
            return cursor == total
        }

        const val MAX_PIECE_BYTES = 16 * 1024 * 1024
    }
}

/**
 * F09.02 seek-driven preview of one wanted file of a running Local transfer. A read asks the engine to hurry only
 * the missing pieces under and just after the read position. It waits a bounded time, then returns bytes only from
 * whole pieces matching the original metainfo. Otherwise it says the data is buffering or unavailable, never
 * unverified bytes. It never changes file priorities, never starts a stopped transfer and never asks for pieces of a
 * skipped file. [close] releases the engine's preview demand so normal piece order resumes.
 */
internal class LocalPreviewReader(
    private val port: Port,
    private val open: (LocalTransferFile) -> MediaByteSource?,
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val clock: () -> Long = System::currentTimeMillis
) : AutoCloseable {
    interface Port {
        /** The exact layout while the transfer is running with this file wanted, or null. */
        fun source(): LocalPreviewSource?
        /** Hurry [needed] then [ahead] (missing pieces only); returns the pieces of [needed] still missing, or null. */
        fun demand(token: String, needed: List<Int>, ahead: List<Int>): Set<Int>?
        fun release()
    }

    sealed interface Read {
        class Bytes(val bytes: ByteArray) : Read
        /** The bytes at this position are not downloaded and verified yet. */
        data class Buffering(val missingPieces: Int) : Read
        data class Unavailable(val reason: String) : Read
    }

    private val cache = LinkedHashMap<Int, ByteArray>()
    private val readers = HashMap<Int, MediaByteSource>()
    private val shut = java.util.concurrent.atomic.AtomicBoolean(false)
    private val closed get() = shut.get()

    @Synchronized
    fun read(offset: Long, length: Int, waitMs: Long, cancelled: () -> Boolean = { false }): Read {
        if (closed) return Read.Unavailable("The preview was closed.")
        if (length !in 1..MAX_READ_BYTES) return Read.Unavailable("Invalid read length.")
        val source = port.source() ?: return Read.Unavailable(UNAVAILABLE)
        if (offset >= source.file.sizeBytes) return Read.Bytes(ByteArray(0))
        val wanted = minOf(length.toLong(), source.file.sizeBytes - offset)
        val range = source.pieces(offset, wanted) ?: return Read.Unavailable("Invalid read range.")
        // Say so at once rather than wait: these bytes can be checked only once the neighbouring file is selected.
        if (range.any(source::sharesSkippedFile)) return Read.Unavailable(SHARED_WITH_SKIPPED)
        val filePieces = source.filePieces ?: return Read.Unavailable(UNAVAILABLE)
        val aheadEnd = minOf(filePieces.last, range.last + maxOf(1, READ_AHEAD_BYTES / source.pieceLength))
        val ahead = ((range.last + 1)..aheadEnd).toList()
        val deadline = clock() + waitMs
        while (true) {
            if (cancelled() || closed) return Read.Unavailable("The preview was closed.")
            val missing = port.demand(source.token, range.toList(), ahead) ?: return Read.Unavailable(UNAVAILABLE)
            if (missing.isNotEmpty()) {
                if (clock() >= deadline) return Read.Buffering(missing.size)
                sleep(POLL_MS); continue
            }
            // libtorrent may mark a piece verified before its write reaches the file: a mismatch is retried
            // within the same wait, and never served.
            val out = assemble(source, range, offset, wanted)
            if (out != null) {
                if (cancelled() || closed || port.source()?.token != source.token) return Read.Unavailable(UNAVAILABLE)
                return Read.Bytes(out)
            }
            if (clock() >= deadline) return Read.Unavailable("Part of this file could not be verified against the torrent.")
            sleep(POLL_MS)
        }
    }

    private fun assemble(source: LocalPreviewSource, range: IntRange, offset: Long, wanted: Long): ByteArray? {
        val out = ByteArray(wanted.toInt())
        for (piece in range) {
            val bytes = verifiedPiece(source, piece) ?: return null
            val pieceStart = source.pieceStartInFile(piece)
            val from = maxOf(offset, pieceStart)
            val until = minOf(offset + wanted, pieceStart + bytes.size)
            // A boundary piece also holds bytes of the neighbouring files: copy only this file's part.
            System.arraycopy(bytes, (from - pieceStart).toInt(), out, (from - offset).toInt(), (until - from).toInt())
        }
        return out
    }

    private fun verifiedPiece(source: LocalPreviewSource, piece: Int): ByteArray? {
        cache[piece]?.let { return it }
        val slices = source.slices(piece) ?: return null
        val bytes = ByteArray(slices.sumOf { it.length })
        var at = 0
        for (slice in slices) {
            if (slice.file.index < 0) { at += slice.length; continue } // pad file: zeros, already in place
            val reader = readers[slice.file.index] ?: (open(slice.file) ?: return null).also { readers[slice.file.index] = it }
            var done = 0
            while (done < slice.length) {
                val chunk = reader.read(slice.offset + done, minOf(CHUNK_BYTES, slice.length - done))
                if (chunk.isEmpty()) return null
                chunk.copyInto(bytes, at + done)
                done += chunk.size
            }
            at += slice.length
        }
        if (!source.matches(piece, bytes)) return null
        cache[piece] = bytes
        while (cache.size > CACHED_PIECES) cache.remove(cache.keys.first())
        return bytes
    }

    /** Safe from any thread: a read waiting for pieces stops at its next poll. */
    override fun close() {
        if (!shut.compareAndSet(false, true)) return
        port.release()
        synchronized(this) { cache.clear(); readers.clear() }
    }

    companion object {
        const val MAX_READ_BYTES = 1024 * 1024
        const val READ_AHEAD_BYTES = 4 * 1024 * 1024
        const val POLL_MS = 100L
        private const val CHUNK_BYTES = 256 * 1024
        private const val CACHED_PIECES = 2
        const val UNAVAILABLE = "Preview is available only while this transfer runs with this file selected."
        const val SHARED_WITH_SKIPPED = "This part of the file shares a piece with a file you skipped, so Chunks " +
            "cannot check it. Select the neighbouring file to preview this part."

        fun sha1Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** The production [LocalPreviewReader.Port] over one engine, transfer and file; one engine preview id per reader. */
internal class EngineLocalPreviewPort(
    private val engine: LocalTorrentEngine,
    private val infoHash: String,
    private val fileIndex: Int,
    private var binding: LocalPreviewSource? = null
) : LocalPreviewReader.Port {
    private var id: Long? = null
    private var token: String? = null
    private var released = false

    @Synchronized
    override fun source(): LocalPreviewSource? {
        if (released) return null
        val fresh = engine.previewSource(infoHash, fileIndex, binding) ?: return null
        if (binding == null) binding = fresh
        return fresh
    }

    @Synchronized
    override fun demand(token: String, needed: List<Int>, ahead: List<Int>): Set<Int>? {
        if (released) return null
        val owned = id ?: (engine.openPreview(infoHash, token, binding ?: return null) ?: return null).also { id = it; this.token = token }
        if (this.token != token) return null
        return engine.previewDemand(owned, needed, ahead)
    }

    @Synchronized
    override fun release() {
        released = true
        id?.let(engine::releasePreview)
        id = null
    }
}
