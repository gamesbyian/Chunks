package io.github.gamesbyian.chunks.media.inspection

import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CancellationException

enum class TrackKind { VIDEO, AUDIO, SUBTITLE, OTHER }

/** How a fact was obtained, shown in "How determined" (MEDIA-INSPECTION semantics). */
enum class FactSource { DETECTED, CONTAINER_DEFAULT, MISSING }

data class MediaTrack(
    val kind: TrackKind,
    val codec: String?,
    val language: String?,
    val languageSource: FactSource,
    val name: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val channels: Int? = null,
    val sampleRate: Int? = null,
    val isDefault: Boolean? = null,
    val colour: VideoColourFacts? = null,
    val forcedSubtitle: Boolean? = null,
    val hearingImpairedSubtitle: Boolean? = null,
    val defaultFrameDurationNs: Long? = null,
    val avcConfiguration: AvcConfigurationFacts? = null,
    val hevcConfiguration: HevcConfigurationFacts? = null,
    val audioBitDepth: Int? = null,
    val sampleTableBytes: Long? = null,
    val declaredAverageBps: Long? = null
)

/** Raw H.264 decoder configuration indications verified against the contained SPS headers. */
data class AvcConfigurationFacts(val profileIdc: Int, val profileCompatibility: Int, val levelIdc: Int)

/** Values recorded in the container's colour header, without inferring display capability. */
data class VideoColourFacts(
    val matrix: Int?,
    val bitsPerChannel: Int?,
    val range: Int?,
    val transfer: Int?,
    val primaries: Int?
)

data class MediaChapter(val startMs: Long, val endMs: Long?, val title: String?)

data class MediaTechnicalInfo(
    val container: String,
    val durationMs: Long?,
    val tracks: List<MediaTrack>,
    /** True when parsing stopped early (budget, truncation, malformed data): facts may be incomplete. */
    val partial: Boolean,
    val parserVersion: Int = MediaTrackInspector.VERSION,
    val chapters: List<MediaChapter> = emptyList()
) {
    val video get() = tracks.filter { it.kind == TrackKind.VIDEO }
    val audio get() = tracks.filter { it.kind == TrackKind.AUDIO }
    val subtitles get() = tracks.filter { it.kind == TrackKind.SUBTITLE }
}

/**
 * Bounded, read-only container inspection for Matroska/WebM (EBML) and MP4/MOV (ISO BMFF):
 * duration and per-track codec, language, size and channels. Never decodes frames. Reads only
 * headers until the first cluster/sample data; untrusted lengths are range-checked and the total
 * read budget is capped. Unknown or absent facts stay unknown (an absent language is not English).
 */
object MediaTrackInspector {
    const val VERSION = 15
    const val READ_BUDGET = 4L * 1024 * 1024
    private const val MAX_ELEMENTS = 20_000
    private const val MAX_CHAPTERS = 64
    private const val MAX_EXTENDED_LANGUAGE_BOX_BYTES = 68
    private const val MKV_FLAG_FORCED = 0x55AAL
    private const val MKV_FLAG_HEARING_IMPAIRED = 0x55ABL
    private const val MKV_DEFAULT_DURATION = 0x23E383L
    private const val MAX_VIDEO_CONFIGURATION_BYTES = 65_536
    private const val MP4_VISUAL_SAMPLE_CHILDREN = 86L
    private val avcExtendedProfiles = setOf(44, 83, 86, 100, 110, 118, 122, 128, 134, 135, 138, 139, 144, 244)
    private val extendedLanguageTag = Regex("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8}){0,7}")

