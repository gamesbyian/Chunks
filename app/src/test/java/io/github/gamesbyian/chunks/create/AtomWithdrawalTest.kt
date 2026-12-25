package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Removal
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.storage.sha256
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O109: only a file whose bytes still match its own name is deleted, once, and only the server's word confirms it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AtomWithdrawalTest {
    private val files = sortedMapOf<String, ByteArray>()
    private val deletes = mutableListOf<String>()
    private var onDelete: () -> Unit = {}
    private var obeys = true

    private fun tag(name: String) = "\"${sha256(files.getValue(name)).take(16)}\""
    private fun hop(code: Int, content: String = "", bytes: ByteArray = content.toByteArray(), etag: String? = null) = object : TorrentLinkHop {
        override val status = code
        override val contentLength = bytes.size.toLong()
        override fun header(name: String) = if (name == "ETag") etag else null
        override fun body() = bytes.inputStream()
        override fun close() = Unit
    }
    private fun row(name: String, folder: Boolean) = "<D:response><D:href>/shares/$name</D:href><D:propstat><D:prop><D:resourcetype>" +
        (if (folder) "<D:collection/>" else "") + "</D:resourcetype>" + (files[name]?.let { "<D:getcontentlength>${it.size}</D:getcontentlength>" } ?: "") +
        "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    private fun status(rows: List<String>) = hop(207, "<D:multistatus xmlns:D=\"DAV:\">${rows.joinToString("")}</D:multistatus>")

    private val delivery = WebDavDelivery({ listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) }, object : TorrentLinkTransport {
        override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Anonymous")
        override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>): TorrentLinkHop {
            val name = uri.path.substringAfterLast('/')
            return files[name]?.let { hop(200, bytes = it, etag = tag(name)) } ?: hop(404)
        }
        override fun inspectDavCollection(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String, current: () -> Boolean) =
            status(listOf(row("", true)))
        override fun davCommand(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String, method: String,
                                headers: Map<String, String>, current: () -> Boolean): TorrentLinkHop {
            val name = uri.path.substringAfterLast('/')
            if (method == "PROPFIND") return if (headers["Depth"] == "1") status(listOf(row("", true)) + files.keys.map { row(it, false) })
                else if (name in files) status(listOf(row(name, false))) else hop(404)
            assertEquals("DELETE", method)
            onDelete()
            deletes += name
            if (headers["If-Match"] != tag(name)) return hop(412)
            if (obeys) files -= name
            return hop(204)
        }
    })
    private val place = delivery.inspect(requireNotNull(WebDavPlace.review("https://dav.example/shares/", "me", "secret"))) { true }

    private fun deliver(text: String) = "chunks-${sha256(text.toByteArray())}.atom".also { files[it] = text.toByteArray() }
    private fun only() = AtomWithdrawal.list(place) { true }.single()

    @Test fun onlyTheExactSnapshotIsDeletedAndEverythingElseStays() {
        files["chunks-notes.atom"] = byteArrayOf(1)
        files["other.atom"] = byteArrayOf(2)
        val name = deliver("<feed/>")
        assertEquals(name, only().name)
        assertEquals(Removal.REMOVED, AtomWithdrawal.remove(place, only()) { true })
        assertEquals(setOf("chunks-notes.atom", "other.atom"), files.keys.toSet())
        assertEquals(listOf(name), deletes)
    }

    @Test fun changedContentALostReplyOrAnIgnoredDeleteIsNeverCalledDone() {
        val name = deliver("<feed/>")
        val snapshot = only()
        files[name] = "<fead/>".toByteArray()
        assertEquals("someone else's bytes under this name", Removal.CHANGED, AtomWithdrawal.remove(place, snapshot) { true })
        assertTrue(deletes.isEmpty())
        deliver("<feed/>")
        onDelete = { files[name] = "<food/>".toByteArray() }
        assertEquals("changed after it was read", Removal.CHANGED, AtomWithdrawal.remove(place, snapshot) { true })
        assertTrue(name in files)
        deliver("<feed/>")
        onDelete = {}
        obeys = false
        assertEquals(Removal.UNCONFIRMED, AtomWithdrawal.remove(place, snapshot) { true })
        onDelete = { throw IOException("lost") }
        assertTrue(runCatching { AtomWithdrawal.remove(place, snapshot) { true } }.isFailure)
        val before = deletes.size
        onDelete = {}
        assertTrue(runCatching { AtomWithdrawal.remove(place, snapshot) { false } }.getOrNull() != Removal.REMOVED)
        assertEquals("a changed review sends nothing", before, deletes.size)
    }
}
