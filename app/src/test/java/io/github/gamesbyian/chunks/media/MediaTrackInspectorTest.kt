package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.AvcConfigurationFacts
import io.github.gamesbyian.chunks.media.inspection.FactSource
import io.github.gamesbyian.chunks.media.inspection.HevcConfigurationFacts
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.inspection.MediaChapter
import io.github.gamesbyian.chunks.media.inspection.MediaTechnicalInfo
import io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector
import io.github.gamesbyian.chunks.media.inspection.TrackKind
import io.github.gamesbyian.chunks.media.inspection.VideoColourFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.gamesbyian.chunks.verifiedMediaSnapshot
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.storage.sha256
import java.util.concurrent.CancellationException
import kotlin.random.Random

/** Real ffmpeg (Lavf60.16.100) multi-track fixtures; expected values cross-checked with ffprobe. */
class MediaTrackInspectorTest {
    private fun bytes(n: String) = javaClass.classLoader!!.getResource("media-fixtures/embedded/$n")!!.readBytes()
    private fun inspect(n: String) = MediaTrackInspector.inspect(ByteArrayMediaByteSource(bytes(n)))!!

    @Test fun optionalParsersPropagateSourceCancellation() {
        fun cancelledSource() = object : MediaByteSource {
            override val size = 70_000L
            override fun read(offset: Long, length: Int): ByteArray {
                throw CancellationException("inspection cancelled")
            }
        }
        val readers = listOf<(MediaByteSource) -> Any?>(
            io.github.gamesbyian.chunks.media.inspection.EmbeddedTagReader::read,
            io.github.gamesbyian.chunks.media.inspection.MatroskaAttachmentReader::read,
            io.github.gamesbyian.chunks.media.inspection.ComicArchiveReader::read,
            io.github.gamesbyian.chunks.media.inspection.EpubReader::read
        )
        for (read in readers) assertThrows(CancellationException::class.java) { read(cancelledSource()) }

        var reads = 0
        val matroska = object : MediaByteSource {
            override val size = 70_000L
            override fun read(offset: Long, length: Int): ByteArray {
                if (++reads > 1) throw CancellationException("Matroska element cancelled")
                return byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()) + ByteArray(8)
            }
        }
        assertThrows(CancellationException::class.java) { MediaTrackInspector.inspect(matroska) }
        assertEquals(2, reads)
    }

    @Test fun aiffChecksTheExactPcmExtentWithoutReadingSamples() {
        val bytes = javaClass.getResource("/inspection/silence.aiff")!!.readBytes()
        val sample = requireNotNull(MediaTrackInspector.inspect(object : MediaByteSource {
            override val size = bytes.size.toLong()
            override fun read(offset: Long, length: Int): ByteArray {
                require(offset + length <= 54)
                return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            }
        }))
        assertEquals("AIFF", sample.container)
        assertEquals(10L, sample.durationMs)
        val audio = sample.audio.single()
        assertEquals("PCM", audio.codec)
        assertEquals(48000, audio.sampleRate)
        assertEquals(24, audio.audioBitDepth)
        assertEquals(2, audio.channels)
        // FORM extent, type, COMM length, channels, frames, precision, exponent, fractional rate,
        // SSND size, offset and block alignment.
        for (index in listOf(7, 11, 19, 21, 25, 27, 28, 37, 45, 49, 53)) {
            val broken = bytes.copyOf().apply { this[index] = (this[index].toInt() xor 1).toByte() }
            assertNull("changed byte $index", MediaTrackInspector.inspect(ByteArrayMediaByteSource(broken)))
        }
    }

    @Test fun waveSkipsAnOddPaddedChunkAndNeverReadsSampleBytes() {
        val headerSize = 54
        val sampleBytes = 1_600
        val bytes = java.nio.ByteBuffer.allocate(headerSize + sampleBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(headerSize + sampleBytes - 8).put("WAVE".toByteArray())
            .put("JUNK".toByteArray()).putInt(1).put(0x75.toByte()).put(0)
            .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000)
            .putShort(2).putShort(16).put("data".toByteArray()).putInt(sampleBytes)
        val source = object : MediaByteSource {
            override val size = bytes.capacity().toLong()
            override fun read(offset: Long, length: Int): ByteArray {
                require(offset + length <= headerSize && (offset + length <= 20 || offset >= 22))
                return bytes.array().copyOfRange(offset.toInt(), offset.toInt() + length)
            }
        }
        val result = requireNotNull(MediaTrackInspector.inspect(source))
        assertEquals("WAVE", result.container)
        assertEquals(100L, result.durationMs)
        assertEquals(8_000, result.audio.single().sampleRate)
        bytes.putInt(50, sampleBytes + 2)
        assertNull(MediaTrackInspector.inspect(source))
    }

    @Test fun matroskaTracksLanguagesAndDuration() {
        val i = inspect("tracks.mkv")
        assertEquals("Matroska", i.container)
        assertTrue("duration ${i.durationMs}", i.durationMs!! in 400..700)
        val v = i.video.single(); assertEquals("H.264", v.codec); assertEquals(320, v.width); assertEquals(180, v.height)
        assertEquals(listOf("AAC" to "eng", "AC-3" to "jpn"), i.audio.map { it.codec to it.language })
        assertEquals(listOf(2, 6), i.audio.map { it.channels }); assertEquals("Japanese 5.1", i.audio[1].name)
        assertEquals(listOf("eng", "spa"), i.subtitles.map { it.language }); assertEquals("SRT", i.subtitles[0].codec)
        assertEquals("H.264 320×180 · AAC 2.0 (eng), AC-3 5.1 (jpn) · Subtitles: eng, spa", MediaTrackInspector.summary(i))
    }

    @Test fun deliverySnapshotUsesOneReadAndRefusesSameSizeChangesOrLostPermission() {
        val data = bytes("tracks.mp4")
        val record = LocalWebDavReceiptJournal.Pending("a".repeat(32), "b".repeat(64), "c".repeat(64),
            "fixture.bin", data.size.toLong(), sha256(data), null)
        var reads = 0
        val snapshot = requireNotNull(verifiedMediaSnapshot(record, { true }) { reads++; data })
        assertEquals(9427L, MediaTrackInspector.inspect(snapshot)?.video?.single()?.sampleTableBytes)
        assertEquals(155L, MediaTrackInspector.inspect(snapshot)?.audio?.single()?.sampleTableBytes)
        assertEquals(1, reads)
        assertNull(verifiedMediaSnapshot(record, { true }) { data.reversedArray() })
        assertNull(verifiedMediaSnapshot(record, { false }) { error("Revoked") })
        assertNull(verifiedMediaSnapshot(record.copy(size = 8388609), { true }) { error("Oversize") })
        var active = true
        assertNull(verifiedMediaSnapshot(record, { active }) { active = false; data })
    }

    @Test fun mp4SampleTablesAndDeclaredRatesRemainTrackSpecific() {
        val info = inspect("tracks.mp4")
        // Independently summed packet lengths from ffprobe.
        assertEquals(9427L, info.video.single().sampleTableBytes)
        assertEquals(155L, info.audio.single().sampleTableBytes)
        assertEquals(150832L, info.video.single().declaredAverageBps)
        assertEquals(2369L, info.audio.single().declaredAverageBps)
        assertNull(inspect("hevc-main.mp4").video.single().declaredAverageBps)
        val damaged = bytes("tracks.mp4")
        val view = java.nio.ByteBuffer.wrap(damaged)
        val raw = String(damaged, Charsets.ISO_8859_1)
        view.putInt(raw.indexOf("stsz") + 12, -1)
        view.putInt(raw.indexOf("btrt") + 8, 1)
        val changed = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(damaged)))
        assertNull(changed.video.single().sampleTableBytes)
        assertNull(changed.video.single().declaredAverageBps)
        assertEquals(info.audio, changed.audio)
    }

    @Test fun realMatroskaAndMp4KeepAvcIndicationsOnTheExactVideoTrack() {
        for ((name, level) in listOf("tracks.mkv" to 11, "tracks.mp4" to 22)) {
            val info = inspect(name)
            assertEquals(AvcConfigurationFacts(244, 0, level), info.video.single().avcConfiguration)
            assertTrue((info.audio + info.subtitles).all { it.avcConfiguration == null })
        }
    }

    @Test fun contradictoryAvcConfigurationLeavesTheIndependentVideoFactsReadable() {
        for ((name, level) in listOf("tracks.mkv" to 11, "tracks.mp4" to 22)) {
            val altered = bytes(name)
            val prefix = byteArrayOf(1, 244.toByte(), 0, level.toByte(), 255.toByte(), 225.toByte())
            val records = (0..altered.size - prefix.size).filter { offset ->
                prefix.indices.all { altered[offset + it] == prefix[it] }
            }
            val offset = records.single()
            // Change the record's profile indication while leaving the contained SPS header intact.
            altered[offset + 1] = 100.toByte()
            val info = MediaTrackInspector.inspect(ByteArrayMediaByteSource(altered))!!
            assertEquals("H.264", info.video.single().codec)
            assertNull(info.video.single().avcConfiguration)
            assertTrue(info.audio.isNotEmpty())
        }
    }

    @Test fun realHevcMp4AndMatroskaKeepTheirOwnProfileCompatibilityAndLevel() {
        val mp4 = inspect("hevc-main.mp4").video.single()
        val matroska = inspect("hevc-main10.mkv").video.single()
        assertEquals("H.265", mp4.codec)
        assertEquals("H.265", matroska.codec)
        assertEquals(HevcConfigurationFacts(0, 1, false, 0x60000000, 63), mp4.hevcConfiguration)
        assertEquals(HevcConfigurationFacts(0, 2, false, 0x20000000, 90), matroska.hevcConfiguration)
        assertNull(mp4.avcConfiguration)
        assertNull(matroska.avcConfiguration)
        assertNull(inspect("tracks.mkv").video.single().hevcConfiguration)
    }

    @Test fun aContradictoryOrTruncatedHevcRecordCannotProduceAHeaderClaim() {
        val original = bytes("hevc-main.mp4")
        val type = "hvcC".encodeToByteArray()
        val record = original.indices.single { at -> at >= 4 && at + type.size <= original.size &&
            type.indices.all { original[at + it] == type[it] } } + type.size
        val contradictions = listOf(
            original.copyOf().apply { this[record + 12] = 90 },
            original.copyOf().apply { this[record + 22] = 127 },
            original.copyOf().apply { this[record + 21] = 2 },
            original.copyOf().apply { this[record + 27] = 127 }
        )
        for (changed in contradictions) {
            val video = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(changed))).video.single()
            assertEquals("H.265", video.codec)
            assertNull(video.hevcConfiguration)
        }
    }

    @Test fun matroskaReportsOnlyTheVideosDeclaredFrameDuration() {
        val tracks = inspect("tracks.mkv")
        assertEquals(100_000_000L, tracks.video.single().defaultFrameDurationNs)
        assertTrue(tracks.audio.all { it.defaultFrameDurationNs == null })
        assertTrue(tracks.subtitles.all { it.defaultFrameDurationNs == null })
        assertEquals(200_000_000L, inspect("pq-colour.mkv").video.single().defaultFrameDurationNs)
        assertNull(inspect("tracks.mp4").video.single().defaultFrameDurationNs)
    }

    @Test fun absentOrZeroMatroskaDefaultDurationDoesNotInventVideoTiming() {
        val file = bytes("tracks.mkv")
        val element = byteArrayOf(0x23, 0xe3.toByte(), 0x83.toByte(), 0x84.toByte(), 0x05, 0xf5.toByte(), 0xe1.toByte(), 0x00)
        val video = file.indices.single { at -> at + element.size <= file.size &&
            element.indices.all { file[at + it] == element[it] } }
        val absent = file.copyOf().apply { this[video + 2] = 0x84.toByte() }
        val zero = file.copyOf().apply { fill(0, video + 4, video + element.size) }
        val absentInfo = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(absent)))
        assertTrue(!absentInfo.partial)
        assertNull(absentInfo.video.single().defaultFrameDurationNs)
        val invalidInfo = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(zero)))
        assertTrue(invalidInfo.partial)
        assertNull(invalidInfo.video.single().defaultFrameDurationNs)
        assertEquals("H.264", invalidInfo.video.single().codec)
    }

    @Test fun reportsRealMatroskaChapterBoundariesAndUnicodeTitles() {
        // ffprobe reports 0–200 ms and 200–450 ms for this ffmpeg remux of the synthetic track fixture.
        val info = inspect("chapters.mkv")
        assertEquals(listOf(MediaChapter(0, 200, "Ouverture café"), MediaChapter(200, 450, "Second movement")),
            info.chapters)
        assertEquals(2, info.subtitles.size)
        assertTrue(inspect("tracks.mkv").chapters.isEmpty())
    }

    @Test fun matroskaKeepsForcedAndHearingImpairedFlagsWithTheirExactSubtitleTracks() {
        val info = inspect("subtitle-dispositions.mkv")
        assertEquals(listOf("eng", "spa"), info.subtitles.map { it.language })
        assertEquals(listOf(true, null), info.subtitles.map { it.forcedSubtitle })
        assertEquals(listOf(null, true), info.subtitles.map { it.hearingImpairedSubtitle })
        assertTrue(inspect("tracks.mkv").subtitles.all { it.forcedSubtitle != true && it.hearingImpairedSubtitle != true })
        assertNull(inspect("tracks.mp4").video.single().forcedSubtitle)
    }

    @Test fun malformedMatroskaSubtitleFlagDoesNotCreateAForcedOrHearingImpairedClaim() {
        val fixture = bytes("subtitle-dispositions.mkv")
        val flag = fixture.indices.single { at ->
            at + 3 < fixture.size && fixture[at] == 0x55.toByte() && fixture[at + 1] == 0xaa.toByte() &&
                fixture[at + 2] == 0x81.toByte() && fixture[at + 3] == 1.toByte()
        }
        fixture[flag + 3] = 2
        val info = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(fixture)))
        assertTrue(info.partial)
        assertNull(info.subtitles.first().forcedSubtitle)
        assertEquals(true, info.subtitles.last().hearingImpairedSubtitle)
    }

    @Test fun matroskaColourReportsObservedPqAndBt2020WithoutGuessingBitDepth() {
        // A synthetic HEVC Main 10 stream, remuxed so ffprobe also sees explicit container colour.
        val info = inspect("pq-colour.mkv")
        assertEquals(VideoColourFacts(matrix = 9, bitsPerChannel = null, range = 1, transfer = 16,
            primaries = 9), info.video.single().colour)
        assertNull(inspect("tracks.mkv").video.single().colour?.transfer)
    }

    @Test fun duplicateMatroskaTransferCodeIsWithheld() {
        val fixture = bytes("pq-colour.mkv")
        val primaries = fixture.indices.single { it + 3 < fixture.size &&
            fixture[it] == 0x55.toByte() && fixture[it + 1] == 0xBB.toByte() &&
            fixture[it + 2] == 0x81.toByte() && fixture[it + 3] == 9.toByte() }
        fixture[primaries + 1] = 0xBA.toByte()
        val info = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(fixture)))
        assertTrue(info.partial)
        assertNull(info.video.single().colour)
    }

    @Test fun reportsRealMp4ChapterStartsWithoutInventingEndTimes() {
        val info = inspect("chapters.mp4")
        assertEquals(listOf(MediaChapter(0, null, "Ouverture café"), MediaChapter(200, null, "Second movement")),
            info.chapters)
        assertTrue(inspect("tracks.mp4").chapters.isEmpty())
    }

    @Test fun anMp4ChapterTitleCannotReadPastItsBox() {
        val fixture = bytes("chapters.mp4")
        val table = fixture.indices.single { offset ->
            offset + 4 <= fixture.size && String(fixture, offset, 4, Charsets.US_ASCII) == "chpl"
        }
        fixture[table + 4 + 9 + Long.SIZE_BYTES] = 0xff.toByte()
        val info = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(fixture)))
        assertTrue(info.partial)
        assertTrue(info.chapters.isEmpty())
        assertEquals("H.264", info.video.single().codec)
    }

    @Test fun mp4TracksWithIsoLanguage() {
        val i = inspect("tracks.mp4")
        assertEquals("MP4", i.container); assertTrue(i.durationMs!! in 400..700)
        assertEquals("H.264", i.video.single().codec); assertEquals(640, i.video.single().width); assertEquals(360, i.video.single().height)
        val a = i.audio.single(); assertEquals("AAC", a.codec); assertEquals("fra", a.language); assertEquals(2, a.channels); assertEquals(44100, a.sampleRate)
    }

    @Test fun absentLanguageIsNeverPresentedAsKnownEnglish() {
        val i = inspect("nolang.mkv")
        val v = i.video.single()
        // ffmpeg writes "und" or omits the element; either way the summary must not claim a verified language.
        assertTrue(v.languageSource != FactSource.DETECTED || v.language != "eng")
        assertTrue(MediaTrackInspector.summary(i).startsWith("H.264 320×240"))
    }

    @Test fun truncatedMp4HandlerCannotReadItsSiblingAsTrackKind() {
        fun box(type: String, body: ByteArray): ByteArray =
            java.nio.ByteBuffer.allocate(8 + body.size).putInt(8 + body.size)
                .put(type.toByteArray(Charsets.ISO_8859_1)).put(body).array()
        val shortHandler = box("hdlr", ByteArray(0))
        // The next atom's body begins at +8 after hdlr's empty body.
        // An unconstrained 12-byte read interprets "vide" as the handler.
        val sibling = box("free", "vide".toByteArray())
        val file = box("ftyp", ByteArray(8)) +
            box("moov", box("trak", box("mdia", shortHandler + sibling)))
        val result = requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(file)))
        assertTrue(result.video.isEmpty())
        assertEquals(TrackKind.OTHER, result.tracks.single().kind)
    }

    @Test fun mp4AndQuickTimeReportSubtitleFormatAndExactExtendedLanguage() {
        val first = inspectMp4TimedText("clcp", "c608", "und", ByteArray(4) + "es-419\u0000".toByteArray())
        val track = first.subtitles.single()
        assertEquals("CEA-608", track.codec)
        assertEquals("es-419", track.language)
        assertEquals(FactSource.DETECTED, track.languageSource)
        assertEquals("Subtitles: es-419", MediaTrackInspector.summary(first))

        val absent = inspectMp4TimedText("clcp", "c708", "und").subtitles.single()
        assertEquals("CEA-708", absent.codec)
        assertEquals(FactSource.MISSING, absent.languageSource)
        assertEquals("TTML", inspectMp4TimedText("subt", "stpp", "fra").subtitles.single().codec)
        assertTrue(inspectMp4TimedText("hint", "c608", "eng").subtitles.isEmpty())
    }

    @Test fun malformedOrDuplicateMp4ExtendedLanguageKeepsTheIndependentMediaHeader() {
        fun elng(value: String) = ByteArray(4) + value.toByteArray()
        val malformed = listOf(elng("en-US"), elng("en\u0000-US\u0000"), elng("und-x-test\u0000"),
            elng("a".repeat(100) + "\u0000"), byteArrayOf(1, 0, 0, 0) + "fr-CA\u0000".toByteArray())
        malformed.forEach {
            assertEquals("fra", inspectMp4TimedText("sbtl", "tx3g", "fra", it).subtitles.single().language)
        }
        assertEquals("eng", inspectMp4TimedText("sbtl", "wvtt", "eng",
            elng("es-419\u0000"), elng("pt-BR\u0000")).subtitles.single().language)
    }

    private fun inspectMp4TimedText(
        handler: String, codec: String, language: String, vararg extendedLanguages: ByteArray
    ): MediaTechnicalInfo {
        fun box(kind: String, body: ByteArray): ByteArray = java.nio.ByteBuffer.allocate(8 + body.size)
            .putInt(8 + body.size).put(kind.toByteArray(Charsets.US_ASCII)).put(body).array()
        val packed = ((language[0].code - 96) shl 10) or ((language[1].code - 96) shl 5) or (language[2].code - 96)
        val mdhd = box("mdhd", java.nio.ByteBuffer.allocate(24).putShort(20, packed.toShort()).array())
        val hdlr = box("hdlr", ByteArray(8) + handler.toByteArray(Charsets.US_ASCII))
        val description = java.nio.ByteBuffer.allocate(24).putInt(0).putInt(1).putInt(16)
            .put(codec.toByteArray(Charsets.US_ASCII)).array()
        val minf = box("minf", box("stbl", box("stsd", description)))
        val extended = extendedLanguages.fold(ByteArray(0)) { result, bytes -> result + box("elng", bytes) }
        val movie = box("ftyp", "qt  ".toByteArray() + ByteArray(4)) +
            box("moov", box("trak", box("mdia", mdhd + extended + hdlr + minf)))
        return requireNotNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(movie)))
    }

    @Test fun nonContainersAndHostileInputAreBounded() {
        assertNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(bytes("cover.jpg"))))
        assertNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(ByteArray(0))))
        val rnd = Random(1302)
        for (n in listOf("tracks.mkv", "tracks.mp4", "chapters.mkv", "chapters.mp4")) {
            val good = bytes(n)
            for (cut in listOf(4, 8, 40, good.size / 4, good.size / 2)) MediaTrackInspector.inspect(ByteArrayMediaByteSource(good.copyOf(cut)))
            repeat(400) {
                val bad = good.copyOf(); repeat(rnd.nextInt(1, 16)) { bad[rnd.nextInt(bad.size)] = rnd.nextInt(256).toByte() }
                var read = 0L
                val src = object : MediaByteSource {
                    override val size = bad.size.toLong()
                    override fun read(offset: Long, length: Int): ByteArray { read += length; return ByteArrayMediaByteSource(bad).read(offset, length) }
                }
                MediaTrackInspector.inspect(src)
                assertTrue("read budget $read", read <= MediaTrackInspector.READ_BUDGET)
            }
        }
        // A 1 TB claimed size in a huge virtual file stays within the read budget.
        val claim = object : MediaByteSource {
            override val size = 1L shl 40
            override fun read(offset: Long, length: Int) = if (offset < 64) bytes("tracks.mkv").copyOfRange(offset.toInt(), minOf(64, offset.toInt() + length)) else ByteArray(length)
        }
        MediaTrackInspector.inspect(claim)
    }
}
