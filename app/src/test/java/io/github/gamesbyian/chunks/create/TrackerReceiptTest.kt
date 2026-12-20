package io.github.gamesbyian.chunks.create

import java.time.Instant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrackerReceiptTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun observationSurvivesReopenWithoutAnInvitationOrStaleDeletion() {
        val dir = folder.newFolder()
        val first = TrackerReceipt("f".repeat(40), "192.168.1.3", 23456, Instant.now(), true, false, true)
        assertTrue(TrackerReceipt.replace(dir, null, first))
        assertEquals(first, TrackerReceipt.read(dir))
        assertTrue(first.summary().contains("uncertain"))
        val encoded = dir.listFiles()!!.single().readText()
        assertFalse(encoded.contains("announce"))
        assertFalse(encoded.contains("magnet"))
        assertFalse(first.toString().contains(first.address))
        val next = first.copy(sent = true)
        assertTrue(TrackerReceipt.replace(dir, first, next))
        assertFalse(TrackerReceipt.replace(dir, first, null))
        assertEquals(next, TrackerReceipt.read(dir))
        assertTrue(TrackerReceipt.replace(dir, next, null))
        assertNull(TrackerReceipt.read(dir))
        assertThrows(IllegalArgumentException::class.java) { next.copy(address = "192.168.1.3/announce/secret") }
    }
}
