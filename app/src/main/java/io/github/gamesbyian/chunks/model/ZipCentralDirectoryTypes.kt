package io.github.gamesbyian.chunks.model

import java.io.File
import java.io.RandomAccessFile
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Metadata-only ZIP member-type check. java.util.zip.ZipEntry does not expose
 * central-directory external attributes, which can mark apparently ordinary
 * files as Unix symlinks or special files. This scanner never reads payloads.
 *
 * Split archives and malformed directory metadata are deliberately unsupported.
 * ZIP64 totals and members are read; encrypted members are reported to the caller.
 */
internal object ZipCentralDirectoryTypes {
    private val zip64MemberFields = intArrayOf(24, 20, 42)

    /** [reason] refuses the archive; [encrypted] says that at least one member needs a password. */
    class Scan(val reason: String?, val encrypted: Boolean = false)

    fun scan(file: File, maxEntries: Int): Scan {
        require(maxEntries > 0)
        var encrypted = false
        val reason = RandomAccessFile(file, "r").use { input ->
            val length = input.length()
            val tailLength = minOf(length, 22L + 65535L).toInt()
            if (tailLength < 22) return@use tr("model.zip_central_directory_types.zip_end_record_is_missing", "ZIP end record is missing")
            val tail = ByteArray(tailLength)
            val start = length - tailLength
            input.seek(start)
            input.readFully(tail)

            // An EOCD is valid only if its advertised comment ends at EOF.
            var endOffset = -1
            for (i in tail.size - 22 downTo 0) {
                if (u32(tail, i) == 0x06054b50L && i + 22 + u16(tail, i + 20) == tail.size) {
                    endOffset = i
                    break
                }
            }
            if (endOffset < 0) return@use tr("model.zip_central_directory_types.zip_end_record_is_invalid", "ZIP end record is invalid")

            val disk = u16(tail, endOffset + 4)
            val directoryDisk = u16(tail, endOffset + 6)
            val onDiskCount = u16(tail, endOffset + 8)
            var total = u16(tail, endOffset + 10).toLong()
            var directorySize = u32(tail, endOffset + 12)
            var directoryOffset = u32(tail, endOffset + 16)
            if (disk != 0 && disk != 0xffff || directoryDisk != 0 && directoryDisk != 0xffff || onDiskCount.toLong() != total)
                return@use tr("model.zip_central_directory_types.split_or_multi_volume_zip_archives_are",
                    "Split or multi-volume ZIP archives are not supported")
            var recordsStart = start + endOffset
            if (disk == 0xffff || directoryDisk == 0xffff || total == 0xffffL || directorySize == 0xffffffffL ||
                directoryOffset == 0xffffffffL) {
                val large = largeTotals(input, recordsStart) ?: return@use tr("model.zip_central_directory_types.zip64_end_record_is_invalid",
                    "ZIP64 end record is invalid")
                if (total != 0xffffL && total != large.count || directorySize != 0xffffffffL && directorySize != large.size ||
                    directoryOffset != 0xffffffffL && directoryOffset != large.offset)
                    return@use tr("model.zip_central_directory_types.zip64_end_record_contradicts_the_zip_end",
                        "ZIP64 end record contradicts the ZIP end record")
                total = large.count
                directorySize = large.size
                directoryOffset = large.offset
                recordsStart = large.start
            }
            if (total > maxEntries) return@use tr("model.zip_central_directory_types.zip_entry_count_exceeds_preview_limit",
                "ZIP entry count exceeds preview limit")
            val count = total.toInt()

            val directoryEnd = directoryOffset + directorySize
            if (directoryEnd > recordsStart || directoryEnd > length ||
                directoryEnd < directoryOffset)
                return@use tr("model.zip_central_directory_types.zip_central_directory_extent_is_invalid",
                    "ZIP central directory extent is invalid")
            var cursor = directoryOffset
            val fixed = ByteArray(46)
            repeat(count) {
                if (cursor + fixed.size > directoryEnd)
                    return@use tr("model.zip_central_directory_types.zip_central_directory_entry_is_incomplete",
                        "ZIP central directory entry is incomplete")
                input.seek(cursor)
                input.readFully(fixed)
                if (u32(fixed, 0) != 0x02014b50L)
                    return@use tr("model.zip_central_directory_types.zip_central_directory_entry_signature_is_invalid",
                        "ZIP central directory entry signature is invalid")
                // ZIP64 can appear on individual members even when the EOCD contains normal 16/32-bit
                // totals. Every sentinel field needs its value in the member's own ZIP64 extra field.
                val sentinels = zip64MemberFields.count { u32(fixed, it) == 0xffffffffL }
                val extraLength = u16(fixed, 30)
                if (sentinels > 0) {
                    val extraAt = cursor + fixed.size + u16(fixed, 28)
                    if (extraAt + extraLength > directoryEnd) return@use tr("model.zip_central_directory_types.zip_central_directory_member_extent_is_invalid",
                        "ZIP central directory member extent is invalid")
                    input.seek(extraAt)
                    val extra = ByteArray(extraLength)
                    input.readFully(extra)
                    if (!hasLargeValues(extra, sentinels)) return@use tr("model.zip_central_directory_types.zip64_member_metadata_is_missing_or_invalid",
                        "ZIP64 member metadata is missing or invalid")
                }
                if (u16(fixed, 34) != 0)
                    return@use tr("model.zip_central_directory_types.split_zip_member_disk_references_are_unsupported",
                        "Split ZIP member disk references are unsupported")
                val flags = u16(fixed, 8)
                if ((flags and 1) != 0) encrypted = true
                val type = (u32(fixed, 38) ushr 16).toInt() and 0xf000
                if (type == 0xa000)
                    return@use tr("model.zip_central_directory_types.zip_symlink_member_is_unsafe_for_extraction",
                        "ZIP symlink member is unsafe for extraction")
                if (type != 0 && type != 0x8000 && type != 0x4000)
                    return@use tr("model.zip_central_directory_types.zip_special_file_member_type_is_unsupported",
                        "ZIP special-file member type is unsupported")
                val variable = u16(fixed, 28) + extraLength + u16(fixed, 32)
                cursor += fixed.size + variable
                if (cursor > directoryEnd)
                    return@use tr("model.zip_central_directory_types.zip_central_directory_member_extent_is_invalid",
                        "ZIP central directory member extent is invalid")
            }
            if (cursor != directoryEnd)
                return@use tr("model.zip_central_directory_types.zip_central_directory_contains_unrecognized_trailing_met",
                    "ZIP central directory contains unrecognized trailing metadata")
            null
        }
        return Scan(reason, encrypted)
    }

