package io.github.gamesbyian.chunks

import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryVerificationWatchTest {
    @Test fun waitingWithoutEvidenceIsBoundedButQueuedAndActiveChecksRenewTheWindow() {
        val clock = TestTimeSource()
        val messages = mutableListOf<String>()
        val watch = RecoveryVerificationWatch({ messages += it }, clock)
        assertTrue(watch.awaitingEvidence())
        clock += 10.seconds
        assertFalse(watch.awaitingEvidence())
        assertEquals(1, messages.size)
        repeat(2) {
            clock += 1.hours
            watch.queued()
        }
        assertEquals(2, messages.size)
        repeat(2) {
            clock += 1.hours
            watch.checking()
        }
        assertEquals(3, messages.size)
        assertTrue(watch.awaitingEvidence())
        clock += 10.seconds
        assertFalse(watch.awaitingEvidence())
    }
}
