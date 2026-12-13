package io.github.gamesbyian.chunks.engine

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O220 (NATIVE-ENGINE-CAPABILITIES): a person's reviewed web-seed edits. An added BEP 19 web seed is
 * read back exactly, delivers hash-verified bytes as the only source, and is kept across a restart; a
 * removed one, including one from the .torrent itself, stays removed. Private torrents, credentials,
 * other schemes and stale reviews are refused without any change.
 */
class LocalWebSeedEditEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    private val servers = ArrayList<HttpServer>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } }; servers.forEach { it.stop(0) } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", stateDirectory = state)).also { it.start(); engines += it }

    private fun restart(engine: LocalTorrentEngine, state: File): LocalTorrentEngine {
        engine.close(); engines.remove(engine)
        return engine(state)
    }

    private fun waitFor(timeoutMs: Long = 60_000, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what")
            Thread.sleep(50)
        }
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Single-range HTTP server for one file; counts the requests it answers. */
    private fun serve(bytes: ByteArray, path: String, requests: AtomicInteger = AtomicInteger()): Pair<HttpServer, AtomicInteger> {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext(path) { exchange ->
            requests.incrementAndGet()
            val match = exchange.requestHeaders.getFirst("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
            val start = match?.groupValues?.get(1)?.toInt() ?: 0
            val end = match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toInt() ?: (bytes.size - 1)
            val body = bytes.copyOfRange(start, minOf(end, bytes.size - 1) + 1)
            if (match != null) exchange.responseHeaders.set("Content-Range", "bytes $start-${start + body.size - 1}/${bytes.size}")
            exchange.sendResponseHeaders(if (match != null) 206 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        servers += server
        return server to requests
    }

    private fun torrent(source: File, private: Boolean = false, webSeed: String? = null): ByteArray {
        val builder = TorrentBuilder().path(source).pieceSize(16 * 1024)
        builder.setPrivate(private)
        webSeed?.let { builder.addUrlSeed(it) }
        return builder.generate().entry().bencode()
    }

    private fun LocalTorrentEngine.review(hash: String) = requireNotNull(webSeedView(hash)?.editWitness)

    @Test fun indistinguishableMirrorsCannotBeRemovedUsingOnlyARedactedLabel() {
        val local = engine()
        val source = File(temp.newFolder("source"), "own.bin").apply { writeBytes(ByteArray(33000)) }
        val bytes = torrent(source, webSeed = "https://cdn.example.org/a")
        val hash = (local.addStopped(bytes, temp.newFolder("dest")) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalWebSeedEditOutcome.APPLIED,
            local.addWebSeed(hash, local.review(hash), "https://cdn.example.org/b"))
        val view = requireNotNull(local.webSeedView(hash))
        assertEquals(2, view.tokens.distinct().size)
        for (token in view.tokens)
            assertEquals(LocalWebSeedEditOutcome.CHANGED, local.removeWebSeed(hash, local.review(hash), token))
        assertEquals(view.tokens, local.webSeedView(hash)?.tokens)
    }

    @Test fun anAddedWebSeedIsTheOnlySourceDeliversVerifiedBytesAndIsKeptAcrossRestart() {
        val payload = ByteArray(96 * 1024).also { Random(21).nextBytes(it) }
        val source = File(temp.newFolder("source"), "clip.bin").apply { writeBytes(payload) }
        val (http, requests) = serve(payload, "/files/clip.bin")
        val state = temp.newFolder("state")
        val destination = temp.newFolder("destination")
        var local = engine(state)
        val hash = (local.addStopped(torrent(source), destination) as LocalAddResult.AddedStopped).status.infoHash
        assertTrue(requireNotNull(local.webSeedView(hash)).seeds.isEmpty())

        val url = "http://127.0.0.1:${http.address.port}/files/clip.bin"
        assertEquals(LocalWebSeedEditOutcome.APPLIED, local.addWebSeed(hash, local.review(hash), "  $url  "))
        val added = requireNotNull(local.webSeedView(hash))
        assertEquals(listOf("http" to "127.0.0.1"), added.seeds)
        assertEquals(1, added.tokens.size)
        assertTrue("the path is never shown: $added", !added.toString().contains("files") && !added.toString().contains("clip"))
        assertEquals(LocalWebSeedEditOutcome.DUPLICATE, local.addWebSeed(hash, local.review(hash), url))

        // Kept across a restart, from the saved transfer alone.
        local = restart(local, state)
        assertEquals(listOf("http" to "127.0.0.1"), requireNotNull(local.webSeedView(hash)).seeds)
        assertEquals(LocalWebSeedEditOutcome.CHANGED,
            local.addWebSeed(hash, requireNotNull(added.editWitness), "https://other.example.org/file"))
        assertEquals(LocalCommandOutcome.VERIFIED, local.resume(hash).outcome)
        waitFor(what = "completion from the web seed") {
            local.status(hash)?.let { it.progressPpm == 1_000_000 && it.state in setOf(LocalTransferState.SEEDING, LocalTransferState.FINISHED) } == true
        }
        assertTrue("the added web seed served the bytes", requests.get() > 0)
        assertTrue(local.flushCompletedForLibraryRead(hash, timeoutMs = 30_000))
        assertEquals(sha256(payload), sha256(File(destination, "clip.bin").readBytes()))

        val token = requireNotNull(local.webSeedView(hash)).tokens.single()
        assertEquals(LocalWebSeedEditOutcome.CHANGED, local.removeWebSeed(hash, local.review(hash), "0".repeat(24)))
        assertEquals(LocalWebSeedEditOutcome.APPLIED, local.removeWebSeed(hash, local.review(hash), token))
        assertTrue(requireNotNull(local.webSeedView(hash)).seeds.isEmpty())
        assertEquals("a stale review names nothing", LocalWebSeedEditOutcome.CHANGED, local.removeWebSeed(hash, local.review(hash), token))
        assertEquals(LocalCommandOutcome.VERIFIED, local.pause(hash).outcome)
        assertTrue(local.saveResumeDataFor(hash))
        local = restart(local, state)
        assertTrue("the removal is kept", requireNotNull(local.webSeedView(hash)).seeds.isEmpty())
    }

    @Test fun replacingAStoppedV1MirrorRequiresTheCurrentRosterAndSurvivesRestart() {
        val source = File(temp.newFolder("source"), "own.bin").apply { writeBytes(ByteArray(33000) { 21 }) }
        val state = temp.newFolder("state")
        var local = engine(state)
        val old = "https://old.example.org/private-path/own.bin"
        val next = "https://replacement.example.org/own.bin"
        val bytes = TorrentBuilder().path(source).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .addUrlSeed(old).generate().entry().bencode()
        val hash = (local.addStopped(bytes, temp.newFolder("destination")) as LocalAddResult.AddedStopped).status.infoHash
        val first = requireNotNull(local.webSeedView(hash))
        val witness = requireNotNull(first.replacementWitness)
        val token = first.tokens.single()
        assertTrue("private-path" !in first.toString())
        assertEquals(LocalWebSeedEditOutcome.INVALID, local.replaceWebSeed(hash, witness, token, "$next?query"))
        assertEquals(LocalWebSeedEditOutcome.APPLIED, local.addWebSeed(hash, local.review(hash), "https://keep.example.org/own.bin"))
        assertEquals(LocalWebSeedEditOutcome.CHANGED, local.replaceWebSeed(hash, witness, token, next))
        val reviewed = requireNotNull(first.editWitness)
        assertEquals(LocalWebSeedEditOutcome.CHANGED, local.removeWebSeed(hash, reviewed, token))
        assertEquals(LocalWebSeedEditOutcome.CHANGED, local.addWebSeed(hash, reviewed, next))
        assertNull(requireNotNull(local.webSeedView(hash, 1)).editWitness)
        val fresh = requireNotNull(local.webSeedView(hash))
        assertEquals(LocalWebSeedEditOutcome.APPLIED,
            local.replaceWebSeed(hash, requireNotNull(fresh.replacementWitness), token, next))
        local = restart(local, state)
        assertTrue(requireNotNull(local.status(hash)).stopped)
        val after = requireNotNull(local.webSeedView(hash))
        assertEquals(setOf("keep.example.org", "replacement.example.org"), after.seeds.map { it.second }.toSet())
        assertEquals(2, after.seeds.size)
    }

    @Test fun removingTheTorrentsOwnWebSeedIsKeptAcrossRestart() {
        val payload = ByteArray(32 * 1024).also { Random(22).nextBytes(it) }
        val source = File(temp.newFolder("source"), "own.bin").apply { writeBytes(payload) }
        val state = temp.newFolder("state")
        var local = engine(state)
        val hash = (local.addStopped(torrent(source, webSeed = "https://mirror.example.org/own.bin"),
            temp.newFolder("destination")) as LocalAddResult.AddedStopped).status.infoHash
        val view = requireNotNull(local.webSeedView(hash))
        assertEquals(listOf("https" to "mirror.example.org"), view.seeds)
        assertEquals(LocalWebSeedEditOutcome.APPLIED, local.removeWebSeed(hash, local.review(hash), view.tokens.single()))
        local = restart(local, state)
        assertTrue("the .torrent's own web seed stays removed",
            requireNotNull(local.webSeedView(hash)).seeds.isEmpty())
    }

    @Test fun privateTorrentsCredentialsAndOtherAddressesAreRefusedWithoutChange() {
        val source = File(temp.newFolder("source"), "p.bin").apply { writeBytes(ByteArray(20_000) { 3 }) }
        val local = engine()
        val open = (local.addStopped(torrent(source), temp.newFolder("a")) as LocalAddResult.AddedStopped).status.infoHash
        for ((address, outcome) in listOf(
            "ftp://mirror.example.org/p.bin" to LocalWebSeedEditOutcome.INVALID,
            "udp://mirror.example.org:80/p.bin" to LocalWebSeedEditOutcome.INVALID,
            "https:///p.bin" to LocalWebSeedEditOutcome.INVALID,
            "https://mirror.example.org/p.bin#part" to LocalWebSeedEditOutcome.INVALID,
            "https://mirror.example.org/a b.bin" to LocalWebSeedEditOutcome.INVALID,
            "" to LocalWebSeedEditOutcome.INVALID,
            "https://user:secret@mirror.example.org/p.bin" to LocalWebSeedEditOutcome.CREDENTIALS,
            "https://user@mirror.example.org/p.bin" to LocalWebSeedEditOutcome.CREDENTIALS,
        )) assertEquals(address, outcome, local.addWebSeed(open, local.review(open), address))
        assertTrue(requireNotNull(local.webSeedView(open)).seeds.isEmpty())

        for (index in 0 until 20) assertEquals(LocalWebSeedEditOutcome.APPLIED,
            local.addWebSeed(open, local.review(open), "https://mirror$index.example.org/p.bin"))
        assertEquals(LocalWebSeedEditOutcome.LIMIT, local.addWebSeed(open, local.review(open), "https://one-more.example.org/p.bin"))
        assertEquals(20, requireNotNull(local.webSeedView(open)).seeds.size)

        val other = File(temp.newFolder("private"), "q.bin").apply { writeBytes(ByteArray(20_000) { 4 }) }
        val private = (local.addStopped(torrent(other, private = true), temp.newFolder("b")) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalWebSeedEditOutcome.PRIVATE, local.addWebSeed(private, "unavailable", "https://mirror.example.org/q.bin"))
        assertTrue(requireNotNull(local.webSeedView(private)).seeds.isEmpty())

        val magnet = "ab".repeat(20)
        assertTrue(local.addMagnet("magnet:?xt=urn:btih:$magnet", temp.newFolder("c")) is LocalAddResult.FetchingMetadata)
        assertEquals("no file information yet", LocalWebSeedEditOutcome.PRIVATE,
            local.addWebSeed(magnet, "unavailable", "https://mirror.example.org/q.bin"))
        assertEquals(LocalWebSeedEditOutcome.NOT_FOUND, local.addWebSeed("cd".repeat(20), "unavailable", "https://mirror.example.org/q.bin"))
        assertNull(local.webSeedRefusal("https://mirror.example.org/q.bin?part=1"))
    }
}
