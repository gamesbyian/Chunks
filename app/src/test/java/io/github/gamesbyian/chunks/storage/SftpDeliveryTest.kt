package io.github.gamesbyian.chunks.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SftpDeliveryTest {
    private val pin = "SHA256:" + "A".repeat(43)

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
