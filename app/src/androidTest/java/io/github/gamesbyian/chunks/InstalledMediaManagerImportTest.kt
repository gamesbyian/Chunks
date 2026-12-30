package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.media.MediaManagerImport
import io.github.gamesbyian.chunks.media.MediaManagerKind
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * F12.08 on the installed app against a real pinned Sonarr or Radarr: Connections
 * sends ONE copy-only scan of the exact completed folder, follows that native command
 * to its final state, refuses a second send for the same folder, and the read-only
 * check reads the same command. The harness independently reads the manager's own
 * command record and verifies the seeding bytes were neither moved nor deleted.
 */
@RunWith(AndroidJUnit4::class)
class InstalledMediaManagerImportTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun sendsOneCopyOnlyScanFollowsItAndNeverResends() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksMediaManagerCheck") == "authorized")
        assumeTrue(args.getString("chunksMediaManagerImport") == "authorized")
        val manager = requireNotNull(args.getString("chunksMediaManagerKind"))
        check(manager == "Sonarr" || manager == "Radarr")
        val fixtureKey = requireNotNull(args.getString("chunksMediaManagerFixtureValue"))
        val folder = "/chunks-library/complete/Chunks Import Fixture"
        val posts = Collections.synchronizedList(mutableListOf<String>())
        val reads = Collections.synchronizedList(mutableListOf<String>())
        val allowedReads = Regex("/api/v3/(system/status|health|command|command/[0-9]{1,9})")

        fun relay(uri: URI, timeoutMs: Int, headers: Map<String, String>, body: ByteArray?): TorrentLinkHop {
            check(uri.scheme == "https" && uri.host == "192.0.2.1" && uri.rawQuery == null)
            val connection = URL("http://127.0.0.1:19098${uri.rawPath}").openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            headers.forEach(connection::setRequestProperty)
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body) }
            }
            return object : TorrentLinkHop {
                override val status = connection.responseCode
                override val contentLength = connection.contentLengthLong
                override fun header(name: String): String? = connection.getHeaderField(name)
                override fun body(): InputStream = if (status >= 400) {
                    connection.errorStream ?: byteArrayOf().inputStream()
                } else connection.inputStream
                override fun close() = connection.disconnect()
            }
        }
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) =
                getSigned(uri, addresses, timeoutMs, emptyMap())

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                   headers: Map<String, String>): TorrentLinkHop {
                check(allowedReads.matches(uri.rawPath))
                reads += uri.rawPath
                return relay(uri, timeoutMs, headers, null)
            }

            override fun postJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                                        headers: Map<String, String>, body: ByteArray,
                                        current: () -> Boolean): TorrentLinkHop {
                if (!current()) throw TorrentLinkTransportRefusal(SOURCE_AUTHORITY_CHANGED)
                check(uri.rawPath == "/api/v3/command" && headers["X-Api-Key"] == fixtureKey)
                posts += body.decodeToString()
                return relay(uri, timeoutMs, headers, body)
            }
        }
        DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(transport) { host ->
            listOf(InetAddress.getByName(host))
        }
        try {
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            fun set(label: String, content: String) = LazyComposeActions.replaceText(rule, hasText(label), content)
            fun awaitContaining(text: String) = rule.waitUntil(60_000) {
                rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
            LazyComposeActions.activateOnce(rule, hasTestTag(ConnectionTool.MANAGERS.tag))
            press("Import to $manager")
            set("$manager HTTPS address", "https://192.0.2.1")
            set("$manager API key", fixtureKey)
            set("Completed folder as $manager sees it", folder)
            press("Send one import request")
            awaitContaining("Chunks did not check which files $manager imported.")
            assertEquals(1, posts.size)
            val sent = org.json.JSONObject(posts.single())
            assertEquals(setOf("name", "path", "importMode"), sent.keys().asSequence().toSet())
            assertEquals(folder, sent.getString("path"))
            assertEquals("Copy", sent.getString("importMode"))
            assertTrue(rule.onAllNodes(hasText("the scan finished.", substring = true)).fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodes(hasText("the scan failed.", substring = true)).fetchSemanticsNodes().isNotEmpty())

            // The same folder is never sent twice; the read-only check reads the same command.
            set("$manager API key", fixtureKey)
            press("Send one import request")
            awaitContaining("was already recorded on this device")
            set("$manager API key", fixtureKey)
            press("Check the earlier request")
            awaitContaining("Chunks did not check which files $manager imported.")
            assertEquals(1, posts.size)
            assertTrue(reads.any { it.startsWith("/api/v3/command/") })
            press("Close")
            val kind = MediaManagerKind.entries.single { it.title == manager }
            runBlocking { verifyAutomaticScan(kind, fixtureKey) }
            assertEquals(2, posts.size)
        } finally {
            DebugTorrentLinkTransportOverride.fixture = null
        }
    }

    // Synthetic client inventory. The rule, sealed credential, journal and native manager are real.
    private class FixtureClient(override val kind: io.github.gamesbyian.chunks.rpc.TorrentClientKind =
        io.github.gamesbyian.chunks.rpc.TorrentClientKind.QBITTORRENT) : TorrentClient {
        val listed = linkedMapOf<String, ClientTorrent>()
        override suspend fun session() = error("unused")
        override suspend fun torrents() = listed.values.toList()
        override suspend fun torrent(hash: String) = listed[hash]
        val fileLists = mutableMapOf<String, List<io.github.gamesbyian.chunks.rpc.ClientFile>>()
        override suspend fun files(hash: String) = fileLists[hash] ?: error("unused")
        override suspend fun add(request: io.github.gamesbyian.chunks.rpc.ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private suspend fun verifyAutomaticScan(kind: MediaManagerKind, key: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = CompletionHandoff.Store(context)
        val client = FixtureClient()
        val hash = "a".repeat(40)
        val target = "/chunks-library/complete/Chunks Automatic Fixture"
        val automatic = CompletionHandoff.Rule(CompletionHandoff.newId(), "fixture", "binding", kind,
            "https://192.0.2.1", "/incoming", "/chunks-library/complete")
        check(store.rules().isEmpty() && store.add(automatic, key))
        fun importer() = MediaManagerImport(kind, receipts = MediaManagerImport.Receipts.forApp(context), polls = 1)
        suspend fun tick() = CompletionHandoff.Runner(CompletionHandoff.Store(context), { importer() })
            .tick("fixture", "binding", { true }) { client }
        try {
            check(tick() == 0)
            client.listed[hash] = ClientTorrent(hash, "Chunks Automatic Fixture", ClientRunState.SEEDING,
                100, 100, 0, 0, "/incoming")
            check(tick() == 1)
            val saved = store.rules().single()
            val receipt = store.journal().single()
            val id = requireNotNull(receipt.commandId)
            check(receipt.ruleId == saved.id && receipt.hash == hash)
            var state = receipt.state
            for (attempt in 1..30) {
                if (state != CompletionHandoff.State.ACCEPTED) break
                kotlinx.coroutines.delay(500)
                state = requireNotNull(CompletionHandoff.runner(context).recheck(saved, receipt) { true })
            }
            val result = importer().observedScan(automatic.address, key, id, { it == target }) { true }
            check(importer().observedScan(automatic.address, key, id, { it == "$target/other" }) { true } == null)
            check(state == when (result) {
                MediaManagerImport.CommandState.COMPLETED -> CompletionHandoff.State.COMPLETED
                MediaManagerImport.CommandState.FAILED -> CompletionHandoff.State.FAILED
                else -> error("No final automatic command observation")
            })
            check(CompletionHandoff.Store(context).journal().single().state == state)
            check(tick() == 0)
        } finally {
            check(store.remove(automatic.id))
        }
    }
}
