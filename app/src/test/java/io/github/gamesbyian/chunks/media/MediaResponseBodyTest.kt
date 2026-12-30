package io.github.gamesbyian.chunks.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.io.InputStream

class MediaResponseBodyTest {
    @Test fun declaredLengthAndActualBytesUseTheSameInclusiveLimit() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        checkMediaBodyLength(bytes.size.toLong(), bytes.size)
        assertArrayEquals(bytes, readMediaBody(bytes.inputStream(), -1, bytes.size))
        assertArrayEquals(byteArrayOf(), readMediaBody(byteArrayOf().inputStream(), 0, 0))
        val declared = assertThrows(MediaHttpException::class.java) {
            checkMediaBodyLength(Long.MAX_VALUE, bytes.size)
        }
        val streamed = assertThrows(MediaHttpException::class.java) {
            readMediaBody(bytes.inputStream(), 1, bytes.size - 1)
        }
        assertEquals(MediaHttpFailure.TOO_LARGE, declared.failure)
        assertEquals(declared.failure, streamed.failure)
    }

    @Test fun revocationDuringAReadPreventsFurtherReadsAndSettledResults() {
        for (firstRead in listOf(1, -1)) {
            var allowed = true
            var calls = 0
            val input = object : InputStream() {
                override fun read(): Int = error("Unexpected single-byte read")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    calls++
                    allowed = false
                    return firstRead
                }
            }
            val failure = assertThrows(MediaHttpException::class.java) {
                readMediaBody(input, -1, 10) {
                    if (!allowed) throw MediaHttpException(MediaHttpFailure.BLOCKED_HOST, "Revoked")
                }
            }
            assertEquals(MediaHttpFailure.BLOCKED_HOST, failure.failure)
            assertEquals(1, calls)
        }
    }

    @Test fun aStalledInputFailsInsteadOfKeepingTheConnectionBusy() {
        val stalled = object : InputStream() {
            override fun read(): Int = error("Unexpected single-byte read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
        }
        assertThrows(IOException::class.java) { readMediaBody(stalled, -1, 1000) }
    }
}
