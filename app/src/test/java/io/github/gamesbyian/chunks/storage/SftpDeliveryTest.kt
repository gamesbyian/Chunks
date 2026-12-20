package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.LocalSftpDelivery
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SftpDeliveryTest {
    private val pin = "SHA256:" + "A".repeat(43)

    @Test fun onlyAnAcknowledgedExclusiveCreateForTheSameFileAllowsResume() {
        val id = "a".repeat(32)
        val intent = LocalWebDavReceiptJournal.Pending(id, "b".repeat(64), "c".repeat(64),
            "copy-$id.bin", 10, "d".repeat(64), null)
        assertEquals(false, LocalSftpDelivery.resumable(intent, 10))
        for (tag in listOf("sftp-exclusive-create", "sftp-exclusive-create-0", "sftp-exclusive-create-2147483648")) {
            assertEquals(false, LocalSftpDelivery.resumable(intent.copy(etag = "\"$tag\""), 10))
        }
        val ack = intent.copy(etag = "\"sftp-exclusive-create-1001\"")
        assertEquals(true, LocalSftpDelivery.resumable(ack, 10))
        assertEquals(false, LocalSftpDelivery.resumable(ack, 11))
        assertEquals(false, LocalSftpDelivery.resumable(ack.copy(id = "f".repeat(32)), 10))
    }

    @Test fun bindsDestinationAndRejectsAmbiguousPathsAndWeakPins() {
        fun key(url: String, user: String = "one", fingerprint: String = pin) =
            SftpDelivery(url, user, fingerprint).identity()
        val url = "sftp://example.org/private"
        val expected = key(url)
        assertEquals(expected, key("sftp://example.org:22/private"))
        assertNotEquals(expected, key("sftp://example.org:2222/private"))
        assertNotEquals(expected, key(url, "two"))
        assertNotEquals(expected, key(url, fingerprint = "SHA256:" + "B".repeat(43)))
        assertNotEquals(expected, key("$url/other"))
        listOf("ftp://example.org/private", "sftp://user@example.org/private", "$url/..", "$url/%2f",
            "$url//a", "$url#other", "$url?other", "sftp://example.org/").forEach {
            assertThrows(IllegalArgumentException::class.java) { key(it) }
        }
        assertThrows(IllegalArgumentException::class.java) { key(url, fingerprint = "MD5:00") }
    }
}
