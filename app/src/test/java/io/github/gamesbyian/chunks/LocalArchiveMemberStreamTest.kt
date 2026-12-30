package io.github.gamesbyian.chunks

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class LocalArchiveMemberStreamTest {
    @Test fun discardedAndPartiallyReadMembersReuseOneBufferAndPreserveTheNextBoundary() {
        val discardBuffers = mutableListOf<ByteArray>()
        val bytes = object : ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5, 6, 7)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 2) discardBuffers.add(buffer)
                return super.read(buffer, offset, length)
            }
        }
        val archive = LocalArchiveMemberStream(bytes)
        assertTrue(archive.discard(2) { false })
        archive.member(3).use { member ->
            assertEquals(3, member.read())
            assertTrue(member.finish { false })
            assertEquals(-1, member.read())
        }
        assertEquals(2, discardBuffers.size)
        assertTrue(discardBuffers.first() === discardBuffers.last())
        assertArrayEquals(byteArrayOf(6, 7), archive.member(2).use { it.readBytes() })
    }

    @Test fun refusesCancellationTruncationAndAStalledSource() {
        val archive = LocalArchiveMemberStream(byteArrayOf(1).inputStream())
        assertFalse(archive.discard(1) { true })
        val member = archive.member(2)
        assertEquals(1, member.read())
        assertFalse(member.finish { false })

        val stalled = object : InputStream() {
            override fun read(): Int = error("Unexpected single-byte read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
        }
        assertFalse(LocalArchiveMemberStream(stalled).discard(1) { false })
    }
}
