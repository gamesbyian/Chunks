package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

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

    private val payloadIndex = if (definition == null) -1 else
        spans.asSequence().takeWhile { it != span }.count { it.file.index >= 0 }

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

    /** The same check as [matches] for a piece read in parts: feed its bytes in order, then ask. Null without a proof. */
    fun sum(piece: Int): Pair<(ByteArray, Int) -> Unit, () -> Boolean>? {
        val full = definition ?: return MessageDigest.getInstance("SHA-1").let { sha ->
            Pair({ bytes, count -> sha.update(bytes, 0, count) }, { sha.digest().toHexString() == sha1(piece) })
        }
        val offset = pieceStartInFile(piece)
        if (offset < 0 || offset % pieceLength != 0L) return null
        val sum = full.piece(payloadIndex, offset / pieceLength)?.takeIf { it.offsetInFile == offset }?.sum() ?: return null
        return Pair({ bytes, count -> sum.update(bytes, 0, count) }, sum::matches)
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
        forPieceSpans(piece) { current, _, _ -> if (!current.file.wanted) return true }
        return false
    }

    /** The file slices making up one whole piece, or null when part of it lies in a skipped file. */
    fun slices(piece: Int): List<LocalArchivePiecePlan.Slice>? {
        if (piece !in 0 until pieceCount) return null
        val out = ArrayList<LocalArchivePiecePlan.Slice>()
        var covered = 0
        forPieceSpans(piece) { current, offset, length ->
            if (!current.file.wanted) return null
            out += LocalArchivePiecePlan.Slice(current.file, offset, length)
            covered += length
        }
        return out.takeIf { covered.toLong() == minOf(pieceLength.toLong(), total - piece.toLong() * pieceLength) }
    }

    /** Preview seeks out of order. Find the first overlapping span without scanning preceding files. */
    private inline fun forPieceSpans(piece: Int, visit: (LocalArchivePiecePlan.Span, Long, Int) -> Unit) {
        val start = piece.toLong() * pieceLength
        val end = start + minOf(pieceLength.toLong(), total - start)
        var low = 0
        var high = spans.size
        while (low < high) {
            val middle = low + (high - low) / 2
            val current = spans[middle]
            if (current.offset + current.file.sizeBytes <= start) low = middle + 1 else high = middle
        }
        for (index in low until spans.size) {
            val current = spans[index]
            if (current.offset >= end) return
            val from = maxOf(start, current.offset)
            val until = minOf(end, current.offset + current.file.sizeBytes)
            if (until > from) visit(current, from - current.offset, (until - from).toInt())
        }
    }

    fun pieceStartInFile(piece: Int): Long = piece.toLong() * pieceLength - span.offset

    companion object {
        /** A layout is usable only when its spans tile the whole transfer exactly. */
        fun valid(total: Long, pieceLength: Int, pieceCount: Int, spans: List<LocalArchivePiecePlan.Span>): Boolean {
            if (total <= 0 || pieceLength <= 0 || pieceLength > MAX_PIECE_BYTES || pieceCount <= 0 ||
                (total - 1) / pieceLength + 1 != pieceCount.toLong()) return false
            var cursor = 0L
            for (s in spans) {
                if (s.offset != cursor || s.file.sizeBytes !in 0L..(total - cursor)) return false
                cursor += s.file.sizeBytes
            }
            return cursor == total
        }

        /** Beyond any piece size in use; one piece must be read through before any byte of it can be shown. */
        const val MAX_PIECE_BYTES = 256 * 1024 * 1024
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
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** A larger piece is never held whole. It is read through once, then each block read again must equal what that saw. */
    private val heldPieceBytes: Int = 16 * 1024 * 1024,
    private val blockBytes: Int = 1024 * 1024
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
    private val proven = LinkedHashMap<Int, List<ByteArray>>()
    private val blocks = LinkedHashMap<Pair<Int, Int>, ByteArray>()
    private val readers = HashMap<Int, MediaByteSource>()
    private val shut = java.util.concurrent.atomic.AtomicBoolean(false)
    private val closed get() = shut.get()

    @Synchronized
    fun read(offset: Long, length: Int, waitMs: Long, cancelled: () -> Boolean = { false }): Read {
        if (closed) return Read.Unavailable(tr("engine.local_preview_reader.the_preview_was_closed", "The preview was closed."))
        if (length !in 1..MAX_READ_BYTES) return Read.Unavailable(tr("engine.local_preview_reader.invalid_read_length",
            "Invalid read length."))
        val source = port.source() ?: return Read.Unavailable(UNAVAILABLE)
        if (offset >= source.file.sizeBytes) return Read.Bytes(ByteArray(0))
        val wanted = minOf(length.toLong(), source.file.sizeBytes - offset)
        val range = source.pieces(offset, wanted) ?: return Read.Unavailable(tr("engine.local_preview_reader.invalid_read_range",
            "Invalid read range."))
        // Say so at once rather than wait: these bytes can be checked only once the neighbouring file is selected.
        if (range.any(source::sharesSkippedFile)) return Read.Unavailable(SHARED_WITH_SKIPPED)
        val filePieces = source.filePieces ?: return Read.Unavailable(UNAVAILABLE)
        val aheadEnd = minOf(filePieces.last, range.last + maxOf(1, READ_AHEAD_BYTES / source.pieceLength))
        val ahead = ((range.last + 1)..aheadEnd).toList()
        val needed = range.toList()
        val deadline = clock() + waitMs
        while (true) {
            if (cancelled() || closed) return Read.Unavailable(tr("engine.local_preview_reader.the_preview_was_closed",
                "The preview was closed."))
            val missing = port.demand(source.token, needed, ahead) ?: return Read.Unavailable(UNAVAILABLE)
            if (missing.isNotEmpty()) {
                if (clock() >= deadline) return Read.Buffering(missing.size)
                sleep(POLL_MS); continue
            }
            // libtorrent may mark a piece verified before its write reaches the file: a mismatch is retried
            // within the same wait, and never served.
            val out = assemble(source, range, offset, wanted)
            if (out != null) {
                if (cancelled() || closed) return Read.Unavailable(UNAVAILABLE)
                val current = port.source()?.takeIf { it.token == source.token } ?: return Read.Unavailable(UNAVAILABLE)
                if (range.any(current::sharesSkippedFile)) return Read.Unavailable(SHARED_WITH_SKIPPED)
                return Read.Bytes(out)
            }
            if (clock() >= deadline) return Read.Unavailable(tr("engine.local_preview_reader.part_of_this_file_could_not_be",
                "Part of this file could not be verified against the torrent."))
            sleep(POLL_MS)
        }
    }

    private fun assemble(source: LocalPreviewSource, range: IntRange, offset: Long, wanted: Long): ByteArray? {
        val out = ByteArray(wanted.toInt())
        for (piece in range) {
            val pieceStart = source.pieceStartInFile(piece)
            if (source.pieceLength > heldPieceBytes) {
                var at = maxOf(offset, pieceStart)
                val end = minOf(offset + wanted, pieceStart + source.pieceLength)
                while (at < end) {
                    val block = ((at - pieceStart) / blockBytes).toInt()
                    val bytes = verifiedBlock(source, piece, block) ?: return null
                    val within = (at - pieceStart - block.toLong() * blockBytes).toInt()
                    val take = minOf(end - at, (bytes.size - within).toLong()).toInt()
                    if (take <= 0) return null
                    System.arraycopy(bytes, within, out, (at - offset).toInt(), take)
                    at += take
                }
                continue
            }
            val bytes = verifiedPiece(source, piece) ?: return null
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
        if (!readRange(slices, 0, bytes)) return null
        if (!source.matches(piece, bytes)) return null
        cache[piece] = bytes
        while (cache.size > CACHED_PIECES) cache.remove(cache.keys.first())
        return bytes
    }

    private fun readRange(slices: List<LocalArchivePiecePlan.Slice>, from: Int, target: ByteArray): Boolean {
        var at = 0
        return stream(slices, from, from + target.size) { file, offset, length ->
            readChunk(file, offset, target, at, length).also { at += it }
        }
    }

    private fun readChunk(file: LocalTransferFile, offset: Long, target: ByteArray, start: Int, length: Int): Int {
        if (file.index < 0) {
            target.fill(0, start, start + length)
            return length
        }
        val reader = readers[file.index] ?: (open(file) ?: return 0).also { readers[file.index] = it }
        return reader.readInto(offset, target, start, length)
    }

    /** Visit only the requested bytes of a piece, using file-relative offsets. */
    private inline fun stream(
        slices: List<LocalArchivePiecePlan.Slice>, from: Int, until: Int,
        read: (LocalTransferFile, Long, Int) -> Int
    ): Boolean {
        var start = 0
        for (slice in slices) {
            var done = maxOf(0, from - start)
            val end = minOf(slice.length, until - start)
            while (done < end) {
                if (closed) return false
                val count = minOf(CHUNK_BYTES, end - done)
                val actual = read(slice.file, slice.offset + done, count)
                if (actual !in 1..count) return false
                done += actual
            }
            if (until - start <= slice.length) return true
            start += slice.length
        }
        return false
    }

    private fun verifiedBlock(source: LocalPreviewSource, piece: Int, block: Int): ByteArray? {
        blocks[piece to block]?.let { return it }
        val slices = source.slices(piece) ?: return null
        val size = slices.sumOf { it.length }
        val sha = MessageDigest.getInstance("SHA-256")
        val seen = proven[piece] ?: run {
            val (update, matches) = source.sum(piece) ?: return null
            val found = ArrayList<ByteArray>()
            var position = 0
            val chunk = ByteArray(minOf(CHUNK_BYTES, size))
            val read = stream(slices, 0, size) { file, offset, length ->
                val count = readChunk(file, offset, chunk, 0, length)
                if (count !in 1..length) return null
                update(chunk, count)
                var at = 0
                while (at < count) {
                    val take = minOf(count - at, blockBytes - position % blockBytes)
                    sha.update(chunk, at, take)
                    at += take
                    position += take
                    if (position % blockBytes == 0 || position == size) found += sha.digest()
                }
                count
            }
            if (!read || !matches()) return null
            found.also {
                proven[piece] = it
                while (proven.size > PROVEN_PIECES) proven.remove(proven.keys.first())
            }
        }
        val from = block * blockBytes
        if (block !in seen.indices) return null
        val bytes = ByteArray(minOf(blockBytes, size - from))
        if (!readRange(slices, from, bytes)) return null
        if (!MessageDigest.isEqual(sha.digest(bytes), seen[block])) {
            // Written over since the check: the whole piece has to prove itself again.
            proven.remove(piece)
            return null
        }
        blocks[piece to block] = bytes
        while (blocks.size > CACHED_BLOCKS) blocks.remove(blocks.keys.first())
        return bytes
    }

    /** Safe from any thread: a read waiting for pieces stops at its next poll. */
    override fun close() {
        if (!shut.compareAndSet(false, true)) return
        port.release()
        synchronized(this) { cache.clear(); proven.clear(); blocks.clear(); readers.clear() }
    }

    companion object {
        const val MAX_READ_BYTES = 1024 * 1024
        const val READ_AHEAD_BYTES = 4 * 1024 * 1024
        const val POLL_MS = 100L
        private const val CHUNK_BYTES = 256 * 1024
        private const val CACHED_PIECES = 2
        private const val CACHED_BLOCKS = 4
        private const val PROVEN_PIECES = 32
        val UNAVAILABLE: String get() = tr("engine.local_preview_reader.preview_is_available_only_while_this_transfer",
            "Preview is available only while this transfer runs with this file selected.")
        val SHARED_WITH_SKIPPED: String get() = tr("engine.local_preview_reader.this_part_of_the_file_shares_a",
            "This part of the file shares a piece with a file you skipped, so Chunks cannot check it. Select the neighbouring file to " +
            "preview this part.")

        fun sha1Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(bytes).toHexString()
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
