package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.NumericAddress
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.util.zip.GZIPInputStream
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F04.12: a peer blocklist the person chose, parsed strictly. IPv4 ranges are kept as unsigned 32-bit bounds and
 * IPv6 ranges as 16-byte bounds; both are merged and sorted. A list is refused whole when a range is broad enough
 * to be an accident (more than a /8 of IPv4 or a /32 of IPv6), when too many lines are not blocklist entries, or
 * when it exceeds the size limits. Nothing here touches the network or the engine.
 */
internal class LocalPeerBlocklist private constructor(
    /** Sorted, non-overlapping [start, end] pairs as unsigned values in Longs. */
    val v4: LongArray,
    /** Sorted, non-overlapping [start, end] pairs of 16-byte addresses. */
    val v6: List<Pair<ByteArray, ByteArray>>
) {
    val rangeCount: Int get() = v4.size / 2 + v6.size
    val v4Addresses: Long get() = (0 until v4.size / 2).sumOf { v4[2 * it + 1] - v4[2 * it] + 1 }

    /** Whether any IPv4 range overlaps private, loopback or link-local space (a list may block your own network). */
    val coversPrivate: Boolean get() = PRIVATE.any { (s, e) -> (0 until v4.size / 2).any { v4[2 * it] <= e && v4[2 * it + 1] >= s } }

    /** Whether one literal IPv4 or IPv6 address falls inside a range of this list. */
    fun covers(text: String): Boolean {
        val n = parseV4(text)
        if (n == null) {
            val a = parseV6(text) ?: return false
            var lo = 0
            var hi = v6.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val (start, end) = v6[mid]
                when {
                    compare(a, start) < 0 -> hi = mid - 1
                    compare(a, end) > 0 -> lo = mid + 1
                    else -> return true
                }
            }
            return false
        }
        var lo = 0; var hi = v4.size / 2 - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when { n < v4[2 * mid] -> hi = mid - 1; n > v4[2 * mid + 1] -> lo = mid + 1; else -> return true }
        }
        return false
    }

    fun write(out: OutputStream) {
        val data = DataOutputStream(out)
        data.writeInt(MAGIC); data.writeInt(v4.size / 2); data.writeInt(v6.size)
        for (i in v4.indices) data.writeInt(v4[i].toInt())
        for ((s, e) in v6) { data.write(s); data.write(e) }
        data.flush()
    }

    sealed interface Parse {
        class Ready(val list: LocalPeerBlocklist, val lines: Int, val skipped: Int, val allowEntries: Int) : Parse
        data class Refused(val reason: String) : Parse
    }

    companion object {
        const val MAX_INPUT_BYTES = 128L * 1024 * 1024
        const val MAX_RANGES = 1_000_000
        const val MAX_V6_RANGES = 50_000
        private const val MAX_LINE = 2_048
        /** More than a /8 of IPv4 in one range is treated as an accident. */
        const val MAX_V4_SPAN = 1L shl 24
        private const val MAGIC = 0x43424c31 // "CBL1"
        private val PRIVATE = listOf(v4("10.0.0.0") to v4("10.255.255.255"), v4("172.16.0.0") to v4("172.31.255.255"),
            v4("192.168.0.0") to v4("192.168.255.255"), v4("127.0.0.0") to v4("127.255.255.255"),
            v4("169.254.0.0") to v4("169.254.255.255"))

        private fun v4(text: String): Long = parseV4(text)!!

        /** Dotted IPv4 with 1–3 digit octets (DAT files pad them with zeros); never a name. */
        fun parseV4(text: String): Long? = NumericAddress.ipv4Bits(text.trim(), allowPadded = true)

        fun parseV6(text: String): ByteArray? = (NumericAddress.parse(text.trim()) as? Inet6Address)?.address

        fun compare(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until 16) { val d = (a[i].toInt() and 255) - (b[i].toInt() and 255); if (d != 0) return d }
            return 0
        }

        private fun v6Span(prefix: Int): Boolean = prefix >= 32

        /** Consume and close the selected file, with a bound on the decoded size. */
        fun parse(input: InputStream): Parse = BufferedInputStream(input).use { buffered ->
            buffered.mark(2)
            val gzip = buffered.read() == 0x1f && buffered.read() == 0x8b
            buffered.reset()
            if (gzip) GZIPInputStream(buffered).use(::parseBody) else parseBody(buffered)
        }

        private fun parseBody(stream: InputStream): Parse {
            val v4 = ArrayList<LongArray>()
            val v6 = ArrayList<Pair<ByteArray, ByteArray>>()
            var lines = 0; var skipped = 0; var allow = 0; var read = 0L
            val line = StringBuilder()
            fun handle(raw: String): String? {
                val text = raw.trim()
                if (text.isEmpty() || text.startsWith("#") || text.startsWith("//")) return null
                lines++
                when (val entry = entry(text)) {
                    null -> skipped++
                    Entry.Allow -> allow++
                    is Entry.V4 -> {
                        if (entry.start > entry.end) return tr("engine.local_peer_blocklist.a_range_in_this_list_ends_before",
                            "A range in this list ends before it starts.")
                        if (entry.end - entry.start + 1 > MAX_V4_SPAN)
                            return tr("engine.local_peer_blocklist.this_list_blocks_more_than_16_million",
                                "This list blocks more than 16 million addresses in one range, which looks like a mistake.")
                        v4 += longArrayOf(entry.start, entry.end)
                    }
                    is Entry.V6 -> {
                        if (compare(entry.start, entry.end) > 0) return tr("engine.local_peer_blocklist.a_range_in_this_list_ends_before",
                            "A range in this list ends before it starts.")
                        if (!entry.narrow) return tr("engine.local_peer_blocklist.this_list_blocks_a_very_wide_ipv6",
                            "This list blocks a very wide IPv6 range, which looks like a mistake.")
                        v6 += entry.start to entry.end
                    }
                }
                if (v4.size + v6.size > MAX_RANGES || v6.size > MAX_V6_RANGES) return tr("engine.local_peer_blocklist.this_list_is_larger_than_chunks_accepts",
                    "This list is larger than Chunks accepts.")
                return null
            }
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val remaining = MAX_INPUT_BYTES - read
                val count = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
                if (count < 0) break
                if (count == 0) return Parse.Refused(tr("engine.local_peer_blocklist.the_blocklist_could_not_be_read",
                    "The blocklist could not be read."))
                if (count > remaining) return Parse.Refused(tr("engine.local_peer_blocklist.this_list_is_larger_than_chunks_accepts",
                    "This list is larger than Chunks accepts."))
                read += count
                for (index in 0 until count) {
                    val byte = buffer[index].toInt() and 255
                    if (byte == '\n'.code || byte == '\r'.code) {
                        if (line.isNotEmpty()) handle(line.toString())?.let { return Parse.Refused(it) }
                        line.setLength(0)
                    } else {
                        if (line.length >= MAX_LINE) return Parse.Refused(tr("engine.local_peer_blocklist.this_file_has_lines_too_long_for",
                            "This file has lines too long for a blocklist."))
                        line.append(byte.toChar())
                    }
                }
            }
            handle(line.toString())?.let { return Parse.Refused(it) }
            if (v4.isEmpty() && v6.isEmpty()) return Parse.Refused(tr("engine.local_peer_blocklist.no_address_ranges_were_found_in_this",
                "No address ranges were found in this file."))
            if (skipped * 100L > lines) return Parse.Refused(tr("engine.local_peer_blocklist.of_lines_are_not_blocklist_entries_so",
                "{skipped} of {lines} lines are not blocklist entries, so this file was not used.",
                skipped, lines))
            return Parse.Ready(LocalPeerBlocklist(merge(v4), mergeV6(v6)), lines, skipped, allow)
        }

        private sealed interface Entry {
            class V4(val start: Long, val end: Long) : Entry
            class V6(val start: ByteArray, val end: ByteArray, val narrow: Boolean) : Entry
            object Allow : Entry
        }

        /** One line: P2P `name:a-b`, eMule DAT `a - b , level , name`, CIDR `a/n`, `a-b`, or one address. */
        private fun entry(text: String): Entry? {
            // eMule DAT: access level 128 or more means "allowed", not blocked.
            val comma = text.indexOf(',')
            if (comma >= 0) range(text.substring(0, comma))?.let { dat ->
                val end = text.indexOf(',', comma + 1).takeIf { it >= 0 } ?: text.length
                val level = text.substring(comma + 1, end).trim().toIntOrNull() ?: return null
                if (level !in 0..255) return null
                return if (level >= 128) Entry.Allow else dat
            }
            // P2P: the description may itself contain ':', so the range follows the last one before an IPv4 range.
            val colon = text.lastIndexOf(':')
            if (colon > 0 && text.substring(colon + 1).let { it.contains('-') && parseV4(it.substringBefore('-')) != null })
                return range(text.substring(colon + 1))
            return range(text)
        }

        private fun range(text: String): Entry? {
            val t = text.trim()
            if ('/' in t) {
                val base = t.substringBefore('/'); val bits = t.substringAfter('/').toIntOrNull() ?: return null
                parseV4(base)?.let { a ->
                    if (bits !in 0..32) return null
                    val mask = if (bits == 0) 0L else (0xffffffffL shl (32 - bits)) and 0xffffffffL
                    val start = a and mask
                    return Entry.V4(start, start or (mask.inv() and 0xffffffffL))
                }
                val a = parseV6(base) ?: return null
                if (bits !in 0..128) return null
                val start = a.copyOf(); val end = a.copyOf()
                for (i in 0 until 128) if (i >= bits) {
                    val byte = i / 8; val bit = 7 - i % 8
                    start[byte] = (start[byte].toInt() and (1 shl bit).inv()).toByte()
                    end[byte] = (end[byte].toInt() or (1 shl bit)).toByte()
                }
                return Entry.V6(start, end, v6Span(bits))
            }
            val dash = t.indexOf('-')
            if (dash > 0) {
                val from = t.substring(0, dash); val to = t.substring(dash + 1)
                val s = parseV4(from); val e = parseV4(to)
                if (s != null && e != null) return Entry.V4(s, e)
                val s6 = parseV6(from) ?: return null; val e6 = parseV6(to) ?: return null
                // A range wider than a /32 differs in its first four bytes.
                return Entry.V6(s6, e6, s6.copyOf(4).contentEquals(e6.copyOf(4)))
            }
            parseV4(t)?.let { return Entry.V4(it, it) }
            parseV6(t)?.let { return Entry.V6(it, it, true) }
            return null
        }

        private fun merge(ranges: MutableList<LongArray>): LongArray {
            ranges.sortWith { a, b -> a[0].compareTo(b[0]) }
            val out = LongArray(ranges.size * 2)
            var count = 0
            for (range in ranges) {
                if (count > 0 && range[0] <= out[count - 1] + 1) {
                    out[count - 1] = maxOf(out[count - 1], range[1])
                } else {
                    out[count++] = range[0]
                    out[count++] = range[1]
                }
            }
            return if (count == out.size) out else out.copyOf(count)
        }

        private fun mergeV6(ranges: MutableList<Pair<ByteArray, ByteArray>>): List<Pair<ByteArray, ByteArray>> {
            ranges.sortWith { a, b -> compare(a.first, b.first) }
            val out = ArrayList<Pair<ByteArray, ByteArray>>()
            for (r in ranges) {
                val last = out.lastOrNull()
                if (last != null && compare(r.first, last.second) <= 0) {
                    if (compare(r.second, last.second) > 0) out[out.size - 1] = last.first to r.second
                } else out += r
            }
            return out
        }

        /** The private stored form written by [write]; null when it is damaged. */
        fun read(input: InputStream): LocalPeerBlocklist? = try {
            val data = DataInputStream(BufferedInputStream(input))
            readBody(data)?.takeIf { data.read() == -1 }
        } catch (_: Exception) { null }

        /** Read one bounded body inside a larger record. The caller checks its trailer. */
        fun readBody(data: DataInputStream): LocalPeerBlocklist? {
            if (data.readInt() != MAGIC) return null
            val n4 = data.readInt()
            val n6 = data.readInt()
            if (n4 !in 0..MAX_RANGES || n6 !in 0..MAX_V6_RANGES) return null
            val v4 = LongArray(n4 * 2) { data.readInt().toLong() and 0xffffffffL }
            val v6 = List(n6) { ByteArray(16).also(data::readFully) to ByteArray(16).also(data::readFully) }
            for (i in v6.indices) {
                val (start, end) = v6[i]
                if (compare(start, end) > 0 || (i > 0 && compare(v6[i - 1].second, start) >= 0)) return null
            }
            return LocalPeerBlocklist(v4, v6)
        }

        fun v4Text(value: Long): String = "${value ushr 24 and 255}.${value ushr 16 and 255}.${value ushr 8 and 255}.${value and 255}"
    }
}
