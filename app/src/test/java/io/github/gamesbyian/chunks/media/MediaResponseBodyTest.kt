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

    @Test fun providerFailureKeepsItsTypedBackoffWithoutOpeningAnErrorBody() {
        var authorized = true
        fun checkCurrent() {
            if (!authorized) throw MediaHttpException(MediaHttpFailure.BLOCKED_HOST, "Revoked")
        }
        fun settle() = completeMediaResponse(429, "https://example.test", Long.MAX_VALUE, 10,
            header = { if (it == "retry-after") "45" else error("Unneeded response header") },
            openBody = { error("Provider error bodies are never consumed") }, checkCurrent = ::checkCurrent)

        val response = settle()
        assertEquals(429, response.status)
        assertEquals("45", response.header("Retry-After"))
        assertArrayEquals(byteArrayOf(), response.body)
        authorized = false
        assertEquals(MediaHttpFailure.BLOCKED_HOST, assertThrows(MediaHttpException::class.java) { settle() }.failure)
    }

    @Test fun revocationDuringAReadPreventsFurtherReadsAndSettledResults() {
        for (firstRead in listOf(1, -1)) {
            var allowed = true
            var calls = 0
            var now = 0L
            val input = object : InputStream() {
                override fun read(): Int = error("Unexpected single-byte read")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    calls++
                    allowed = false
                    now += 500_000_000L
                    return firstRead
                }
            }
            val failure = assertThrows(MediaHttpException::class.java) {
                readMediaBody(input, -1, 10, nowNanos = { now }) {
                    if (!allowed) throw MediaHttpException(MediaHttpFailure.BLOCKED_HOST, "Revoked")
                }
            }
            assertEquals(MediaHttpFailure.BLOCKED_HOST, failure.failure)
            assertEquals(1, calls)
        }
    }

    @Test fun fastChunksShareARequestAuthorityCheckUntilEof() {
        var checks = 0
        val bytes = ByteArray(100_000)
        assertArrayEquals(bytes, readMediaBody(bytes.inputStream(), -1, bytes.size, nowNanos = { 0L }) { checks++ })
        assertEquals(2, checks)
    }

    @Test fun aStalledInputFailsInsteadOfKeepingTheConnectionBusy() {
        val stalled = object : InputStream() {
            override fun read(): Int = error("Unexpected single-byte read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
        }
        assertThrows(IOException::class.java) { readMediaBody(stalled, -1, 1000) }
    }
}
