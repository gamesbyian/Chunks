package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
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
        var length = -1L
        var tagStatus = 200
        var detail = release.toString()
        val calls = mutableListOf<String>()
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("unexpected")
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                assertEquals(setOf("Accept", "Cache-Control"), headers.keys)
                calls.add(uri.toString())
                return object : TorrentLinkHop {
                    override val status = if ("/tags/" in uri.path) tagStatus else 200
                    override val contentLength = length
                    override fun header(name: String): String? = null
                    override fun body() = (if (uri.query != null) "[$release]" else detail).byteInputStream()
                    override fun close() = Unit
                }
            }
        }
        val reader = PublicReleaseListing({ listOf(InetAddress.getByName("192.0.2.1")) }, transport)
        fun verify() = reader.inspect(repo, "me", "v1", entry) { true }.outcome == Result.MATCH
        assertTrue(verify())
        val api = "https://code.example/api/v1/repos/me/project/releases"
        assertEquals(listOf("$api?limit=10&page=1", "$api/42"), calls)
        detail = JSONObject(detail).put("id", 43).toString()
        assertFalse(verify())
        detail = JSONObject(release.toString()).put("body", "changed").toString()
        assertFalse(verify())
        detail = release.toString()
        assertEquals(Result.WRONG_TARGET, reader.inspect(repo, "other", "v1", entry) { true }.outcome)
        release.put("draft", true)
        assertFalse(verify())
        assertEquals(Result.UNCONFIRMED, reader.inspect(repo, "me", "v1", entry) { false }.outcome)
        assertEquals(8, calls.size)
        val github = "https://github.com/me/project"
        release.put("draft", false).put("html_url", "$github/releases/tag/v1")
        detail = release.toString()
        val hosts = mutableListOf<String>()
        val gh = PublicReleaseListing({ host ->
            hosts += host
            listOf(InetAddress.getByName("192.0.2.1"))
        }, transport)
        assertEquals(Result.MATCH, gh.inspect(github, "me", "v1", entry, 3) { true }.outcome)
        assertEquals(listOf("api.github.com", "api.github.com"), hosts)
        val ghApi = "https://api.github.com/repos/me/project/releases"
        assertEquals(listOf("$ghApi?per_page=10&page=3", "$ghApi/42"), calls.takeLast(2))
        assertEquals(Result.INVALID, gh.inspect(github, "me", "v1", entry, 101) { true }.outcome)
        assertEquals(Result.INVALID, gh.inspect("$github?token=no", "me", "v1", entry, 1) { true }.outcome)
        assertEquals(10, calls.size)
        val url = "$github/releases/tag/v1"
        assertEquals(entry.magnet, gh.receive(url, "me") { true }?.magnet)
        assertEquals(listOf("$ghApi/tags/v1", "$ghApi/42"), calls.takeLast(2))
        assertNull(gh.receive(url, "wrong") { true })
        assertNull(gh.receive("$url?secret=1", "me") { true })
        assertNull(gh.receive(url, "me") { false })
        assertEquals(13, calls.size)
        length = detail.encodeToByteArray().size + 1L
        assertNull(gh.receive(url, "me") { true })
        assertEquals(Result.UNCONFIRMED, gh.inspect(github, "me", "v1", entry) { true }.outcome)
        length = -1L
        val first = PublicPublisherProfile(github, "me")
        val second = PublicPublisherProfile(repo, "me")
        val selected = linkedMapOf(first to "v1", second to "v1")
        calls.clear()
        assertNull(gh.compareProfiles(entry, selected + (second to "../tag")) { true })
        assertNull(gh.compareProfiles(entry, selected + (first.copy(login = "someone") to "v1")) { true })
        assertTrue(calls.isEmpty())
        assertEquals(mapOf(first to Result.MATCH, second to Result.WRONG_TARGET),
            gh.compareProfiles(entry, selected) { true })
        assertEquals(listOf("$ghApi?per_page=10&page=1", "$ghApi/42", "$api?limit=10&page=1"), calls)
        calls.clear()
        for (page in listOf(0, 101)) assertNull(gh.compareProfiles(entry, selected, mapOf(second to page)) { true })
        assertTrue(calls.isEmpty())
        assertEquals(mapOf(first to Result.MATCH, second to Result.WRONG_TARGET),
            gh.compareProfiles(entry, selected, mapOf(first to 3, second to 100)) { true })
        assertEquals(listOf("$ghApi?per_page=10&page=3", "$ghApi/42", "$api?limit=10&page=100"), calls)
        calls.clear()
        val missing = selected.mapValues { "absent" }
        val outside = first.copy(login = "another")
        assertNull(gh.compareProfiles(entry, missing, lookups = setOf(outside)) { true })
        assertTrue(calls.isEmpty())
        tagStatus = 404
        assertEquals(mapOf(first to Result.ABSENT, second to Result.TAG_NOT_FOUND),
            gh.compareProfiles(entry, missing, lookups = setOf(second)) { true })
        assertEquals(listOf("$ghApi?per_page=10&page=1", "$api?limit=10&page=1", "$api/tags/absent"), calls)
        calls.clear()
        assertNull(gh.compareProfiles(entry, missing, lookups = setOf(first)) { calls.isEmpty() })
        assertEquals(listOf("$ghApi?per_page=10&page=1"), calls)
        calls.clear()
        tagStatus = 200
        assertNull(gh.compareProfiles(entry, selected) { calls.size < 2 })
        assertEquals(listOf("$ghApi?per_page=10&page=1", "$ghApi/42"), calls)
        val original = PublicReleaseListing.revision(url, "me", entry.title, PublicReleaseListing.body(entry))
        val received = requireNotNull(gh.receive(url, "me") { true })
        assertEquals(original, received.revision)
        assertTrue(received.accepts(""))
        assertFalse(received.accepts(" "))
        assertTrue(received.accepts(original.uppercase()))
        assertFalse(received.accepts(original + "0"))
        assertFalse(received.accepts(original.dropLast(1)))
        assertFalse(received.accepts(PublicReleaseListing.revision(url, "other", entry.title, PublicReleaseListing.body(entry))))
        assertFalse(received.accepts(PublicReleaseListing.revision("$url.2", "me", entry.title, PublicReleaseListing.body(entry))))
        assertEquals(original, PublicReleaseListing.revision(url, "me", entry.title,
            PublicReleaseListing.body(entry).replace("\n", "\r\n")))
        var preview: PublicReleaseListing.Received? = null
        fun outcome(): Result {
            val result = gh.inspect(github, "me", "v1", entry, 3) { true }
            preview = result.release?.preview()
            return result.outcome
        }
        release.put("name", "Other")
        assertEquals(Result.UNCONFIRMED, outcome())
        assertNull(preview)
        detail = release.toString()
        assertEquals(Result.TITLE, outcome())
        val revised = requireNotNull(gh.receive(url, "me") { true })
        assertEquals(revised.revision, preview?.revision)
        assertEquals(received.magnet, revised.magnet)
        assertFalse(revised.accepts(original))
        assertEquals("Summary", received.description)
        assertTrue(revised.changesSince(received).contains("title changed"))
        assertTrue(received.changesSince(received).contains("matches"))
        fun updated(body: String): PublicReleaseListing.Received? {
            release.put("name", entry.title).put("body", body)
            detail = release.toString()
            return gh.receive(url, "me") { true }
        }
        val body = PublicReleaseListing.body(entry)
        val edit = requireNotNull(updated(body.replace("Summary", "<b>Note</b>\r\n    Next\tline")))
        assertEquals("<b>Note</b>\nNext\tline", edit.description)
        assertTrue(edit.changesSince(received).contains("description changed"))
        assertFalse(edit.accepts(original))
        val replacement = requireNotNull(updated(body.replace(entry.magnet, "magnet:?xt=urn:btih:" + "a".repeat(40))))
        assertTrue(replacement.changesSince(received).contains("torrent topics changed"))
        assertFalse(replacement.accepts(original))
        assertEquals(Result.BODY, outcome())
        assertEquals(replacement.magnet, preview?.magnet)
        assertEquals(replacement.revision, preview?.revision)
        assertNull(updated(body.replace("Summary", "spoof\u202E")))
        assertEquals(Result.BODY, outcome())
        assertNull(preview)
        assertNull(updated(body.replace("Summary", "spoof\uDB40\uDC01")))
        release.put("name", "Other")
        release.put("body", "Other")
        detail = release.toString()
        assertEquals(Result.BOTH, outcome())
        release.put("name", entry.title)
        detail = release.toString()
        assertEquals(Result.BODY, outcome())
        release.put("tag_name", "v2")
        assertEquals(Result.ABSENT, outcome())
        fun visibility() = gh.inspect(github, "me", "v1", entry, 3, checkMissingTag = true) { true }.outcome
        assertEquals(Result.TAG_VISIBLE, visibility())
        assertEquals("$ghApi/tags/v1", calls.last())
        for (code in listOf(302, 403, 429, 500)) {
            tagStatus = code
            assertEquals(Result.UNCONFIRMED, visibility())
        }
        tagStatus = 404
        assertEquals(Result.TAG_NOT_FOUND, visibility())
    }

    @Test fun receiveOnlyCanonicalTopicsFromLiteralChunksReleaseBodies() {
        val prefix = "Public share created in Chunks. Availability unverified.\n\n    Summary\n    \n    "
        val v1 = "xt=urn:btih:" + "a".repeat(40)
        val v2 = "xt=urn:btmh:1220" + "b".repeat(64)
        for (topic in listOf(v1, v2, "$v1&$v2")) {
            val magnet = "magnet:?$topic"
            assertEquals(magnet, PublicReleaseListing.topic("Test", prefix + magnet))
            assertNull(PublicReleaseListing.topic("Test\uDB40\uDC01", prefix + magnet))
            assertNull(PublicReleaseListing.topic("Test", prefix + magnet + "&tr=https://tracker.example"))
            assertNull(PublicReleaseListing.topic("Test", prefix + magnet + "&$topic"))
            assertNull(PublicReleaseListing.topic("Test", "<a href='$magnet'>"))
            assertNull(PublicReleaseListing.topic("Test", prefix.replace("Summary", magnet) + magnet))
        }
    }

    @Test fun editorContainsOnlyReviewedRepositoryAndOptionalTag() {
        for (repo in listOf("https://github.com/me/project", "https://code.example/me/project")) {
            assertEquals("$repo/releases/new", PublicReleaseListing.editor(repo, null))
            assertEquals("$repo/releases/edit/v1", PublicReleaseListing.editor(repo, "v1"))
            for (tag in listOf("../new", "a/b", "v1#secret", "v1?secret", "v1%20")) {
                assertNull(PublicReleaseListing.editor(repo, tag))
            }
            assertNull(PublicReleaseListing.editor("$repo?token=x", null))
            assertNull(PublicReleaseListing.editor("$repo/../project", null))
        }
        assertNull(PublicReleaseListing.editor("https://user:secret@github.com/me/project", null))
        assertNull(PublicReleaseListing.editor("http://code.example/me/project", null))
    }
}
