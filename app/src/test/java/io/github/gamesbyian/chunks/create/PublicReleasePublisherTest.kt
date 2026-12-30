package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
import io.github.gamesbyian.chunks.create.PublicReleasePublisher.Action
import io.github.gamesbyian.chunks.create.PublicReleasePublisher.Outcome
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PublicReleasePublisherTest {
    private val entry = PublicShareManifest.review(TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("file.bin", listOf(
        TorrentMetainfoBuilder.Entry(listOf("file.bin"), 4L) { "data".byteInputStream() }
    ), trackerTiers = emptyList(), private = false)), false, "Release", "Summary", Instant.EPOCH)
    private val pins = { _: String -> listOf(InetAddress.getByName("192.0.2.1")) }

    private fun hop(code: Int, text: String) = object : TorrentLinkHop {
        override val status = code
        override val contentLength = text.encodeToByteArray().size.toLong()
        override fun header(name: String): String? = null
        override fun body() = text.byteInputStream()
        override fun close() = Unit
    }

    /** A Gitea-shaped fake: one optional release, a signed-in login and a scripted write reply. */
    private inner class Site(var login: String = "me", var reply: (JSONObject) -> TorrentLinkHop) : TorrentLinkTransport {
        var release: JSONObject? = null
        var signedIn: () -> Unit = {}
        val writes = mutableListOf<String>()
        val tokens = mutableListOf<String?>()
        fun json(item: JSONObject) = item.toString()
        override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("unexpected")
        override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>): TorrentLinkHop {
            tokens += headers["Authorization"]
            if (uri.path == "/api/v1/user") signedIn()
            if (uri.path == "/api/v1/user") return hop(200, JSONObject().put("login", login).toString())
            if (headers["Authorization"] != null && uri.rawQuery != null)
                return hop(200, JSONArray().apply { release?.let { put(it) } }.toString())
            assertNull(headers["Authorization"])
            val item = release?.takeIf { it.opt("draft") == false }
            return when {
                uri.rawQuery != null -> hop(200, JSONArray().apply { item?.let { put(it) } }.toString())
                uri.path.endsWith("/tags/v1") -> item?.let { hop(200, json(it)) } ?: hop(404, "{}")
                item != null && uri.path.endsWith("/" + item.getLong("id")) -> hop(200, json(item))
                else -> hop(404, "{}")
            }
        }
        private fun write(uri: URI, headers: Map<String, String>, body: ByteArray): TorrentLinkHop {
            assertEquals("token 0123456789abcdef0123", headers["Authorization"])
            writes += "${uri.path} ${body.decodeToString()}"
            return reply(JSONObject(body.decodeToString()))
        }
        override fun postJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                    body: ByteArray, current: () -> Boolean) = write(uri, headers, body)
        override fun patchJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                     body: ByteArray, current: () -> Boolean) = write(uri, headers, body)
    }

    private val repo = "https://code.example/me/share"
    private val token = "0123456789abcdef0123"
    private fun created(site: Site, body: JSONObject) = JSONObject().put("id", 7).put("draft", false).put("tag_name", "v1")
        .put("author", JSONObject().put("login", "me")).put("html_url", "$repo/releases/tag/v1")
        .put("name", body.getString("name")).put("body", body.getString("body")).also { site.release = it }

    @Test fun theActionHistoryNamesTheTorrentAndTheResultButNotTheSite() {
        val rows = mutableListOf<String>()
        TransferActionLog.sink = object : TransferActionLog.Sink {
            override fun requested(environment: String, identity: String, kind: TransferActionKind, origin: TransferActionOrigin): Long {
                rows += "$environment $identity $kind $origin"
                return rows.size.toLong()
            }
            override fun settled(id: Long, result: TransferActionResult) { rows += result.name }
        }
        try {
            lateinit var site: Site
            site = Site { body -> hop(201, created(site, body).toString()) }
            PublicReleasePublisher(pins, site).run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }
            site.reply = { throw IOException("lost") }
            site.release = null
            PublicReleasePublisher(pins, site).run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }
        } finally { TransferActionLog.sink = null }
        val asked = "local ${entry.recordIdentity()} RELEASE PERSON"
        assertEquals(listOf(asked, "VERIFIED", asked, "UNCERTAIN"), rows.map { it.replaceFirst(EnvironmentSnapshots.LOCAL.value, "local") })
    }

    @Test fun publishesOnceReadsBackAndNeverReplaysALostReply() {
        val site = Site { hop(201, created(this.siteRef!!, it).toString()) }
        siteRef = site
        val publisher = PublicReleasePublisher(pins, site)
        val report = publisher.run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }
        assertEquals(Outcome.PUBLISHED, report.outcome)
        assertEquals(1, site.writes.size)
        assertTrue(site.writes.single().startsWith("/api/v1/repos/me/share/releases {"))
        // A second publish finds the release and sends nothing.
        assertEquals(Outcome.NOT_READY, publisher.run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }.outcome)
        assertEquals(1, site.writes.size)

        val lost = Site { created(siteRef!!, it); throw IOException("reset") }
        siteRef = lost
        assertEquals(Outcome.PUBLISHED, PublicReleasePublisher(pins, lost).run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }.outcome)
        val vanished = Site { throw IOException("reset") }
        val uncertain = PublicReleasePublisher(pins, vanished).run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }
        assertEquals(Outcome.UNCERTAIN, uncertain.outcome)
        assertEquals(1, vanished.writes.size)
    }

    @Test fun refusesBeforeWritingForWrongAccountBadTokenOrChangedPublicState() {
        val site = Site(login = "someone") { error("no write") }
        val publisher = PublicReleasePublisher(pins, site)
        assertEquals(Outcome.WRONG_ACCOUNT, publisher.run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }.outcome)
        assertEquals(Outcome.INVALID, publisher.run(Action.PUBLISH, repo, "me", "v1", entry, 1, "short") { true }.outcome)
        assertEquals(Outcome.INVALID, publisher.run(Action.PUBLISH, repo, "me", "v1", entry, 1, "$token\n") { true }.outcome)
        assertEquals(Outcome.NOT_READY, publisher.run(Action.WITHDRAW, repo, "me", "v1", entry, 1, token) { true }.outcome)
        assertEquals(Outcome.NOT_READY, publisher.run(Action.REVISE, repo, "me", "v1", entry, 1, token) { true }.outcome)
        site.login = "me"
        val refused = Site { hop(403, "{}") }
        assertEquals(Outcome.REFUSED, PublicReleasePublisher(pins, refused).run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }.outcome)
        assertTrue(site.writes.isEmpty())
        // The token goes only to the signed account check, never to anonymous reads.
        assertEquals(listOf("token $token"), site.tokens.filterNotNull().distinct())
    }

    @Test fun revisesThenWithdrawsOnlyTheExactRelease() {
        val site = Site { body ->
            val item = siteRef!!.release!!
            body.keys().forEach { item.put(it, body.get(it)) }
            hop(200, item.toString())
        }
        siteRef = site
        site.release = JSONObject().put("id", 7).put("draft", false).put("tag_name", "v1")
            .put("author", JSONObject().put("login", "me")).put("html_url", "$repo/releases/tag/v1")
            .put("name", "Old").put("body", PublicReleaseListing.body(entry))
        val publisher = PublicReleasePublisher(pins, site)
        assertEquals(Outcome.NOT_READY, publisher.run(Action.WITHDRAW, repo, "me", "v1", entry, 1, token) { true }.outcome)
        fun read() = requireNotNull(PublicReleaseListing(pins, site).receive("$repo/releases/tag/v1", "me") { true })
        val old = read()
        fun change(action: Action, proof: PublicReleaseListing.Received?) =
            publisher.run(action, repo, "me", "v1", entry, 1, token, proof) { true }.outcome
        assertEquals(Outcome.NOT_READY, change(Action.REVISE, null))
        site.release!!.put("id", 8)
        assertEquals(Outcome.NOT_READY, change(Action.REVISE, old))
        site.release!!.put("id", 7).put("name", "Another")
        assertEquals(Outcome.NOT_READY, change(Action.REVISE, old))
        assertTrue(site.tokens.all { it == null })
        site.release!!.put("name", "Old")
        site.signedIn = { site.release!!.put("name", "Concurrent edit") }
        assertEquals(Outcome.NOT_READY, change(Action.REVISE, old))
        assertTrue(site.writes.isEmpty())
        site.signedIn = {}
        site.release!!.put("name", "Old")
        assertEquals(Outcome.REVISED, change(Action.REVISE, old))
        assertEquals(Outcome.NOT_READY, change(Action.WITHDRAW, old))
        assertEquals(Outcome.WITHDRAWN, change(Action.WITHDRAW, read()))
        assertEquals(listOf("/api/v1/repos/me/share/releases/7", "/api/v1/repos/me/share/releases/7"),
            site.writes.map { it.substringBefore(' ') })
        assertEquals("""{"draft":true}""", site.writes.last().substringAfter(' '))
        // The anonymous tag lookup now returns 404, but the signed author sees the draft and nothing is sent.
        assertEquals(Outcome.NOT_READY, publisher.run(Action.PUBLISH, repo, "me", "v1", entry, 1, token) { true }.outcome)
        assertEquals(2, site.writes.size)
    }

    private var siteRef: Site? = null

    /** Disposable Gitea with ROOT_URL=https://git.example.test/ and publisher/shares on 127.0.0.1:3300. */
    @Test fun liveGiteaPublishReviseWithdraw() {
        val token = System.getenv("CHUNKS_GITEA_PUBLISH_TOKEN").orEmpty()
        val other = System.getenv("CHUNKS_GITEA_OTHER_TOKEN").orEmpty()
        assumeTrue("Requires disposable Gitea on 127.0.0.1:3300", token.isNotEmpty() && other.isNotEmpty())
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        val loopback = "http://127.0.0.1:3300"
        val signed = mutableListOf<String>()
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("unexpected")
            fun send(method: String, uri: URI, headers: Map<String, String>, body: ByteArray?): TorrentLinkHop {
                require(uri.scheme == "https" && uri.host == "git.example.test")
                headers["Authorization"]?.let { signed += "$method ${uri.path}" }
                val call = HttpRequest.newBuilder(URI(loopback + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")))
                    .timeout(Duration.ofSeconds(10))
                    .method(method, body?.let { HttpRequest.BodyPublishers.ofByteArray(it) } ?: HttpRequest.BodyPublishers.noBody())
                headers.forEach { (key, value) -> call.header(key, value) }
                val response = client.send(call.build(), HttpResponse.BodyHandlers.ofByteArray())
                return hop(response.statusCode(), response.body().decodeToString())
            }
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>) =
                send("GET", uri, headers, null)
            override fun postJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                        body: ByteArray, current: () -> Boolean) = send("POST", uri, headers, body)
            override fun patchJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                         body: ByteArray, current: () -> Boolean) = send("PATCH", uri, headers, body)
        }
        val repo = "https://git.example.test/publisher/shares"
        val tag = "chunks-" + java.util.UUID.randomUUID().toString().take(8)
        val publisher = PublicReleasePublisher(pins, transport)
        val listing = PublicReleaseListing(pins, transport)
        fun checked() = requireNotNull(listing.receive("$repo/releases/tag/$tag", "publisher") { true })
        fun run(action: Action, share: PublicShareManifest, key: String = token) =
            publisher.run(action, repo, "publisher", tag, share, 1, key,
                if (action == Action.PUBLISH) null else checked()) { true }
        val first = PublicPublisherProfile(repo, "publisher")
        val second = PublicPublisherProfile("https://git.example.test/otherfixture/share", "otherfixture")
        val selected = linkedMapOf(first to tag, second to "$tag-second")
        fun compare() = listing.compareProfiles(entry, selected, lookups = selected.keys) { true }
        assertEquals(selected.mapValues { Result.TAG_NOT_FOUND }, compare())
        assertEquals(Outcome.WRONG_ACCOUNT, run(Action.PUBLISH, entry, other).outcome)
        assertEquals(Outcome.PUBLISHED, run(Action.PUBLISH, entry).outcome)
        assertEquals(mapOf(first to Result.MATCH, second to Result.TAG_NOT_FOUND), compare())
        fun publishSecond(key: String) = publisher.run(Action.PUBLISH, second.repository, second.login,
            selected.getValue(second), entry, 1, key) { true }
        assertEquals(Outcome.WRONG_ACCOUNT, publishSecond(token).outcome)
        assertEquals(Outcome.PUBLISHED, publishSecond(other).outcome)
        assertEquals(selected.mapValues { Result.MATCH }, compare())
        println("PROBE published $tag ${listing.inspect(repo, "publisher", tag, entry) { true }.outcome}")
        assertEquals(Outcome.NOT_READY, run(Action.PUBLISH, entry).outcome)
        val revised = PublicShareManifest.review(TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("file.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("file.bin"), 4L) { "data".byteInputStream() }
        ), trackerTiers = emptyList(), private = false)), false, "Release two", "Summary two", Instant.EPOCH)
        assertEquals(Result.BOTH, listing.inspect(repo, "publisher", tag, revised) { true }.outcome)
        assertEquals(Outcome.WRONG_ACCOUNT, run(Action.REVISE, revised, other).outcome)
        val previous = checked()
        assertEquals(Outcome.REVISED, run(Action.REVISE, revised).outcome)
        assertEquals(Outcome.NOT_READY, publisher.run(Action.REVISE, repo, "publisher", tag,
            entry, 1, token, previous) { true }.outcome)
        assertEquals(Result.MATCH, listing.inspect(repo, "publisher", tag, revised) { true }.outcome)
        assertEquals(Outcome.NOT_READY, run(Action.WITHDRAW, entry).outcome)
        assertEquals(Outcome.WITHDRAWN, run(Action.WITHDRAW, revised).outcome)
        assertEquals(Result.TAG_NOT_FOUND, listing.inspect(repo, "publisher", tag, revised, checkMissingTag = true) { true }.outcome)
        assertEquals(Outcome.NOT_READY, run(Action.PUBLISH, revised).outcome)
        println("PROBE signed $signed")
    }
}