    private class LargeTotals(val start: Long, val count: Long, val size: Long, val offset: Long)

    /** The single-disk ZIP64 end record whose locator sits directly before the ordinary end record. */
    private fun largeTotals(input: RandomAccessFile, end: Long): LargeTotals? {
        if (end < 20 + 56) return null
        val locator = ByteArray(20)
        input.seek(end - 20)
        input.readFully(locator)
        if (u32(locator, 0) != 0x07064b50L || u32(locator, 4) != 0L || u32(locator, 16) > 1L) return null
        val at = u64(locator, 8)
        if (at < 0 || at > end - 20 - 56) return null
        val record = ByteArray(56)
        input.seek(at)
        input.readFully(record)
        val rest = u64(record, 4)
        if (u32(record, 0) != 0x06064b50L || rest < 44 || rest != end - 20 - at - 12 || u32(record, 16) != 0L ||
            u32(record, 20) != 0L) return null
        val count = u64(record, 32)
        val size = u64(record, 40)
        val offset = u64(record, 48)
        if (count < 0 || u64(record, 24) != count || size !in 0..at || offset !in 0..at) return null
        return LargeTotals(at, count, size, offset)
    }

    /** Uncompressed, compressed and offset values, in that order, each present and none negative. */
    private fun hasLargeValues(extra: ByteArray, needed: Int): Boolean {
        var at = 0
        while (at + 4 <= extra.size) {
            val size = u16(extra, at + 2)
            if (at + 4 + size > extra.size) return false
            if (u16(extra, at) == 1)
                return size >= needed * 8 && (0 until needed).all { u64(extra, at + 4 + it * 8) >= 0 }
            at += 4 + size
        }
        return false
    }

    private fun u64(bytes: ByteArray, at: Int): Long = u32(bytes, at) or (u32(bytes, at + 4) shl 32)

    private fun u16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)

    private fun u32(bytes: ByteArray, at: Int): Long =
        (u16(bytes, at).toLong() and 65535L) or (u16(bytes, at + 2).toLong() shl 16)
}
