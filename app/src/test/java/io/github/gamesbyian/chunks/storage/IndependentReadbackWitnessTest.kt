package io.github.gamesbyian.chunks.storage

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IndependentReadbackWitnessTest {
    @Test fun exactFreshByteStreamHashesIndependently() {
        val result = IndependentReadbackWitness.sha256ByIdentity(3, { ByteArrayInputStream("abc".toByteArray()) })
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", result)
    }

    @Test fun hashingARetainedPrefixLeavesTheStreamAtTheFirstRemainingByte() {
        val input = ByteArrayInputStream("abc remaining".encodeToByteArray())
        val digest = MessageDigest.getInstance("SHA-256")
        assertTrue(digest.updatePrefix(input, 3) { true })
        assertEquals(sha256("abc".encodeToByteArray()), digest.digest().toHexString())
        assertEquals(" remaining", input.readBytes().decodeToString())
    }

    @Test fun absenceShortReadGrowthAndCancellationCannotWitness() {
        assertNull(IndependentReadbackWitness.sha256ByIdentity(1, { null }))
        assertNull(IndependentReadbackWitness.sha256ByIdentity(4, { ByteArrayInputStream("abc".toByteArray()) }))
        assertNull(IndependentReadbackWitness.sha256ByIdentity(2, { ByteArrayInputStream("abc".toByteArray()) }))
        assertNull(IndependentReadbackWitness.sha256ByIdentity(3, { ByteArrayInputStream("abc".toByteArray()) }, { true }))
    }

    @Test fun stalledStreamNeverBecomesVerified() {
        val stalled = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertNull(IndependentReadbackWitness.sha256ByIdentity(1, { stalled }))
    }
    @Test fun revocationDuringEofCannotSettleACompleteRead() {
        var cancelled = false
        val input = object : ByteArrayInputStream(byteArrayOf(1)) {
            override fun read(): Int {
                cancelled = true
                return super.read()
            }
        }
        assertNull(IndependentReadbackWitness.sha256ByIdentity(1, { input }) { cancelled })
    }
}
