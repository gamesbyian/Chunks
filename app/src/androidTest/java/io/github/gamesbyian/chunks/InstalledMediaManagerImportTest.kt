package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
                                        headers: Map<String, String>, body: ByteArray): TorrentLinkHop {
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
            press("Ask $manager to import a completed download")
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
            awaitContaining("was already sent in this app session")
            set("$manager API key", fixtureKey)
            press("Check the earlier request")
            awaitContaining("Chunks did not check which files $manager imported.")
            assertEquals(1, posts.size)
            assertTrue(reads.any { it.startsWith("/api/v3/command/") })
            press("Close")
        } finally {
            DebugTorrentLinkTransportOverride.fixture = null
        }
    }
}
