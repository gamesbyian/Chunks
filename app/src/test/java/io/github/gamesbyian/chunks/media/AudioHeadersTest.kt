package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.inspection.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic silence encoded with FFmpeg. Reference values from ffprobe. */
class AudioHeadersTest {
    private fun bytes(ext: String) = javaClass.getResource("/inspection/silence.$ext")!!.readBytes()
    private fun inspect(data: ByteArray) = MediaTrackInspector.inspect(ByteArrayMediaByteSource(data))

    @Test fun streamInfoAndRiffAgreeWithReferenceWithoutReadingSamplePayloads() {
        for (extension in listOf("flac", "wav")) {
            val data = bytes(extension)
            var read = 0
            val delegate = ByteArrayMediaByteSource(data)
            val info = requireNotNull(MediaTrackInspector.inspect(object : MediaByteSource by delegate {
                override fun read(offset: Long, length: Int): ByteArray {
                    read += length
                    return delegate.read(offset, length)
                }
            }))
            assertTrue(read < 100)
            val track = info.audio.single()
            val flac = extension == "flac"
            assertEquals(if (flac) 1000L else 125L, info.durationMs)
            assertEquals(if (flac) 48000 else 8000, track.sampleRate)
            assertEquals(if (flac) 2 else 1, track.channels)
            assertEquals(if (flac) "FLAC" else "PCM", track.codec)
            assertEquals(16, track.audioBitDepth)
            assertEquals(FactSource.MISSING, track.languageSource)
        }
    }

    @Test fun refusesBadBlockSizesUnknownEncodingUnalignedDataAndTruncation() {
        assertNull(inspect(bytes("flac").apply { this[7] = 33 }))
        assertNull(inspect(bytes("flac").copyOf(42)))
        assertNull(inspect(bytes("wav").apply { this[20] = 55 }))
        assertNull(inspect(bytes("wav").apply { this[32] = 1 }))
        assertNull(inspect(bytes("wav").copyOf(80)))
    }
}
