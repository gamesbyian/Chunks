package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.*
import org.junit.Assert.*
import org.junit.Test

class OggAudioHeadersTest {
    private fun bytes(ext: String) = javaClass.getResource("/inspection/quiet.$ext")!!.readBytes()

    @Test fun syntheticSilenceAgreesWithFfprobeAndOnlyHeaderPagesAreRead() {
        for (ext in listOf("ogg", "opus")) {
            val data = bytes(ext)
            val delegate = ByteArrayMediaByteSource(data)
            val first = if (ext == "ogg") 58 else 47
            val pageEnd = first + 27 + (data[first + 26].toInt() and 255)
            val samples = pageEnd + data.copyOfRange(first + 27, pageEnd).sumOf { it.toInt() and 255 }
            assertEquals("OggS", data.decodeToString(samples, samples + 4))
            val src = object : MediaByteSource by delegate {
                override fun read(offset: Long, length: Int): ByteArray {
                    check(offset + length <= samples)
                    return delegate.read(offset, length)
                }
            }
            val info = requireNotNull(MediaTrackInspector.inspect(src))
            assertNull(info.durationMs)
            assertTrue(info.partial)
            val track = info.audio.single()
            assertEquals(2, track.channels)
            assertEquals(if (ext == "ogg") "Vorbis" else "Opus", track.codec)
            assertEquals(if (ext == "ogg") 44100 else 48000, track.sampleRate)
            val tags = requireNotNull(EmbeddedTagReader.read(src))
            assertEquals(EmbeddedTagFormat.OGG, tags.format)
            assertEquals("Fixture ensemble", tags.artist)
            assertEquals("Sample collection", tags.album)
            assertEquals("Quiet", tags.title)
            assertEquals(2, tags.track)
        }
    }

    @Test fun checksumTruncationAndMalformedLacingFailClosed() {
        for (ext in listOf("ogg", "opus")) {
            for (index in listOf(5, 22, 26, 27, 30)) {
                val data = bytes(ext)
                data[index] = (data[index].toInt() xor 1).toByte()
                assertNull(MediaTrackInspector.inspect(ByteArrayMediaByteSource(data)))
                assertNull(EmbeddedTagReader.read(ByteArrayMediaByteSource(data)))
            }
            assertNull(EmbeddedTagReader.read(ByteArrayMediaByteSource(bytes(ext).copyOf(110))))
            val badComment = bytes(ext).apply { this[122] = (this[122].toInt() xor 1).toByte() }
            assertNull(EmbeddedTagReader.read(ByteArrayMediaByteSource(badComment)))
        }
    }
}
