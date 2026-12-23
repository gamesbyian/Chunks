package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Folder delivery must read what other servers answer, not only the disposable test server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebDavEntryTest {
    private val asked = mutableListOf<String>()
    private var status = 207
    private var href = ""
    private var type = "<d:collection/>"
    private val delivery = WebDavDelivery({ listOf(InetAddress.getByName("93.184.216.34")) }, object : TorrentLinkTransport {
        override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Not used")
        override fun davCommand(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                                method: String, headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop {
            asked += uri.rawPath
            val xml = ("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>$href</d:href>" +
                "<d:propstat><d:prop><d:resourcetype>$type</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status>" +
                "</d:propstat></d:response></d:multistatus>").encodeToByteArray()
            val answer = this@WebDavEntryTest.status
            return object : TorrentLinkHop {
                override val status = answer
                override val contentLength = xml.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = xml.inputStream()
                override fun close() = Unit
            }
        }
    })
    private val place = requireNotNull(WebDavPlace.review("https://dav.example/files/", "fixture", "secret"))
    private val name = "Am\u00e9lie & (1) 100% #2;?"

    private fun read() = delivery.entry(place, listOf(name)) { true }

    @Test fun otherSpellingsOfTheSameAddressAreRecognised() {
        // Lowercase hex, escaped punctuation and an XML entity are all the same folder.
        for (spelling in listOf("/files/Am%c3%a9lie%20%26%20%281%29%20100%25%20%232%3b%3f/",
            "/files/Am%C3%A9lie%20&amp;%20(1)%20100%25%20%232;%3F")) {
            href = spelling
            assertEquals(spelling, WebDavDelivery.Entry.FOLDER, read())
        }
        assertEquals("/files/Am%C3%A9lie%20%26%20%281%29%20100%25%20%232%3B%3F", asked.first())
        type = ""
        assertEquals(WebDavDelivery.Entry.FILE, read())
        status = 404
        assertNull(read())
    }

    @Test fun anAnswerThatCannotBeReadIsNeverTakenAsAFileAndAForbiddenOneIsNotASignIn() {
        href = "/files/other"
        assertThrows(IOException::class.java) { read() }
        status = 401
        assertThrows(WebDavDelivery.SignInRefused::class.java) { read() }
        status = 403
        assertThrows(SftpFolderDelivery.Conflict::class.java) { read() }
    }
}
