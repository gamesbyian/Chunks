package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.*
import org.junit.Assert.*
import org.junit.Test

class Mp3HeadersTest {
    private fun silence(hz: Int) = javaClass.getResource("/inspection/quiet-$hz.mp3")!!.readBytes()

    @Test fun ffmpegSilenceMatchesFfprobeWithAndWithoutId3() {
        for (hz in listOf(44100, 22050, 11025)) {
            val bytes = silence(hz)
            for (start in listOf(0, 63)) {
                val delegate = ByteArrayMediaByteSource(bytes.copyOfRange(start, bytes.size))
                var read = 0
                val source = object : MediaByteSource by delegate {
                    override fun read(offset: Long, length: Int): ByteArray {
                        read += length
                        return delegate.read(offset, length)
                    }
                }
                val info = requireNotNull(MediaTrackInspector.inspect(source))
                assertTrue(info.partial)
                assertNull(info.durationMs)
                assertEquals("MP3", info.audio.single().codec)
                assertEquals(hz, info.audio.single().sampleRate)
                assertEquals(if (hz == 44100) 2 else 1, info.audio.single().channels)
                assertEquals(24, read)
            }
        }
    }

    @Test fun rejectMalformedSizeReservedValuesTruncationAndInconsistentSecondFrame() {
        val bytes = silence(44100)
        fun inspect(data: ByteArray) = MediaTrackInspector.inspect(ByteArrayMediaByteSource(data))
        assertNull(inspect(bytes.copyOf(63 + 417 * 2 + 4)))
        for ((at, value) in listOf(9 to 128, 64 to 0xff, 65 to 0xf0, 65 to 0x9c,
            480 to 0, 482 to 0x94, 483 to 0xc0)) {
            assertNull(inspect(bytes.copyOf().also { it[at] = value.toByte() }))
        }
    }
}
