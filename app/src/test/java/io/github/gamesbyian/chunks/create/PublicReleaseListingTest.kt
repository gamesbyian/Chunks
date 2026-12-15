package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.net.InetAddress
import java.net.URI
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PublicReleaseListingTest {
    @Test fun requiresPublicListAndExactReleaseById() {
        val request = TorrentMetainfoBuilder.Request("file.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("file.bin"), 4L) { "data".byteInputStream() }
        ), trackerTiers = emptyList(), private = false)
        val entry = PublicShareManifest.review(TorrentMetainfoBuilder.build(request), false,
            "Release", "Summary", Instant.EPOCH)
        val repo = "https://code.example/me/project"
        val release = JSONObject().put("name", entry.title).put("body", PublicReleaseListing.body(entry))
            .put("author", JSONObject().put("login", "me")).put("id", 42).put("draft", false)
            .put("tag_name", "v1").put("html_url", "$repo/releases/tag/v1")
        var detail = release.toString()
        val calls = mutableListOf<String>()
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("unexpected")
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                assertEquals(setOf("Accept", "Cache-Control"), headers.keys)
                calls.add(uri.toString())
                return object : TorrentLinkHop {
                    override val status = 200
                    override val contentLength = -1L
                    override fun header(name: String): String? = null
                    override fun body() = (if (uri.query != null) "[$release]" else detail).byteInputStream()
                    override fun close() = Unit
                }
            }
        }
        val reader = PublicReleaseListing({ listOf(InetAddress.getByName("192.0.2.1")) }, transport)
        fun verify() = reader.verify(repo, "me", "v1", entry) { true }
        assertTrue(verify())
        val api = "https://code.example/api/v1/repos/me/project/releases"
        assertEquals(listOf("$api?limit=10&page=1", "$api/42"), calls)
        detail = JSONObject(detail).put("id", 43).toString()
        assertFalse(verify())
        detail = JSONObject(release.toString()).put("body", "changed").toString()
        assertFalse(verify())
        detail = release.toString()
        assertFalse(reader.verify(repo, "other", "v1", entry) { true })
        release.put("draft", true)
        assertFalse(verify())
        assertFalse(reader.verify(repo, "me", "v1", entry) { false })
        assertEquals(8, calls.size)
        val github = "https://github.com/me/project"
        release.put("draft", false).put("html_url", "$github/releases/tag/v1")
        detail = release.toString()
        val hosts = mutableListOf<String>()
        val gh = PublicReleaseListing({ host ->
            hosts += host
            listOf(InetAddress.getByName("192.0.2.1"))
        }, transport)
        assertTrue(gh.verify(github, "me", "v1", entry, 3) { true })
        assertEquals(listOf("api.github.com", "api.github.com"), hosts)
        val ghApi = "https://api.github.com/repos/me/project/releases"
        assertEquals(listOf("$ghApi?per_page=10&page=3", "$ghApi/42"), calls.takeLast(2))
        assertFalse(gh.verify(github, "me", "v1", entry, 101) { true })
        assertFalse(gh.verify("$github?token=no", "me", "v1", entry, 1) { true })
        assertEquals(10, calls.size)
    }
}