    fun inspect(src: MediaByteSource): MediaTechnicalInfo? = runCatching {
        val bounded = BudgetedMediaByteSource(src, READ_BUDGET)
        val head = bounded.read(0, 12)
        when {
            head.size == 12 && (head.decodeToString(0, 3) == "ID3" || head[0].toInt() == -1) -> Mp3Headers.inspect(bounded, head)
            head.size == 12 && head.decodeToString(0, 4) == "OggS" -> OggAudioHeaders.inspect(bounded)
            head.size == 12 && head.decodeToString(0, 4) == "fLaC" -> AudioHeaders.flac(bounded)
            head.size == 12 && head.decodeToString(0, 4) == "FORM" && head.decodeToString(8, 12) == "AIFF" -> AudioHeaders.aiff(bounded, head)
            head.size == 12 && head.decodeToString(0, 4) == "RIFF" && head.decodeToString(8, 12) == "WAVE" -> AudioHeaders.wave(bounded, head)
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> mkv(bounded)
            head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "moov", "mdat", "free", "wide") -> mp4(bounded)
            else -> null
        }
    }.getOrNull()

    // ------------------------------- Matroska / WebM -------------------------------
    private class Ebml(private val src: MediaByteSource) {
        var budget = READ_BUDGET
        var elements = 0
        var partial = false
        private var bufStart = -1L
        private var buf = ByteArray(0)

        fun byteAt(o: Long): Int {
            if (o < bufStart || o >= bufStart + buf.size) {
                if (budget <= 0) { partial = true; throw IllegalStateException("budget") }
                buf = src.read(o, 64 * 1024); bufStart = o; budget -= buf.size
                if (buf.isEmpty()) { partial = true; throw IllegalStateException("eof") }
            }
            return buf[(o - bufStart).toInt()].toInt() and 0xFF
        }

        fun bytes(o: Long, n: Int): ByteArray = ByteArray(n) { byteAt(o + it).toByte() }

        /** Element ID (marker bits kept) and its encoded length. */
        fun id(o: Long): Pair<Long, Int> {
            val first = byteAt(o)
            val len = Integer.numberOfLeadingZeros(first) - 24 + 1
            if (len !in 1..4) throw IllegalStateException("bad id")
            var v = first.toLong()
            for (i in 1 until len) v = (v shl 8) or byteAt(o + i).toLong()
            return v to len
        }

        /** Data size (marker removed); null for "unknown size". */
        fun size(o: Long): Pair<Long?, Int> {
            val first = byteAt(o)
            val len = Integer.numberOfLeadingZeros(first) - 24 + 1
            if (len !in 1..8) throw IllegalStateException("bad size")
            var v = (first and (0xFF shr len)).toLong()
            var allOnes = v == (0xFF shr len).toLong()
            for (i in 1 until len) { val b = byteAt(o + i); allOnes = allOnes && b == 0xFF; v = (v shl 8) or b.toLong() }
            return (if (allOnes) null else v) to len
        }

        fun uint(o: Long, n: Long): Long { var v = 0L; for (i in 0 until minOf(n, 8L)) v = (v shl 8) or byteAt(o + i).toLong(); return v }
        fun float(o: Long, n: Long): Double? = when (n) {
            4L -> java.lang.Float.intBitsToFloat(uint(o, 4).toInt()).toDouble()
            8L -> java.lang.Double.longBitsToDouble(uint(o, 8))
            else -> null
        }
        fun str(o: Long, n: Long): String = String(bytes(o, minOf(n, 256L).toInt()), Charsets.UTF_8).trimEnd('\u0000')

        /** Iterate child elements in [start, end); unknown-size children extend to [end]. */
        fun children(start: Long, end: Long, f: (id: Long, dataStart: Long, dataEnd: Long) -> Boolean) {
            var o = start
            while (o < end) {
                if (++elements > MAX_ELEMENTS) { partial = true; return }
                val (id, il) = id(o)
                val (sz, sl) = size(o + il)
                val ds = o + il + sl
                val de = if (sz == null) end else ds + sz
                if (de > end || de < ds) { partial = true; return }
                if (!f(id, ds, de)) return
                o = de
            }
        }
    }

    private fun mkv(src: MediaByteSource): MediaTechnicalInfo {
        val e = Ebml(src)
        var doc = "matroska"; var scale = 1_000_000L; var duration: Double? = null
        val tracks = mutableListOf<MediaTrack>()
        var chapters = emptyList<MediaChapter>()
        var chapterTableSeen = false
        try {
            e.children(0, src.size) { id, s, end ->
                when (id) {
                    0x1A45DFA3L -> e.children(s, end) { cid, cs, ce -> if (cid == 0x4282L) doc = e.str(cs, ce - cs).lowercase(Locale.ROOT); true }
                    0x18538067L -> e.children(s, end) { sid, ss, se ->
                        when (sid) {
                            0x1549A966L -> e.children(ss, se) { iid, ist, ie ->
                                if (iid == 0x2AD7B1L) scale = e.uint(ist, ie - ist)
                                if (iid == 0x4489L) duration = e.float(ist, ie - ist); true }
                            0x1654AE6BL -> e.children(ss, se) { tid, ts, te -> if (tid == 0xAEL) mkvTrack(e, ts, te)?.let { tracks.add(it) }; true }
                            0x1043A770L -> {
                                val table = if (chapterTableSeen) null else mkvChapters(e, ss, se)
                                chapters = table.orEmpty()
                                if (table == null) e.partial = true
                                chapterTableSeen = true
                            }
                        }
                        // Stop at the first Cluster: track headers precede media data in normal files.
                        sid != 0x1F43B675L || tracks.isEmpty()
                    }
                }
                true
            }
        } catch (ex: IllegalStateException) { e.partial = true }
        val ms = duration?.takeIf { it.isFinite() && it > 0 }?.let { (it * scale / 1_000_000.0).toLong() }
        return MediaTechnicalInfo(if (doc == "webm") "WebM" else "Matroska", ms, tracks, e.partial,
            chapters = chapters)
    }

    /** One ordinary edition, with no nested timeline or external segment references. */
    private fun mkvChapters(e: Ebml, start: Long, end: Long): List<MediaChapter>? {
        var editionCount = 0
        var valid = true
        val chapters = mutableListOf<MediaChapter>()
        e.children(start, end) table@{ type, editionStart, editionEnd ->
            if (type != 0x45B9L) return@table true
            if (++editionCount > 1) return@table false
            e.children(editionStart, editionEnd) edition@{ id, s, bounds ->
                when (id) {
                    // Ordered chapters can refer to another timeline.
                    0x45DDL -> if (bounds - s !in 1..8 || e.uint(s, bounds - s) != 0L) valid = false
                    0xB6L -> {
                        val chapter = if (chapters.size >= MAX_CHAPTERS) null else mkvChapter(e, s, bounds)
                        if (chapter == null) valid = false else chapters += chapter
                    }
                }
                return@edition valid
            }
            valid
        }
        return chapters.takeIf { valid && editionCount == 1 && !e.partial }
    }

    private fun mkvChapter(e: Ebml, start: Long, end: Long): MediaChapter? {
        var startNs: Long? = null
        var endNs: Long? = null
        var title: String? = null
        var valid = true
        e.children(start, end) chapter@{ id, s, bounds ->
            val length = bounds - s
            when (id) {
                0x91L, 0x92L -> {
                    val value = if (length in 1..8) e.uint(s, length).takeIf { it >= 0 } else null
                    if (value == null) valid = false
                    else if (id == 0x91L) {
                        if (startNs != null) valid = false else startNs = value
                    } else if (endNs != null) valid = false else endNs = value
                }
                0xB6L, 0x6E67L, 0x6EBCL -> valid = false
                0x80L -> if (title == null) e.children(s, bounds) { field, first, last ->
                    if (field == 0x85L && title == null) {
                        title = chapterTitle(e.str(first, last - first))
                    }
                    title == null
                }
            }
            return@chapter valid
        }
        val observedStart = startNs ?: return null
        val observedEnd = endNs
        if (!valid || (observedEnd != null && observedEnd < observedStart)) return null
        return MediaChapter(observedStart / 1_000_000, observedEnd?.div(1_000_000), title)
    }

    private fun chapterTitle(value: String): String? = value
        .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
        .trim().take(80).takeIf(String::isNotEmpty)

    private fun mkvTrack(e: Ebml, s: Long, end: Long): MediaTrack? {
        var type = 0L; var codec: String? = null; var lang: String? = null; var ietf: String? = null; var name: String? = null
        var w: Int? = null; var h: Int? = null; var ch: Int? = null; var rate: Int? = null; var def: Boolean? = null
        var colour: VideoColourFacts? = null
        var colourSeen = false
        var defaultDuration: Long? = null
        var durationSeen = false
        var codecPrivateCount = 0
        var codecPrivate: Pair<Long, Int>? = null
        val subtitleFlags = mutableMapOf<Long, Boolean?>()
        e.children(s, end) { id, ds, de ->
            val n = de - ds
            when (id) {
                0x83L -> type = e.uint(ds, n)
                0x86L -> codec = e.str(ds, n)
                0x22B59CL -> lang = e.str(ds, n)
                0x22B59DL -> ietf = e.str(ds, n)
                0x536EL -> name = e.str(ds, n)
                0x88L -> def = e.uint(ds, n) != 0L
                0x63A2L -> {
                    codecPrivateCount++
                    codecPrivate = if (codecPrivateCount == 1 && n in 7L..MAX_VIDEO_CONFIGURATION_BYTES.toLong())
                        ds to n.toInt() else null
                }
                MKV_DEFAULT_DURATION -> {
                    // RFC 9559 §5.1.4.1.13. This is a header default in nanoseconds.
                    defaultDuration = if (!durationSeen && n in 1L..8L) e.uint(ds, n).takeIf { it > 0L } else null
                    if (defaultDuration == null) e.partial = true
                    durationSeen = true
                }
                MKV_FLAG_FORCED, MKV_FLAG_HEARING_IMPAIRED -> {
                    val flag = if (id !in subtitleFlags && n in 1L..8L) {
                        when (e.uint(ds, n)) {
                            0L -> false
                            1L -> true
                            else -> null
                        }
                    } else null
                    if (flag == null) e.partial = true
                    subtitleFlags[id] = flag
                }
                0xE0L -> e.children(ds, de) { vid, vs, ve ->
                    when (vid) {
                        0xB0L -> w = e.uint(vs, ve - vs).toInt()
                        0xBAL -> h = e.uint(vs, ve - vs).toInt()
                        0x55B0L -> {
                            colour = if (colourSeen) null else mkvColour(e, vs, ve)
                            if (colourSeen) e.partial = true
                            colourSeen = true
                        }
                    }
                    true
                }
                0xE1L -> e.children(ds, de) { aid, ast, ae -> when (aid) {
                    0x9FL -> ch = e.uint(ast, ae - ast).toInt(); 0xB5L -> rate = e.float(ast, ae - ast)?.toInt() }; true }
            }
            true
        }
        val kind = when (type) { 1L -> TrackKind.VIDEO; 2L -> TrackKind.AUDIO; 0x11L -> TrackKind.SUBTITLE; else -> TrackKind.OTHER }
        // Matroska's spec default language is "eng" when the element is absent: label it as a container default.
        val language = (ietf ?: lang)?.takeIf { it.isNotBlank() && it != "und" }
        val src = when { ietf != null || lang != null -> if (language == null) FactSource.MISSING else FactSource.DETECTED; else -> FactSource.CONTAINER_DEFAULT }
        val configuration = if (kind == TrackKind.VIDEO && (codec == "V_MPEG4/ISO/AVC" || codec == "V_MPEGH/ISO/HEVC")) {
            try {
                codecPrivate?.let { (start, size) -> e.bytes(start, size) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: IllegalStateException) { null }
        } else null
        return MediaTrack(kind, codec?.let(::mkvCodec), if (src == FactSource.CONTAINER_DEFAULT) "eng" else language, src, name?.take(80),
            w?.takeIf { it in 1..20_000 }, h?.takeIf { it in 1..20_000 }, ch?.takeIf { it in 1..64 }, rate?.takeIf { it in 1..1_000_000 }, def,
            colour.takeIf { kind == TrackKind.VIDEO },
            forcedSubtitle = subtitleFlags[MKV_FLAG_FORCED].takeIf { kind == TrackKind.SUBTITLE },
            hearingImpairedSubtitle = subtitleFlags[MKV_FLAG_HEARING_IMPAIRED].takeIf { kind == TrackKind.SUBTITLE },
            defaultFrameDurationNs = defaultDuration.takeIf { kind == TrackKind.VIDEO },
            avcConfiguration = if (codec == "V_MPEG4/ISO/AVC") avcConfiguration(configuration) else null,
            hevcConfiguration = if (codec == "V_MPEGH/ISO/HEVC") readHevcConfiguration(configuration) else null)
    }

    private fun mkvColour(e: Ebml, start: Long, end: Long): VideoColourFacts? {
        val facts = mutableMapOf<Long, Int>()
        e.children(start, end) { id, first, last ->
            val bounds = when (id) {
                0x55B1L, 0x55BAL, 0x55BBL -> 0..255
                0x55B2L -> 0..64
                0x55B9L -> 0..3
                else -> return@children true
            }
            val size = last - first
            val value = if (size in 1..8) e.uint(first, size) else -1L
            if (value !in bounds.first.toLong()..bounds.last.toLong() || facts.put(id, value.toInt()) != null) {
                e.partial = true
                return@children false
            }
            true
        }
        if (e.partial || facts.isEmpty()) return null
        return VideoColourFacts(
            matrix = facts[0x55B1L]?.takeUnless { it == 2 },
            bitsPerChannel = facts[0x55B2L]?.takeUnless { it == 0 },
            range = facts[0x55B9L]?.takeUnless { it == 0 },
            transfer = facts[0x55BAL]?.takeUnless { it == 2 },
            primaries = facts[0x55BBL]?.takeUnless { it == 2 }
        )
    }

    private fun mkvCodec(id: String): String = when {
        id == "V_MPEG4/ISO/AVC" -> "H.264"; id == "V_MPEGH/ISO/HEVC" -> "H.265"; id == "V_AV1" -> "AV1"; id.startsWith("V_VP9") -> "VP9"
        id.startsWith("V_VP8") -> "VP8"; id.startsWith("V_MPEG4") -> "MPEG-4"; id == "A_AAC" || id.startsWith("A_AAC/") -> "AAC"
        id == "A_AC3" -> "AC-3"; id == "A_EAC3" -> "E-AC-3"; id.startsWith("A_DTS") -> "DTS"; id == "A_TRUEHD" -> "TrueHD"
        id == "A_FLAC" -> "FLAC"; id == "A_OPUS" -> "Opus"; id == "A_VORBIS" -> "Vorbis"; id.startsWith("A_MPEG/L3") -> "MP3"
        id == "S_TEXT/UTF8" -> "SRT"; id == "S_TEXT/ASS" || id == "S_TEXT/SSA" -> "ASS"; id == "S_HDMV/PGS" -> "PGS"; id == "S_VOBSUB" -> "VobSub"
        id == "S_TEXT/WEBVTT" -> "WebVTT"
        else -> id.take(32)
    }

    // ------------------------------- MP4 / MOV -------------------------------
    private fun mp4(src: MediaByteSource): MediaTechnicalInfo {
        var budget = READ_BUDGET; var atoms = 0; var partial = false
        fun read(o: Long, n: Int): ByteArray { if (budget <= 0) { partial = true; return ByteArray(0) }; budget -= n; return src.read(o, n) }
        fun be(b: ByteArray, o: Int, n: Int): Long { var v = 0L; for (i in 0 until n) v = (v shl 8) or (b[o + i].toLong() and 0xFF); return v }
        fun boxes(start: Long, end: Long, f: (String, Long, Long) -> Unit) {
            var o = start
            while (o >= 0 && o <= end && end - o >= 8) {
                if (++atoms > MAX_ELEMENTS) { partial = true; return }
                val h = read(o, minOf(16L, end - o).toInt()); if (h.size < 8) { partial = true; return }
                var size = be(h, 0, 4); val type = String(h, 4, 4, Charsets.ISO_8859_1); var hl = 8
                if (size == 1L) { if (h.size < 16) { partial = true; return }; size = be(h, 8, 8); hl = 16 }
                if (size == 0L) size = end - o
                if (size < hl || size > end - o) { partial = true; return }
                f(type, o + hl, o + size); o += size
            }
        }
        var duration: Long? = null
        val tracks = mutableListOf<MediaTrack>()
        var chapterTableSeen = false
        var chapters = emptyList<MediaChapter>()
        boxes(0, src.size) { t, s, e ->
            if (t != "moov") return@boxes
            boxes(s, e) { t2, s2, e2 ->
                when (t2) {
                    "mvhd" -> read(s2, minOf(32L, e2 - s2).toInt()).let { b -> if (b.size >= 20) {
                        val v1 = b[0].toInt() == 1
                        val scale = if (v1) (if (b.size >= 24) be(b, 20, 4) else 0) else be(b, 12, 4)
                        val dur = if (v1) (if (b.size >= 32) be(b, 24, 8) else 0) else be(b, 16, 4)
                        if (scale > 0 && dur > 0) duration = try {
                            Math.addExact(Math.multiplyExact(dur / scale, 1000L), (dur % scale) * 1000 / scale)
                        } catch (_: ArithmeticException) { null } } }
                    "trak" -> mp4Track(::read, ::be, ::boxes, s2, e2, src.size)?.let { tracks.add(it) }
                    "udta" -> boxes(s2, e2) { type, first, last ->
                        if (type == "chpl") {
                            val table = if (chapterTableSeen) null else mp4Chapters(::read, first, last)
                            chapters = table.orEmpty()
                            if (table == null) partial = true
                            chapterTableSeen = true
                        }
                    }
                }
            }
        }
        return MediaTechnicalInfo("MP4", duration, tracks, partial, chapters = chapters)
    }

    /** Nero chapter list v1. Its starts are in 100 ns units and it records no end times. */
    private fun mp4Chapters(read: (Long, Int) -> ByteArray, first: Long, last: Long): List<MediaChapter>? {
        val length = last - first
        if (length !in 9L..(9L + MAX_CHAPTERS * (Long.SIZE_BYTES + 1 + 255))) return null
        val bytes = read(first, length.toInt())
        if (bytes.size.toLong() != length) return null
        val table = ByteBuffer.wrap(bytes)
        if (table.int != 0x01000000 || table.int != 0) return null
        val count = table.get().toInt() and 0xff
        if (count !in 1..MAX_CHAPTERS) return null
        val chapters = ArrayList<MediaChapter>(count)
        var preceding = -1L
        repeat(count) {
            if (table.remaining() < Long.SIZE_BYTES + 1) return null
            val start = table.long
            val titleLength = table.get().toInt() and 0xff
            if (start <= preceding || titleLength > table.remaining()) return null
            val encoded = ByteArray(titleLength).also { table.get(it) }
            val text = runCatching { encoded.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                ?: return null
            chapters += MediaChapter(start / 10_000, null, chapterTitle(text))
            preceding = start
        }
        return chapters.takeIf { !table.hasRemaining() }
    }

    // Only the declared sample table, never an estimate of file length or later movie fragments.
    private fun sampleTableSize(read: (Long, Int) -> ByteArray, start: Long, end: Long, fileSize: Long): Long? {
        if (end - start < 12) return null
        val header = ByteBuffer.wrap(read(start, 12))
        if (header.remaining() != 12 || header.int != 0) return null
        val fixed = header.int.toLong() and 0xffffffffL
        val count = header.int.toLong() and 0xffffffffL
        if (count == 0L) return null
        if (fixed > 0) return if (end - start == 12L && count <= fileSize / fixed) count * fixed else null
        if (count > 65536 || end - start != 12 + count * 4) return null
        val bytes = ByteBuffer.wrap(read(start + 12, count.toInt() * 4))
        if (bytes.remaining().toLong() != count * 4) return null
        var sum = 0L
        while (bytes.hasRemaining()) sum += bytes.int.toLong() and 0xffffffffL
        return sum.takeIf { it in 1..fileSize }
    }

    private fun mp4Track(read: (Long, Int) -> ByteArray, be: (ByteArray, Int, Int) -> Long,
                         boxes: (Long, Long, (String, Long, Long) -> Unit) -> Unit, s: Long, e: Long, fileSize: Long): MediaTrack? {
        var handler: String? = null; var lang: String? = null; var codec: String? = null
        var languageBoxCount = 0
        var extendedLanguage: String? = null
        var sampleDescriptionCount = 0
        var sizeTables = 0
        var sampleBytes: Long? = null
        var average: Long? = null
        var bitrateKind: TrackKind? = null
        var configuration: ByteArray? = null
        var w: Int? = null; var h: Int? = null; var ch: Int? = null; var rate: Int? = null
        boxes(s, e) { t, ts, te ->
            when (t) {
                "tkhd" -> read(maxOf(ts, te - 8), minOf(8L, te - ts).toInt()).let { b -> if (b.size == 8) { w = (be(b, 0, 4) shr 16).toInt(); h = (be(b, 4, 4) shr 16).toInt() } }
                "mdia" -> boxes(ts, te) { m, ms, me ->
                    when (m) {
                        "mdhd" -> read(ms, minOf(32L, me - ms).toInt()).let { b -> if (b.isNotEmpty()) {
                            val o = if (b[0].toInt() == 1) 28 else 20
                            if (b.size >= o + 2) { val p = be(b, o, 2).toInt()
                                val code = String(charArrayOf((((p shr 10) and 31) + 0x60).toChar(), (((p shr 5) and 31) + 0x60).toChar(), ((p and 31) + 0x60).toChar()))
                                lang = code.takeIf { it.all { c -> c in 'a'..'z' } && it != "und" } } } }
                        "elng" -> {
                            languageBoxCount++
                            extendedLanguage = if (languageBoxCount == 1 && me - ms in 7L..MAX_EXTENDED_LANGUAGE_BOX_BYTES.toLong()) {
                                mp4ExtendedLanguage(read(ms, (me - ms).toInt()))
                            } else null
                        }
                        "hdlr" -> read(ms, minOf(12L, me - ms).toInt()).let { b -> if (b.size >= 12) handler = String(b, 8, 4, Charsets.ISO_8859_1) }
                        "minf" -> boxes(ms, me) { n, ns, ne -> if (n == "stbl") boxes(ns, ne) { st, ss, se ->
                            if (st == "stsz" || st == "stz2") {
                                sizeTables++
                                sampleBytes = if (sizeTables == 1 && st == "stsz")
                                    sampleTableSize(read, ss, se, fileSize) else null
                            }
                            if (st == "stsd") {
                                average = null
                                sampleDescriptionCount++
                                configuration = null
                                val b = read(ss, minOf(64L, se - ss).toInt())
                                if (b.size >= 16 && be(b, 4, 4) > 0) {
                                    val entrySize = be(b, 8, 4)
                                    if (entrySize >= 8 && entrySize <= se - ss - 8) {
                                        codec = String(b, 12, 4, Charsets.ISO_8859_1)
                                        val configurationBox = videoConfigurationBox(codec)
                                        // Audio fields must be within this sample entry, not a sibling.
                                        if (entrySize >= 36 && b.size >= 44) {
                                            ch = be(b, 32, 2).toInt(); rate = (be(b, 40, 4) shr 16).toInt()
                                        }
                                        val children = when {
                                            configurationBox != null -> MP4_VISUAL_SAMPLE_CHILDREN
                                            codec == "mp4a" && b.size >= 44 && be(b, 24, 2) == 0L -> 36L
                                            else -> 0L
                                        }
                                        if (sampleDescriptionCount == 1 && be(b, 0, 4) == 0L && be(b, 4, 4) == 1L &&
                                            children > 0 && entrySize > children) {
                                            val entry = ss + 8
                                            var configurations = 0
                                            var rates = 0
                                            boxes(entry + children, entry + entrySize) { type, first, last ->
                                                if (type == "btrt") {
                                                    rates++
                                                    bitrateKind = if (children == 36L) TrackKind.AUDIO else TrackKind.VIDEO
                                                    average = if (rates == 1 && last - first == 12L) {
                                                        val data = read(first, 12)
                                                        if (data.size != 12) null else {
                                                            val maximum = be(data, 4, 4)
                                                            be(data, 8, 4).takeIf { it > 0 && (maximum == 0L || it <= maximum) }
                                                        }
                                                    } else null
                                                }
                                                if (type == configurationBox) {
                                                    configurations++
                                                    val length = last - first
                                                    configuration = if (configurations == 1 && length in 7L..MAX_VIDEO_CONFIGURATION_BYTES.toLong())
                                                        read(first, length.toInt()).takeIf { it.size.toLong() == length }
                                                    else null
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } }
                    }
                }
            }
        }
        val kind = when (handler) {
            "vide" -> TrackKind.VIDEO
            "soun" -> TrackKind.AUDIO
            "sbtl", "text", "subt", "clcp" -> TrackKind.SUBTITLE
            else -> TrackKind.OTHER
        }
        val language = extendedLanguage ?: lang
        val configurationBox = videoConfigurationBox(codec).takeIf { kind == TrackKind.VIDEO }
        return MediaTrack(kind, codec?.let(::mp4Codec), language,
            if (language == null) FactSource.MISSING else FactSource.DETECTED,
            width = w?.takeIf { kind == TrackKind.VIDEO && it in 1..20_000 }, height = h?.takeIf { kind == TrackKind.VIDEO && it in 1..20_000 },
            channels = ch?.takeIf { kind == TrackKind.AUDIO && it in 1..64 }, sampleRate = rate?.takeIf { kind == TrackKind.AUDIO && it in 1..1_000_000 },
            sampleTableBytes = sampleBytes,
            declaredAverageBps = average.takeIf { bitrateKind == kind },
            avcConfiguration = if (configurationBox == "avcC") avcConfiguration(configuration) else null,
            hevcConfiguration = if (configurationBox == "hvcC") readHevcConfiguration(configuration) else null)
    }

    private fun videoConfigurationBox(codec: String?) = when (codec) {
        "avc1", "avc3" -> "avcC"
        "hvc1", "hev1" -> "hvcC"
        else -> null
    }

    /** ISO/IEC 14496-15 AVCDecoderConfigurationRecord, without decoding video samples. */
    private fun avcConfiguration(bytes: ByteArray?): AvcConfigurationFacts? {
        if (bytes == null || bytes.size < 7) return null
        fun unsigned(index: Int) = bytes[index].toInt() and 255
        if (unsigned(0) != 1 || (unsigned(4) and 0xfc) != 0xfc || (unsigned(4) and 3) == 2 ||
            (unsigned(5) and 0xe0) != 0xe0) return null
        val profile = unsigned(1)
        val compatibility = unsigned(2)
        val level = unsigned(3)
        if (profile == 0 || level == 0) return null
        var position = 6
        fun parameterSets(count: Int, type: Int): Boolean {
            repeat(count) {
                if (bytes.size - position < 2) return false
                val length = (unsigned(position) shl 8) or unsigned(position + 1)
                position += 2
                if (length < 2 || length > bytes.size - position || (unsigned(position) and 0x9f) != type) return false
                if (type == 7 && (length < 4 || unsigned(position + 1) != profile ||
                        unsigned(position + 2) != compatibility || unsigned(position + 3) != level)) return false
                position += length
            }
            return true
        }
        val sps = unsigned(5) and 31
        if (sps == 0 || !parameterSets(sps, 7) || position == bytes.size) return null
        val pps = unsigned(position++)
        if (pps == 0 || !parameterSets(pps, 8)) return null
        if (position < bytes.size) {
            if (profile !in avcExtendedProfiles || bytes.size - position < 4 || (unsigned(position) and 0xfc) != 0xfc ||
                (unsigned(position + 1) and 0xf8) != 0xf8 || (unsigned(position + 2) and 0xf8) != 0xf8) return null
            position += 3
            if (!parameterSets(unsigned(position++), 13)) return null
        }
        return AvcConfigurationFacts(profile, compatibility, level).takeIf { position == bytes.size }
    }

    private fun mp4ExtendedLanguage(box: ByteArray): String? {
        // Version 0 and flags 0, followed by a single NUL-terminated language tag.
        if (box.size < 7 || (0 until 4).any { box[it] != 0.toByte() } || box.last() != 0.toByte()) return null
        val tag = String(box, 4, box.size - 5, Charsets.US_ASCII)
        return tag.takeIf { extendedLanguageTag.matches(it) && !it.substringBefore('-').equals("und", ignoreCase = true) }
    }

    private fun mp4Codec(fourcc: String): String = when (fourcc) {
        "avc1", "avc3" -> "H.264"; "hvc1", "hev1" -> "H.265"; "av01" -> "AV1"; "vp09" -> "VP9"; "mp4a" -> "AAC"; "ac-3" -> "AC-3"
        "ec-3" -> "E-AC-3"; "Opus" -> "Opus"; "fLaC" -> "FLAC"; ".mp3" -> "MP3"
        "tx3g" -> "Timed text"
        "wvtt" -> "WebVTT"
        "stpp" -> "TTML"
        "c608" -> "CEA-608"
        "c708" -> "CEA-708"
        else -> fourcc.filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { "unknown" }
    }

    /** Compact human summary, e.g. "H.264 1920×1080 · AAC 2.0 (eng), AC-3 5.1 (jpn) · Subtitles: eng, spa". */
    fun summary(info: MediaTechnicalInfo): String {
        fun chans(c: Int?) = when (c) { null -> null; 1 -> "mono"; 2 -> "2.0"; 6 -> "5.1"; 8 -> "7.1"; else -> "${c}ch" }
        fun lang(t: MediaTrack) = when (t.languageSource) { FactSource.DETECTED -> t.language; FactSource.CONTAINER_DEFAULT -> "eng?"; FactSource.MISSING -> "unknown" }
        val v = info.video.firstOrNull()?.let { listOfNotNull(it.codec, if (it.width != null && it.height != null) "${it.width}×${it.height}" else null).joinToString(" ") }
        val a = info.audio.joinToString(", ") { t -> listOfNotNull(t.codec, chans(t.channels)).joinToString(" ") + " (${lang(t)})" }.ifEmpty { null }
        val s = info.subtitles.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "Subtitles: ") { lang(it) ?: "unknown" }
        return listOfNotNull(v, a, s).joinToString(" · ").ifEmpty { "No tracks detected" }
    }
}
