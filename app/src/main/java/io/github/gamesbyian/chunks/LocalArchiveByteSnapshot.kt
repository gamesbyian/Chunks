package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.IOException
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** Small immutable captured bytes, not a guarantee about later disk contents.
 * No decoder, output writer, private staging path or automatic authority. */
internal class LocalArchiveByteSnapshot private constructor(
    private val files: List<Pair<LocalTransferFile, ByteArray>>
) {
    val sizeBytes: Long get() = files.sumOf { it.second.size.toLong() }
    val volumeCount: Int get() = files.size

    fun sources(): List<MediaByteSource> = files.map { (_, bytes) ->
        object : MediaByteSource {
            override val size = bytes.size.toLong()
            override fun read(offset: Long, length: Int): ByteArray {
                if (offset < 0 || offset > size || length < 0 || length.toLong() > size - offset)
                    throw IOException(tr("local_archive_byte_snapshot.invalid_captured_archive_range", "Invalid captured archive range"))
                return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            }
        }
    }

    companion object {
        const val READ_CHUNK_BYTES = 256 * 1024

        /** All captured bytes must come from independently matched whole pieces. */
        fun capture(plan: LocalArchivePiecePlan,
                    open: (LocalTransferFile) -> MediaByteSource?,
                    cancelled: () -> Boolean): LocalArchiveByteSnapshot? {
            val cap = LocalArchivePiecePlan.CaptureBudget.MEMORY.selectedBytes
            if (plan.selected.any { it.sizeBytes !in 1..cap } || plan.selected.sumOf { it.sizeBytes } > cap) return null
            return try {
                val captured = plan.selected.associate { it.index to ByteArray(it.sizeBytes.toInt()) }
                val verified = capturePieces(plan, open, cancelled) { file, offset, bytes ->
                    bytes.copyInto(captured.getValue(file.index), offset.toInt())
                }
                if (!verified) null
                else LocalArchiveByteSnapshot(plan.selected.map { it to captured.getValue(it.index) })
            } catch (_: Exception) { null }
        }

        /** A sink owns all staged writes and discards them unless this entire proof succeeds. */
        fun capturePieces(plan: LocalArchivePiecePlan,
                          open: (LocalTransferFile) -> MediaByteSource?,
                          cancelled: () -> Boolean,
                          capture: (LocalTransferFile, Long, ByteArray) -> Unit): Boolean {
            val filled = plan.selected.associate { it.index to 0L }.toMutableMap()
            val readers = mutableMapOf<Int, MediaByteSource>()
            val digest = MessageDigest.getInstance("SHA-1")
            for (piece in plan.pieces) {
                for (slice in piece.slices) {
                    if (cancelled()) return false
                    val source = readers[slice.file.index] ?: (open(slice.file) ?: return false).also {
                        if (it.size != slice.file.sizeBytes) return false
                        readers[slice.file.index] = it
                    }
                    val selectedOffset = filled[slice.file.index]
                    if (selectedOffset != null && (selectedOffset != slice.offset ||
                            slice.length > slice.file.sizeBytes - slice.offset)) return false
                    val definition = plan.definition
                    if (definition != null) {
                        if (piece.slices.size != 1 || piece.sha1 != null || selectedOffset == null) return false
                        val proof = definition.piece(piece.member ?: return false, slice.offset / definition.pieceLength)
                            ?: return false
                        if (proof.offsetInFile != slice.offset || proof.length != slice.length) return false
                        // The private sink is discarded unless the entire group verifies.
                        val matched = try {
                            proof.matchesBlocks { offset, block, count ->
                                if (cancelled()) throw IOException(tr("local_archive_byte_snapshot.archive_read_interrupted",
                                    "Archive read interrupted"))
                                val bytes = source.read(slice.offset + offset, count)
                                if (bytes.size != count) throw IOException(tr("common.short_archive_read", "Short archive read"))
                                bytes.copyInto(block)
                                capture(slice.file, slice.offset + offset, bytes)
                            }
                        } catch (_: IOException) { return false }
                        if (!matched) return false
                        filled[slice.file.index] = slice.offset + slice.length
                        continue
                    }
                    var offset = 0
                    while (offset < slice.length) {
                        if (cancelled()) return false
                        val count = minOf(READ_CHUNK_BYTES, slice.length - offset)
                        val bytes = source.read(slice.offset + offset, count)
                        if (bytes.size != count) return false
                        digest.update(bytes)
                        if (selectedOffset != null) capture(slice.file, slice.offset + offset, bytes)
                        offset += count
                    }
                    if (selectedOffset != null) filled[slice.file.index] = slice.offset + slice.length
                }
                if (plan.definition != null) continue
                if (digest.digest().toHex() != piece.sha1) return false
            }
            for (source in readers.values) {
                if (cancelled()) return false
                source.read(0, 0)
            }
            return !cancelled() && plan.selected.all { filled[it.index] == it.sizeBytes }
        }

        private fun ByteArray.toHex(): String {
            val digits = "0123456789abcdef"
            return buildString(size * 2) {
                for (value in this@toHex) {
                    val unsigned = value.toInt() and 255
                    append(digits[unsigned ushr 4])
                    append(digits[unsigned and 15])
                }
            }
        }
    }
}
