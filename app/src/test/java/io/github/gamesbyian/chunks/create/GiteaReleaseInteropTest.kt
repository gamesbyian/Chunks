package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Disposable Gitea with ROOT_URL=https://git.example.test/ and an initialized public chunksfixture/share.
 * Only the fixture editor gets a test password. Both Android readers use anonymous HTTP on loopback. */
class GiteaReleaseInteropTest {
    @Test fun publisherAndRecipientAgreeOnLiveReleaseThenDetectEditAndWithdrawal() {
        val password = System.getenv("CHUNKS_GITEA_FIXTURE_PASSWORD").orEmpty()
        assumeTrue("Requires disposable Gitea on 127.0.0.1:3300", password.isNotEmpty())
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5)).build()
        val loopback = "http://127.0.0.1:3300"
        val author = "chunksfixture"
        val repo = "https://git.example.test/$author/share"
        val base = "/api/v1/repos/$author/share/releases"
        val tag = "chunks-${java.util.UUID.randomUUID()}"
        val url = "$repo/releases/tag/$tag"
        val request = TorrentMetainfoBuilder.Request("file.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("file.bin"), 4L) { "data".byteInputStream() }
        ), trackerTiers = emptyList(), private = false)
        val entry = PublicShareManifest.review(TorrentMetainfoBuilder.build(request), false,
            "Release", "Summary", Instant.EPOCH)
        val body = PublicReleaseListing.body(entry)
        fun edit(content: String, id: Long? = null, draft: Boolean = false): Long {
            val data = JSONObject().put("tag_name", tag).put("name", entry.title)
                .put("body", content).put("draft", draft).toString()
            val auth = Base64.getEncoder().encodeToString("$author:$password".encodeToByteArray())
            val path = if (id == null) base else "$base/$id"
            val call = HttpRequest.newBuilder(URI(loopback + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Basic $auth").header("Content-Type", "application/json")
                .method(if (id == null) "POST" else "PATCH", HttpRequest.BodyPublishers.ofString(data)).build()
            val response = client.send(call, HttpResponse.BodyHandlers.ofString())
            assertEquals(if (id == null) 201 else 200, response.statusCode())
            val result = JSONObject(response.body())
            assertEquals(tag, result.getString("tag_name"))
            return result.getLong("id").also { if (id != null) assertEquals(id.toLong(), it) }
        }
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("unexpected")
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                require(uri.scheme == "https" && uri.host == "git.example.test" &&
                    (uri.path.startsWith(base) || uri.path.startsWith("/api/v1/repos/publisher/shares/releases")))
                assertEquals(setOf("Accept", "Cache-Control"), headers.keys)
                val call = HttpRequest.newBuilder(URI(loopback + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")))
                    .timeout(Duration.ofMillis(timeoutMs.toLong()))
                headers.forEach { (key, value) -> call.header(key, value) }
                val response = client.send(call.build(), HttpResponse.BodyHandlers.ofInputStream())
                return object : TorrentLinkHop {
                    override val status = response.statusCode()
                    override val contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
                    override fun header(name: String): String? = response.headers().firstValue(name).orElse(null)
                    override fun body() = response.body()
                    override fun close() = response.body().close()
                }
            }
        }
        fun reader() = PublicReleaseListing({ listOf(InetAddress.getByName("192.0.2.1")) }, transport)
        val id = edit(body)
        val publisher = reader()
        val recipient = reader()
        assertEquals(Result.MATCH, publisher.inspect(repo, author, tag, entry) { true }.outcome)
        assertEquals(Result.TAG_VISIBLE, publisher.inspect(repo, author, tag, entry, page = 100, checkMissingTag = true) { true }.outcome)
        val firstSite = PublicPublisherProfile(repo, author)
        val secondSite = PublicPublisherProfile("https://git.example.test/publisher/shares", "publisher")
        val targets = linkedMapOf(firstSite to tag, secondSite to tag)
        assertEquals(mapOf(firstSite to Result.TAG_VISIBLE, secondSite to Result.ABSENT),
            publisher.compareProfiles(entry, targets, mapOf(firstSite to 100), setOf(firstSite)) { true })
        assertNull(recipient.receive(url, "other") { true })
        val first = requireNotNull(recipient.receive(url, author) { true })
        assertEquals(entry.magnet, first.magnet)
        assertEquals("Summary", first.description)
        assertTrue(first.accepts(PublicReleaseListing.revision(url, author, entry.title, body)))
        val revision = body.replace("Summary", "Revised summary")
        edit(revision, id)
        assertEquals(Result.BODY, publisher.inspect(repo, author, tag, entry) { true }.outcome)
        val changed = requireNotNull(recipient.receive(url, author) { true })
        assertEquals(first.magnet, changed.magnet)
        assertFalse(changed.accepts(first.revision))
        assertEquals("Revised summary", changed.description)
        assertTrue(changed.changesSince(first).contains("description changed"))
        edit(revision, id, draft = true)
        assertEquals(Result.ABSENT, publisher.inspect(repo, author, tag, entry) { true }.outcome)
        assertEquals(Result.TAG_NOT_FOUND, publisher.inspect(repo, author, tag, entry, checkMissingTag = true) { true }.outcome)
        assertEquals(mapOf(firstSite to Result.TAG_NOT_FOUND, secondSite to Result.TAG_NOT_FOUND),
            publisher.compareProfiles(entry, targets, lookups = targets.keys) { true })
        assertNull(recipient.receive(url, author) { true })
    }
}
